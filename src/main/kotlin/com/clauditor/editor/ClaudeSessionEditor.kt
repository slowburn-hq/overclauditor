package com.clauditor.editor

import com.clauditor.model.ClaudeStatus
import com.clauditor.services.ClaudeSessionService
import com.clauditor.services.ClaudeStatusService
import com.clauditor.services.ClaudeTerminalService
import com.clauditor.services.OpenSessionsPersistence
import com.clauditor.toolwindow.MessageHistoryPanel
import com.clauditor.toolwindow.WorktreeInspector
import com.clauditor.toolwindow.WorktreeState
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.fileEditor.ex.FileEditorManagerEx
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBLoadingPanel
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.JBUI
import com.pty4j.PtyProcess
import java.awt.BorderLayout
import java.awt.Color
import java.awt.datatransfer.DataFlavor
import java.awt.dnd.*
import java.beans.PropertyChangeListener
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.BorderFactory
import javax.swing.JComponent
import javax.swing.JPanel
import com.clauditor.util.RoundedProgressBarUI
import javax.swing.JProgressBar
import javax.swing.UIManager

class ClaudeSessionEditor(
    private val project: Project,
    val file: ClaudeSessionVirtualFile
) : UserDataHolderBase(), FileEditor {

    private val log = Logger.getInstance(ClaudeSessionEditor::class.java)
    private val rootDisposable = Disposer.newDisposable("claude-editor-${file.sessionId ?: file.baseName}")
    private val loadingPanel = JBLoadingPanel(BorderLayout(), rootDisposable)
    private val loadingStopped = AtomicBoolean(false)

    /**
     * Whether this tab is actually on screen. Toolbar polling is gated on it: the periodic
     * refresh used to run for every *open* tab, so N background tabs each kept re-querying git
     * and re-reading the transcript for a toolbar nobody was looking at.
     *
     * Maintained from the EDT by a HierarchyListener and read from the poll threads.
     */
    @Volatile private var tabShowing = false
    /** The toolbar row holding the config buttons, the config they show, and those buttons (syncConfigButtons). */
    private var configRow: JPanel? = null
    private var configShown: com.clauditor.services.OverclauditorConfig.Config? = null
    private var configComponents: List<java.awt.Component> = emptyList()
    /** Child of rootDisposable; covers everything created per PTY session so refresh() can dispose it without tearing down the editor. */
    private var sessionDisposable: Disposable = Disposer.newDisposable(rootDisposable, "claude-session")
    private var currentContent: JComponent? = null
    private var focusComponent: JComponent? = null
    private var ptyProcess: PtyProcess? = null
    private var terminalWidget: com.intellij.terminal.JBTerminalWidget? = null
    private var historyPanel: MessageHistoryPanel? = null
    private var historySplitter: JBSplitter? = null
    @Volatile private var lastTitle: String? = null
    /** cwd from the status line; differs from the launch dir once the session enters a worktree. */
    @Volatile private var liveCwd: String? = null
    private var reconnectButton: javax.swing.JButton? = null
    private val contextProgress = JProgressBar(0, 100).apply {
        setUI(RoundedProgressBarUI())
        isStringPainted = true
        string = "Context: —"
        value = 0
        isOpaque = false
        border = JBUI.Borders.empty(5, 3)
        foreground = COLOR_GREEN
    }
    /** Prompt-cache countdown: time since the last API reply against the cache TTL it wrote. */
    private val cacheProgress = JProgressBar(0, 1000).apply {
        setUI(RoundedProgressBarUI())
        isStringPainted = true
        string = "Cache: —"
        value = 0
        isOpaque = false
        border = JBUI.Borders.empty(5, 3)
        foreground = COLOR_GREEN
        preferredSize = java.awt.Dimension(JBUI.scale(150), preferredSize.height)
        toolTipText = "Prompt cache: time left before the next prompt re-reads the whole context"
    }
    @Volatile private var cacheExpiresAt: java.time.Instant? = null
    @Volatile private var cacheTtl: java.time.Duration = java.time.Duration.ofHours(1)
    /** Plan usage bars (5h, 7d, per-model weekly), rebuilt when ClaudeUsageService reports. */
    private val usagePanel = JPanel().apply {
        layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.X_AXIS)
        isOpaque = false
    }
    /** Session gist + what to test, from the status-line script's Haiku summary cache. */
    private var lastSummaryNatural = -1
    private var summaryGist = ""
    private var summaryTest = ""
    private val summaryBaseFont = JBUI.Fonts.label()
    private val summaryLabel: JBLabel = JBLabel("").apply {
        border = JBUI.Borders.empty(0, 3)
        minimumSize = java.awt.Dimension(0, 0)
        // Never ask for height: the row stays as tall as the buttons, and long text wraps
        // into it at a smaller size instead of growing the bar.
        preferredSize = java.awt.Dimension(JBUI.scale(40), 1)
        addComponentListener(object : java.awt.event.ComponentAdapter() {
            override fun componentResized(e: java.awt.event.ComponentEvent) = renderSummary()
        })
    }
    private var summaryMtime = 0L
    private val thinkingLabel = JBLabel("").apply {
        border = JBUI.Borders.empty(0, 6)
        foreground = UIManager.getColor("Label.disabledForeground")
    }
    private val remainingLabel = JBLabel("").apply {
        border = JBUI.Borders.empty(0, 6)
        foreground = UIManager.getColor("Label.disabledForeground")
    }
    private val costLabel = JBLabel("").apply {
        border = JBUI.Borders.empty(0, 6)
        foreground = UIManager.getColor("Label.disabledForeground")
    }
    private val versionLabel = JBLabel("").apply {
        border = JBUI.Borders.empty(0, 6)
        foreground = UIManager.getColor("Label.disabledForeground")
        cursor = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR)
        addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent) {
                val version = versionLinkTarget ?: return
                com.intellij.ide.BrowserUtil.browse("https://code.claude.com/docs/en/changelog#$version")
            }
        })
    }
    private var versionLinkTarget: String? = null
    private val contextBar = JPanel(BorderLayout()).apply {
        border = JBUI.Borders.empty(2, 4)
        val rightPanel = JPanel().apply {
            layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.X_AXIS)
            isOpaque = false
            thinkingLabel.alignmentY = 0.5f
            remainingLabel.alignmentY = 0.5f
            costLabel.alignmentY = 0.5f
            versionLabel.alignmentY = 0.5f
            add(thinkingLabel)
            add(remainingLabel)
            add(costLabel)
            add(versionLabel)
        }
        val cachePanel = JPanel().apply {
            layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.X_AXIS)
            isOpaque = false
            usagePanel.alignmentY = 0.5f
            add(usagePanel)
            add(JBLabel(AllIcons.Vcs.History).apply { border = JBUI.Borders.empty(0, 4, 0, 2); alignmentY = 0.5f })
            cacheProgress.alignmentY = 0.5f
            add(cacheProgress)
        }
        add(cachePanel, BorderLayout.WEST)
        add(contextProgress, BorderLayout.CENTER)
        add(rightPanel, BorderLayout.EAST)
        isVisible = false
    }

    init {
        val sessionService = ClaudeSessionService.getInstance(project)
        val persistence = OpenSessionsPersistence.getInstance(project)

        tabShowing = loadingPanel.isShowing
        loadingPanel.addHierarchyListener { e ->
            if (e.changeFlags and java.awt.event.HierarchyEvent.SHOWING_CHANGED.toLong() != 0L) {
                tabShowing = loadingPanel.isShowing
            }
        }

        Disposer.register(rootDisposable, Disposable { file.sessionId?.let { persistence.remove(it) } })

        // Sync tab title when session names change (e.g. after /rename)
        val nameListener: () -> Unit = {
            file.sessionId?.let { sid ->
                val s = sessionService.getSessions().find { it.sessionId == sid }
                syncError(s?.hasError == true)
                syncTitle(s)
            }
        }
        sessionService.addChangeListener(nameListener)
        Disposer.register(rootDisposable, Disposable { sessionService.removeChangeListener(nameListener) })

        // Show loading, then async-detect external status before deciding what to display
        val isResume = file.sessionId != null && file.forkFrom == null
        loadingPanel.startLoading()

        if (isResume && file.live?.isAlive == true) {
            startTerminalSession()  // a dragged tab: its own session is still running
            file.sessionId?.let { persistence.add(it) }
        } else if (isResume) {
            AppExecutorUtil.getAppScheduledExecutorService().execute {
                val externalIds = com.clauditor.util.ClaudeProcessDetector
                    .detectExternalSessions(project.basePath, sessionService.getSessions())
                val isExternal = file.sessionId in externalIds
                ApplicationManager.getApplication().invokeLater {
                    if (project.isDisposed) return@invokeLater
                    if (isExternal) {
                        file.isExternallyOpen = true
                        refreshTabTitle()
                        showExternalPanel()
                    } else {
                        startTerminalSession()
                        file.sessionId?.let { persistence.add(it) }
                    }
                }
            }
        } else {
            startTerminalSession()
        }
    }

    private fun showExternalPanel() {
        val panel = JPanel(java.awt.GridBagLayout())
        val inner = JPanel().apply {
            layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.Y_AXIS)
            border = JBUI.Borders.empty(20)
        }

        val icon = com.intellij.ui.components.JBLabel(AllIcons.General.Information).apply {
            alignmentX = java.awt.Component.CENTER_ALIGNMENT
        }
        val message = com.intellij.ui.components.JBLabel("This session is open in an external terminal").apply {
            alignmentX = java.awt.Component.CENTER_ALIGNMENT
            font = font.deriveFont(font.size2D + 2f)
            border = JBUI.Borders.emptyTop(8)
        }
        val subtitle = com.intellij.ui.components.JBLabel("Close the external session first to resume here").apply {
            alignmentX = java.awt.Component.CENTER_ALIGNMENT
            foreground = javax.swing.UIManager.getColor("Label.disabledForeground")
            border = JBUI.Borders.emptyTop(4)
        }
        val resumeButton = javax.swing.JButton("Resume").apply {
            alignmentX = java.awt.Component.CENTER_ALIGNMENT
            isEnabled = false
            addActionListener {
                // Reopen the tab fresh — avoids loading panel state issues
                restartSession()
            }
        }

        inner.add(icon)
        inner.add(message)
        inner.add(subtitle)
        inner.add(javax.swing.Box.createVerticalStrut(JBUI.scale(16)))
        inner.add(resumeButton)

        panel.add(inner)
        currentContent = panel
        loadingPanel.add(panel, BorderLayout.CENTER)
        stopLoading()

        // Poll until the external session closes, then enable resume
        val sessionService = ClaudeSessionService.getInstance(project)
        val pollAlarm = com.intellij.util.Alarm(com.intellij.util.Alarm.ThreadToUse.POOLED_THREAD, sessionDisposable)
        lateinit var poll: Runnable
        poll = Runnable {
            val stillExternal = com.clauditor.util.ClaudeProcessDetector
                .detectExternalSessions(project.basePath, sessionService.getSessions())
                .contains(file.sessionId)
            if (!stillExternal) {
                ApplicationManager.getApplication().invokeLater {
                    subtitle.text = "External session closed — ready to resume"
                    resumeButton.isEnabled = true
                }
            } else if (!pollAlarm.isDisposed) {
                pollAlarm.addRequest(poll, 3000)
            }
        }
        pollAlarm.addRequest(poll, 3000)
    }

    private fun startTerminalSession() {
        val terminalService = ClaudeTerminalService.getInstance(project)
        val statusService = ClaudeStatusService.getInstance(project)
        val sessionService = ClaudeSessionService.getInstance(project)
        val persistence = OpenSessionsPersistence.getInstance(project)

        val isFork = file.forkFrom != null
        val isNewWorktree = file.newWorktreeName != null
        // A tab drag closes this file's editor and opens a new one: adopt the running session.
        val adopted = file.live?.takeIf { it.isAlive && !it.owned }
        val needsLinking = adopted?.needsLinking?.let { it && file.sessionId == null }
            ?: (file.sessionId == null || isFork || isNewWorktree)
        val monitoringId = adopted?.monitoringId ?: file.sessionId ?: "new-${System.nanoTime()}"
        val statusFile = adopted?.statusFile ?: statusService.createStatusFilePath(monitoringId)
        hookBase = statusFile
        val notifyFile = adopted?.notifyFile ?: statusService.createNotifyFilePath(monitoringId)
        if (adopted == null) statusService.resetAgents(monitoringId, notifyFile)

        val onActiveChanged: (Boolean) -> Unit = { active ->
            file.isThinking = active
            if (active) {
                stopLoading()
                if (file.isUnresponsive) {
                    file.isUnresponsive = false
                    reconnectButton?.let {
                        it.icon = AllIcons.Actions.Refresh
                        it.toolTipText = "Reconnect — close and resume this session"
                    }
                }
            }
            refreshTabTitle()
        }

        val onUserInput: () -> Unit = {
            if (file.notifyState != null) {
                file.notifyState = null
                statusService.clearNotifyState(file.sessionId ?: monitoringId)
                refreshTabTitle()
            }
        }

        val onUnresponsive: (Boolean) -> Unit = { hung ->
            file.isUnresponsive = hung
            reconnectButton?.let {
                it.toolTipText = if (hung) "Session unresponsive — click to reconnect" else "Reconnect — close and resume this session"
                it.icon = if (hung) AllIcons.General.Error else AllIcons.Actions.Refresh
            }
            refreshTabTitle()
        }

        val live = adopted ?: LiveTerminal(
            Disposer.newDisposable(terminalService, "claude-terminal"), monitoringId, statusFile, notifyFile, needsLinking
        ).also { lt ->
            val owner = lt.disposable
            val active: (Boolean) -> Unit = { lt.onActive(it) }
            val input: () -> Unit = { lt.onUserInput() }
            val hung: (Boolean) -> Unit = { lt.onUnresponsive(it) }
            lt.session = when {
                isFork -> terminalService.createForkWidget(file.forkFrom!!, owner, extraArgs = lastSettingsArgs(file.forkFrom!!), workingDir = file.workingDir, statusFile = statusFile, notifyFile = notifyFile, onActiveChanged = active, onUserInput = input, onUnresponsive = hung)
                file.sessionId != null -> terminalService.createResumeWidget(file.sessionId!!, owner, extraArgs = lastSettingsArgs(file.sessionId!!), workingDir = file.workingDir, statusFile = statusFile, notifyFile = notifyFile, onActiveChanged = active, onUserInput = input, onUnresponsive = hung)
                isNewWorktree -> terminalService.createNewWorktreeWidget(file.newWorktreeName!!, owner, statusFile = statusFile, notifyFile = notifyFile, onActiveChanged = active, onUserInput = input, onUnresponsive = hung)
                else -> terminalService.createNewNamedSessionWidget(file.baseName, owner, workingDir = file.workingDir, statusFile = statusFile, notifyFile = notifyFile, onActiveChanged = active, onUserInput = input, onUnresponsive = hung)
            }
            lt.session.process.onExit().thenAccept { p -> lt.onExit(p.exitValue()) }
            file.live = lt
        }
        live.owned = true
        live.onActive = onActiveChanged
        live.onUserInput = onUserInput
        live.onUnresponsive = onUnresponsive
        // Normal exit (0): close the tab. Abnormal exit: keep it open so the error is visible.
        live.onExit = { code ->
            ApplicationManager.getApplication().invokeLater {
                if (project.isDisposed) return@invokeLater
                if (code == 0) {
                    FileEditorManager.getInstance(project).closeFile(file)
                } else {
                    log.warn("Claude process exited with code $code for session ${file.sessionId}")
                    file.isThinking = false
                    file.notifyState = null
                    refreshTabTitle()
                }
            }
        }
        // This editor going away: keep the session if the IDE is only moving the tab (drag, split,
        // another window), else end it. The flag is set for the whole close-then-reopen, so the
        // check runs again once the reopen would have happened.
        Disposer.register(sessionDisposable, Disposable {
            live.owned = false
            live.onActive = {}; live.onUserInput = {}; live.onUnresponsive = {}; live.onExit = {}
            if (file.getUserData(com.intellij.openapi.fileEditor.FileEditorManagerKeys.CLOSING_TO_REOPEN) == true) {
                ApplicationManager.getApplication().invokeLater({
                    if (!live.owned) { live.kill(); if (file.live === live) file.live = null }
                }, project.disposed)
            } else {
                live.kill()
                if (file.live === live) file.live = null
            }
        })
        val session = live.session

        ptyProcess = session.process
        watchShells(session.process)
        terminalWidget = session.widget
        focusComponent = session.widget.preferredFocusableComponent


        // Message history side panel
        historyPanel = MessageHistoryPanel(project, session.widget, { file.sessionId }, { file.workingDir }, sessionDisposable) { wide ->
            // Q&A is read, not scanned: give it most of the tab. Messages goes back to a strip.
            historySplitter?.proportion = if (wide) 0.3f else 0.8f
        }
        historySplitter = JBSplitter(false, 0.8f).apply {
            firstComponent = session.widget.component
            secondComponent = null  // starts closed
        }

        // Layout: toolbar(s) on top, splitter in center, context bar at bottom
        val gitDir = file.workingDir ?: project.basePath
        // A worktree session's parent project is a git repo by definition, and its own
        // dir may not exist yet (the CLI creates it asynchronously) — so don't gate the
        // git toolbar on the dir's existence, or a brand-new worktree tab would never get
        // one. The toolbar's refresh handles the not-yet-created window itself.
        val isGitRepo = file.isWorktreeSession ||
            (gitDir != null && java.io.File(gitDir, ".git").let { it.isDirectory || it.isFile })

        // Resolve the git dir at use time: a new-worktree tab has no workingDir until session
        // linking fills it in, and a session that enters a worktree reports its new cwd.
        val toolbar = createToolbar(
            if (isGitRepo) createGitToolbar { liveCwd ?: file.workingDir ?: project.basePath } else null
        )
        val topPanel = JPanel().apply {
            layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.Y_AXIS)
            add(toolbar)
            // Clauditor's worktree bar is off by default (/merge, /push, /pull on the main row do
            // its jobs with build + import). Not built at all when off, so it polls nothing.
            if (file.isWorktreeSession && com.clauditor.settings.ClauditorSettings.getInstance().state.showWorktreeToolbar) {
                add(createWorktreeToolbar())
            }
        }

        val contentPanel = JPanel(BorderLayout())
        contentPanel.add(topPanel, BorderLayout.NORTH)
        contentPanel.add(historySplitter!!, BorderLayout.CENTER)
        contentPanel.add(contextBar, BorderLayout.SOUTH)

        currentContent = contentPanel
        loadingPanel.add(contentPanel, BorderLayout.CENTER)

        // Drag-and-drop: accept files dropped onto the terminal
        setupDropTarget(session.widget.component)

        if (adopted != null) {
            stopLoading()  // already running: nothing to wait for
        } else {
            loadingPanel.startLoading()
            AppExecutorUtil.getAppScheduledExecutorService()
                .schedule(::stopLoading, 5L, TimeUnit.SECONDS)
        }

        // Status monitoring
        statusService.startMonitoring(monitoringId, statusFile, notifyFile)
        Disposer.register(sessionDisposable, Disposable { statusService.stopMonitoring(monitoringId) })

        val statusListener: (String, ClaudeStatus?) -> Unit = { sid, status ->
            if (sid == monitoringId || sid == file.sessionId) {
                status?.cwd?.let { noteWorktree(worktreeOf(it)) }
                trySendName()
                file.modelId = status?.modelId
                file.modelName = status?.modelName
                file.contextPercent = status?.contextRemainingPercent
                val prevNotify = file.notifyState
                val newNotify = statusService.getNotifyState(sid)
                file.agentsRunning = statusService.getAgentCount(sid)
                // Suppress idle / done on the active tab — user can already see it
                val selectedFile = FileEditorManager.getInstance(project).selectedEditor?.file
                if ((newNotify == "idle_prompt" || newNotify == "done") && selectedFile == file) {
                    statusService.clearNotifyState(file.sessionId ?: monitoringId)
                    file.notifyState = null
                } else {
                    file.notifyState = newNotify
                }
                refreshTabTitle()
                status?.cacheExpiresAt?.let { cacheExpiresAt = java.time.Instant.ofEpochSecond(it) }
                status?.cacheTtlSeconds?.let { cacheTtl = java.time.Duration.ofSeconds(it) }
                updateContextBar(status)

                // Notify when a non-focused tab needs attention
                if (file.notifyState != null && file.notifyState != "done" && (prevNotify == null || prevNotify == "done") && selectedFile != file) {
                    val msg = if (file.notifyState == "permission_prompt")
                        "${file.baseName} needs permission" else "${file.baseName} is waiting for input"
                    NotificationGroupManager.getInstance()
                        .getNotificationGroup("Clauditor Session Attention")
                        .createNotification(msg, NotificationType.INFORMATION)
                        .notify(project)
                }
            }
        }
        statusService.addStatusListener(statusListener)
        Disposer.register(sessionDisposable, Disposable { statusService.removeStatusListener(statusListener) })
        startCacheTimer()
        // Deliver cached state immediately — otherwise a re-instantiated editor
        // stays invisible until the next distinct status update arrives.
        statusService.getStatus(monitoringId)?.let { statusListener(monitoringId, it) }

        // Clear idle indicator when user switches to this tab
        val selectionListener = object : FileEditorManagerListener {
            override fun selectionChanged(event: com.intellij.openapi.fileEditor.FileEditorManagerEvent) {
                if (event.newFile == file && file.errorState == ClaudeSessionVirtualFile.ErrorState.UNSEEN) {
                    file.errorState = ClaudeSessionVirtualFile.ErrorState.SEEN
                    refreshTabTitle()
                }
                if (event.newFile == file && (file.notifyState == "idle_prompt" || file.notifyState == "done")) {
                    file.notifyState = null
                    statusService.clearNotifyState(file.sessionId ?: monitoringId)
                    refreshTabTitle()
                }
            }

            override fun fileClosed(source: FileEditorManager, closedFile: VirtualFile) {
                if (closedFile == file && closedFile.getUserData(com.intellij.openapi.fileEditor.FileEditorManagerKeys.CLOSING_TO_REOPEN) != true) {
                    statusService.clearSession(monitoringId)
                    file.sessionId?.let { if (it != monitoringId) statusService.clearSession(it) }
                }
            }
        }
        project.messageBus.connect(sessionDisposable).subscribe(
            FileEditorManagerListener.FILE_EDITOR_MANAGER, selectionListener
        )

        // Link new/forked session to real session ID when it appears
        if (needsLinking) {
            setupNewSessionLinking(sessionService, statusService, persistence, monitoringId, statusFile, notifyFile)
        }
    }

    /** A row that is always exactly its content's width: BoxLayout neither stretches nor squeezes it. */
    private fun fixedRow() = object : JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 4, 2)) {
        override fun getMaximumSize(): java.awt.Dimension = preferredSize
        override fun getMinimumSize(): java.awt.Dimension = preferredSize
    }

    private fun createToolbar(gitPanel: JComponent?): JComponent {
        copyMenu(summaryLabel) {
            listOf("Copy Summary" to listOf(summaryGist, summaryTest).filter { it.isNotBlank() }.joinToString(" - "),
                "Copy Topic (green)" to summaryGist, "Copy What to Test (teal)" to summaryTest)
        }
        val leftPanel = fixedRow()

        leftPanel.add(createModelDropdown())

        leftPanel.add(createEffortDropdown())

        gitPanel?.let { leftPanel.add(it) }

        val forkButton = javax.swing.JButton(com.intellij.openapi.util.IconLoader.getIcon("/icons/fork.svg", ClaudeSessionEditor::class.java))
        forkButton.toolTipText = "Fork — open a new session branched from this one"
        forkButton.isFocusable = false
        forkButton.addActionListener {
            val sessionId = file.sessionId ?: return@addActionListener
            val forkFile = ClaudeSessionVirtualFile("Fork of ${file.baseName}", forkFrom = sessionId).apply {
                workingDir = file.workingDir
            }
            openForkNextToSource(project, forkFile, sessionId)
        }

        reconnectButton = javax.swing.JButton(com.intellij.icons.AllIcons.Actions.Refresh).apply {
            toolTipText = "Reconnect — close and resume this session"
            isFocusable = false
            addActionListener {
                if (file.sessionId == null) return@addActionListener
                restartSession()
            }
        }

        val deleteButton = javax.swing.JButton(AllIcons.Actions.GC)
        deleteButton.toolTipText = "Delete this session"
        deleteButton.isFocusable = false
        deleteButton.addActionListener {
            val sessionId = file.sessionId ?: return@addActionListener
            val confirm = com.intellij.openapi.ui.Messages.showYesNoDialog(
                project,
                "Delete session \"${file.baseName}\"?\n\nThis cannot be undone.",
                "Delete Session",
                AllIcons.General.Warning
            )
            if (confirm != com.intellij.openapi.ui.Messages.YES) return@addActionListener
            val manager = FileEditorManager.getInstance(project)
            manager.closeFile(file)
            ClaudeSessionService.getInstance(project).deleteSession(sessionId)
        }

        val rightPanel = fixedRow()
        rightPanel.add(squareIcon(forkButton))
        rightPanel.add(squareIcon(reconnectButton!!))
        rightPanel.add(squareIcon(deleteButton))
        val historyToggle = javax.swing.JToggleButton(AllIcons.Toolwindows.ToolWindowMessages)
        historyToggle.toolTipText = "Messages"
        historyToggle.isFocusable = false
        historyToggle.addActionListener {
            val splitter = historySplitter ?: return@addActionListener
            if (historyToggle.isSelected) {
                splitter.secondComponent = historyPanel
            } else {
                splitter.secondComponent = null
            }
        }
        rightPanel.add(squareIcon(historyToggle))
        configRow = rightPanel
        configShown = null
        configComponents = emptyList()
        syncConfigButtons()
        // Packed left: controls, summary, buttons, then any spare room. The summary is the only
        // part that shrinks (wrapping smaller), so the buttons sit right after it, not across a gap.
        val toolbar = JPanel().apply {
            layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.X_AXIS)
            add(leftPanel)
            add(summaryLabel)
            add(rightPanel)
            add(javax.swing.Box.createHorizontalGlue())
        }
        return toolbar
    }

    /** Path to this session's transcript JSONL — resolves the worktree project dir when applicable. */
    /** --effort the session last ran on (its transcript), for a resume or fork: resume restores the model, not the effort. */
    private fun lastSettingsArgs(sessionId: String): List<String> =
        com.clauditor.util.SessionSettings.read(com.clauditor.util.SessionSettings.locate(sessionId, transcriptPath(sessionId))).args()

    private fun transcriptPath(): Path? = file.sessionId?.let { transcriptPath(it) }

    private fun transcriptPath(sessionId: String): Path? {
        val basePath = project.basePath ?: return null
        // The listed file: a session filed under a worktree a /rename has since moved isn't under the new name.
        ClaudeSessionService.getInstance(project).getSessions().find { it.sessionId == sessionId }?.transcript?.let { return it }
        val workingDir = file.workingDir
        val projectDir = if (file.isWorktreeSession && workingDir != null) {
            val wtName = Path.of(workingDir).fileName.toString()
            com.clauditor.util.ClaudePathEncoder.worktreeProjectDir(basePath, wtName)
        } else {
            com.clauditor.util.ClaudePathEncoder.projectDir(basePath)
        }
        return projectDir.resolve("$sessionId.jsonl")
    }

    private fun createGitToolbar(resolveGitDir: () -> String?): JComponent {
        val branchLabel = JBLabel(AllIcons.Vcs.Branch).apply {
            border = JBUI.Borders.empty(0, 4)
        }
        val branchName = JBLabel("").apply {
            border = JBUI.Borders.empty(0, 4)
            font = font.deriveFont(java.awt.Font.BOLD)
        }
        val statsLabel = JBLabel("").apply {
            border = JBUI.Borders.empty(0, 4)
            foreground = UIManager.getColor("Label.disabledForeground")
        }
        for (c in listOf(branchLabel, branchName)) copyMenu(c) { listOf("Copy Branch Name" to branchName.text) }

        val gitRefreshInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
        fun refresh() {
            val gitDir = resolveGitDir() ?: return
            // A brand-new worktree dir may not exist yet (the CLI creates it async). Until
            // its `.git` link is in place, `git -C <dir>` would walk up to the parent
            // project repo and report the wrong branch ("main"), so skip — the new-worktree
            // dir poll re-fires refresh() the moment the worktree appears.
            if (!java.io.File(gitDir, ".git").exists()) return
            if (!gitRefreshInFlight.compareAndSet(false, true)) return
            com.clauditor.util.ClauditorExecutor.submit {
                try {
                    val branch = execGit(gitDir, "branch", "--show-current").trim()
                    val status = execGit(gitDir, "status", "--porcelain").trimEnd()  // not trim(): " M path" lines start with a space
                    val changedFiles = if (status.isEmpty()) emptyList() else status.lines()
                        .filter { it.isNotBlank() }
                        .mapNotNull { line ->
                            val path = line.drop(3).split(" -> ").last().trim()
                            if (path.isNotEmpty()) java.nio.file.Path.of(gitDir, path).toAbsolutePath().toString() else null
                        }
                    val changed = changedFiles.size

                    // One parse per tick, shared by both consumers — this used to walk the
                    // whole transcript twice.
                    val sessionFiles = getSessionFilePaths()
                    val bySession = if (sessionFiles.isNotEmpty()) {
                        changedFiles.count { it in sessionFiles }
                    } else 0

                    ApplicationManager.getApplication().invokeLater {
                        if (sessionFiles.isNotEmpty()) noteWorkStarted()
                        branchName.text = branch
                        branchName.foreground = if (branch == "main" || branch == "master") COLOR_ORANGE else COLOR_GREEN
                        statsLabel.text = when {
                            changed == 0 -> "✓"
                            bySession > 0 -> "✎$changed ($bySession)"
                            else -> "✎$changed"
                        }
                        statsLabel.toolTipText = when {
                            changed == 0 -> "No uncommitted changes"
                            else -> "$changed changed files, $bySession from this session"
                        }
                        statsLabel.foreground = if (changed > 0) COLOR_YELLOW else UIManager.getColor("Label.disabledForeground")
                    }
                } catch (_: Exception) {
                } finally {
                    gitRefreshInFlight.set(false)
                }
            }
        }

        refresh()

        // Refresh on status updates (proxy for session activity)
        val statusService = ClaudeStatusService.getInstance(project)
        val listener: (String, ClaudeStatus?) -> Unit = { sid, status ->
            if (sid == file.sessionId) {
                status?.cwd?.let { liveCwd = it }
                refresh()
            }
        }
        statusService.addStatusListener(listener)
        Disposer.register(sessionDisposable, Disposable { statusService.removeStatusListener(listener) })

        wireToolbarRefresh(::refresh)
        wireNewWorktreeDirPoll(::refresh)

        branchLabel.alignmentY = java.awt.Component.CENTER_ALIGNMENT
        branchName.alignmentY = java.awt.Component.CENTER_ALIGNMENT
        statsLabel.alignmentY = java.awt.Component.CENTER_ALIGNMENT

        val leftPanel = JPanel().apply {
            layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.X_AXIS)
            border = JBUI.Borders.empty(2, 4)
            add(branchLabel)
            add(branchName)
            add(javax.swing.Box.createHorizontalStrut(8))
            add(statsLabel)
        }

        val bar = JPanel(BorderLayout())
        bar.add(leftPanel, BorderLayout.WEST)
        return bar
    }

    private fun createWorktreeToolbar(): JComponent {
        // file.workingDir is read at use time, not captured: a tab born from
        // "New worktree session" has no workingDir until session linking fills it in.
        val projectPath = project.basePath

        val branchLabel = JBLabel(ClaudeSessionIconProvider.TREE_ICON).apply {
            border = JBUI.Borders.empty(0, 4)
        }
        val statusLabel = JBLabel("").apply {
            border = JBUI.Borders.empty(0, 4)
            foreground = UIManager.getColor("Label.disabledForeground")
        }

        // Track current branch names and ahead/behind for button state
        var currentWtBranch = ""
        var currentMainBranch = ""
        var currentAhead = 0
        var currentBehind = 0
        var hasUncommitted = false

        val commitButton = javax.swing.JButton("Commit").apply {
            isFocusable = false
            isEnabled = false
            toolTipText = "No uncommitted changes"
        }
        val updateButton = javax.swing.JButton(UPDATE_LABEL).apply {
            isFocusable = false
            isEnabled = false
            toolTipText = "Up to date"
        }
        val mergeButton = javax.swing.JButton(MERGE_LABEL).apply {
            isFocusable = false
            isEnabled = false
            toolTipText = "Nothing to merge"
        }

        val openInIdeButton = javax.swing.JButton("Open in IDE").apply {
            isFocusable = false
            addActionListener {
                file.workingDir?.let { wt ->
                    com.intellij.ide.impl.ProjectUtil.openOrImport(java.nio.file.Path.of(wt), null, true)
                }
            }
        }

        val openInTerminalButton = javax.swing.JButton("Open in Terminal").apply {
            isFocusable = false
            addActionListener {
                val worktreePath = file.workingDir ?: return@addActionListener
                try {
                    val terminal = org.jetbrains.plugins.terminal.TerminalToolWindowManager.getInstance(project)
                    val runner = org.jetbrains.plugins.terminal.LocalTerminalDirectRunner.createTerminalRunner(project)
                    val tabState = org.jetbrains.plugins.terminal.TerminalTabState().apply {
                        myTabName = worktreePath.substringAfterLast('/')
                        myWorkingDirectory = worktreePath
                    }
                    terminal.createNewSession(runner, tabState)
                } catch (ex: Exception) {
                    log.warn("Failed to open terminal at $worktreePath", ex)
                    showNotification("Failed to open terminal: ${ex.message}", NotificationType.ERROR)
                }
            }
        }

        val revealButton = javax.swing.JButton(AllIcons.Actions.MenuOpen).apply {
            isFocusable = false
            addActionListener {
                file.workingDir?.let { wt ->
                    com.intellij.ide.actions.RevealFileAction.openDirectory(java.io.File(wt))
                }
            }
        }

        val showChangesButton = javax.swing.JButton("Show Changes").apply {
            isFocusable = false
            addActionListener {
                val wt = file.workingDir ?: return@addActionListener
                com.clauditor.util.ClauditorExecutor.submit {
                    val result = com.clauditor.toolwindow.WorktreeChanges.compute(wt)
                    ApplicationManager.getApplication().invokeLater {
                        if (result.changes.isEmpty()) {
                            showNotification(result.error ?: "No changes in this worktree.", NotificationType.INFORMATION)
                        } else {
                            com.clauditor.toolwindow.WorktreeChanges.openDialog(
                                project, "Changes — ${wt.substringAfterLast('/')}", wt, result.changes
                            )
                        }
                    }
                }
            }
        }

        // These actions need the worktree path, which a brand-new worktree session
        // doesn't have until the first message links it. Disabled until then.
        fun updateOpenButtons() {
            val hasPath = file.workingDir != null
            val noPathTip = "Available after the first message — the worktree hasn't been created yet"
            openInIdeButton.isEnabled = hasPath
            openInIdeButton.toolTipText = if (hasPath) "Open worktree directory as a separate project" else noPathTip
            openInTerminalButton.isEnabled = hasPath
            openInTerminalButton.toolTipText = if (hasPath) "Open a terminal tab in this IDE rooted at the worktree directory" else noPathTip
            revealButton.isEnabled = hasPath
            revealButton.toolTipText = if (hasPath) "Reveal worktree directory in file manager" else noPathTip
            showChangesButton.isEnabled = hasPath
            showChangesButton.toolTipText = if (hasPath) "Show this worktree's diff (committed vs base + uncommitted)" else noPathTip
        }
        updateOpenButtons()

        val wtRefreshInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
        fun refreshBranchStatus() {
            ApplicationManager.getApplication().invokeLater { updateOpenButtons() }
            val worktreePath = file.workingDir
            if (worktreePath == null || projectPath == null) return
            // Brand-new worktree the CLI hasn't created yet (dir absent, session not linked):
            // show a neutral "creating…" pending state rather than a red "missing", and don't
            // run git against a nonexistent dir. The new-worktree dir poll re-fires this until
            // the worktree appears, at which point the normal path renders the real branch.
            if (file.sessionId == null && !java.nio.file.Files.isDirectory(java.nio.file.Path.of(worktreePath))) {
                ApplicationManager.getApplication().invokeLater {
                    statusLabel.text = worktreePath.substringAfterLast('/') + "  — creating…"
                    statusLabel.foreground = UIManager.getColor("Label.disabledForeground")
                    statusLabel.toolTipText = "Setting up the worktree…"
                }
                return
            }
            if (!wtRefreshInFlight.compareAndSet(false, true)) return
            com.clauditor.util.ClauditorExecutor.submit {
                val info = try {
                    WorktreeInspector.status(worktreePath, projectPath)
                } finally {
                    wtRefreshInFlight.set(false)
                }
                ApplicationManager.getApplication().invokeLater {
                    info.wtBranch?.let { currentWtBranch = it }
                    info.mainBranch?.let { currentMainBranch = it }
                    currentAhead = info.ahead
                    currentBehind = info.behind
                    hasUncommitted = info.dirty

                    statusLabel.text = buildString {
                        append(info.name)
                        when (info.state) {
                            WorktreeState.REBASING -> append("  \u2014 REBASING")
                            WorktreeState.MERGING -> append("  \u2014 MERGING")
                            WorktreeState.CHERRY_PICKING -> append("  \u2014 CHERRY-PICKING")
                            WorktreeState.DETACHED -> append("  \u2014 detached HEAD")
                            WorktreeState.MISSING -> append("  \u2014 missing")
                            WorktreeState.UNKNOWN -> append("  \u2014 status unavailable")
                            WorktreeState.OK -> {
                                if (info.ahead > 0 || info.behind > 0) {
                                    append("  ")
                                    if (info.ahead > 0) append("\u2191${info.ahead}")
                                    if (info.ahead > 0 && info.behind > 0) append(" ")
                                    if (info.behind > 0) append("\u2193${info.behind}")
                                    info.mainBranch?.let { append(" vs $it") }
                                }
                            }
                        }
                    }
                    statusLabel.foreground = if (info.state == WorktreeState.OK)
                        UIManager.getColor("Label.disabledForeground") else JBColor.RED
                    statusLabel.toolTipText = when (info.state) {
                        WorktreeState.UNKNOWN -> "Status unavailable: ${info.errorDetail ?: "unknown error"}"
                        WorktreeState.MISSING -> info.errorDetail
                        else -> null
                    }

                    if (info.state != WorktreeState.OK) {
                        val frozenTip = when (info.state) {
                            WorktreeState.REBASING -> "Rebase in progress \u2014 resolve in the terminal with git rebase --continue or --abort"
                            WorktreeState.MERGING -> "Merge in progress \u2014 resolve in the terminal with git merge --continue or --abort"
                            WorktreeState.CHERRY_PICKING -> "Cherry-pick in progress \u2014 resolve in the terminal with git cherry-pick --continue or --abort"
                            WorktreeState.DETACHED -> "Detached HEAD \u2014 check out a branch first"
                            WorktreeState.MISSING -> "Worktree directory not found"
                            WorktreeState.UNKNOWN -> "Status unavailable: ${info.errorDetail ?: "unknown error"}"
                            WorktreeState.OK -> ""
                        }
                        listOf(commitButton, updateButton, mergeButton).forEach {
                            it.isEnabled = false
                            it.toolTipText = frozenTip
                        }
                    } else {
                        val wtBranch = info.wtBranch ?: ""
                        val mainBranch = info.mainBranch ?: ""

                        updateButton.isEnabled = info.behind > 0 && !info.dirty
                        updateButton.toolTipText = when {
                            info.dirty -> "Commit or stash worktree changes first"
                            info.behind > 0 -> "Rebase $wtBranch onto ${info.behind} new commit${if (info.behind > 1) "s" else ""} from $mainBranch"
                            else -> "Up to date with $mainBranch"
                        }

                        mergeButton.isEnabled = info.ahead > 0 && info.behind == 0
                        mergeButton.toolTipText = when {
                            info.ahead == 0 -> "Nothing to merge"
                            info.behind > 0 -> "Update worktree first \u2014 $mainBranch has diverged"
                            else -> "Fast-forward ${info.ahead} commit${if (info.ahead > 1) "s" else ""} into $mainBranch"
                        }

                        commitButton.isEnabled = info.dirty
                        commitButton.toolTipText = if (info.dirty) "Ask Claude to commit changes" else "No uncommitted changes"
                    }
                }
            }
        }

        commitButton.addActionListener {
            commitButton.isEnabled = false
            sendToTerminal("commit all changes with a descriptive commit message\r")
        }

        updateButton.addActionListener {
            val worktreePath = file.workingDir ?: return@addActionListener
            updateButton.isEnabled = false
            updateButton.text = UPDATE_LABEL + BUSY_SUFFIX
            ApplicationManager.getApplication().executeOnPooledThread {
                try {
                    val result = execGitWithExitCode(worktreePath, "rebase", currentMainBranch)
                    ApplicationManager.getApplication().invokeLater {
                        when {
                            result.exitCode == 0 -> {
                                showNotification(
                                    "Rebased $currentWtBranch onto $currentMainBranch",
                                    NotificationType.INFORMATION
                                )
                                com.intellij.openapi.vfs.VirtualFileManager.getInstance().asyncRefresh {}
                            }
                            // Conflicts aren't a failed run \u2014 the rebase started and is now
                            // waiting on the user, so it's a warning with the way out.
                            result.output.contains("CONFLICT") -> showNotification(
                                "Resolve in the terminal with git rebase --continue or --abort.",
                                NotificationType.WARNING,
                                "Update stopped on conflicts"
                            )
                            else -> showNotification(
                                gitFailureMessage(result),
                                NotificationType.ERROR,
                                "Update failed"
                            )
                        }
                    }
                } catch (e: Exception) {
                    log.warn("Update (rebase) failed for $worktreePath", e)
                    ApplicationManager.getApplication().invokeLater {
                        showNotification(
                            e.message ?: e.javaClass.simpleName,
                            NotificationType.ERROR,
                            "Update failed"
                        )
                    }
                } finally {
                    // Every exit path restores the label and re-syncs button state. Without this
                    // a failure leaves the button reading "Update\u2026" and disabled until the next
                    // status tick.
                    ApplicationManager.getApplication().invokeLater { updateButton.text = UPDATE_LABEL }
                    refreshBranchStatus()
                }
            }
        }

        mergeButton.addActionListener {
            if (projectPath == null) return@addActionListener
            mergeButton.isEnabled = false
            mergeButton.text = MERGE_LABEL + BUSY_SUFFIX
            ApplicationManager.getApplication().executeOnPooledThread {
                try {
                    val result = execGitWithExitCode(projectPath, "merge", "--ff-only", currentWtBranch)
                    ApplicationManager.getApplication().invokeLater {
                        if (result.exitCode == 0) {
                            showNotification(
                                "Merged $currentWtBranch into $currentMainBranch (fast-forward)",
                                NotificationType.INFORMATION
                            )
                            com.intellij.openapi.vfs.VirtualFileManager.getInstance().asyncRefresh {}
                        } else {
                            showNotification(
                                gitFailureMessage(result),
                                NotificationType.ERROR,
                                "Merge to project failed"
                            )
                        }
                    }
                } catch (e: Exception) {
                    log.warn("Merge to project failed for $currentWtBranch", e)
                    ApplicationManager.getApplication().invokeLater {
                        showNotification(
                            e.message ?: e.javaClass.simpleName,
                            NotificationType.ERROR,
                            "Merge to project failed"
                        )
                    }
                } finally {
                    ApplicationManager.getApplication().invokeLater { mergeButton.text = MERGE_LABEL }
                    refreshBranchStatus()
                }
            }
        }

        refreshBranchStatus()

        // Refresh when session status changes (proxy for activity)
        val statusService = ClaudeStatusService.getInstance(project)
        val listener: (String, com.clauditor.model.ClaudeStatus?) -> Unit = { sid, _ ->
            if (sid == file.sessionId) refreshBranchStatus()
        }
        statusService.addStatusListener(listener)
        Disposer.register(sessionDisposable, Disposable { statusService.removeStatusListener(listener) })

        wireToolbarRefresh(::refreshBranchStatus)
        wireNewWorktreeDirPoll(::refreshBranchStatus)

        branchLabel.alignmentY = java.awt.Component.CENTER_ALIGNMENT
        statusLabel.alignmentY = java.awt.Component.CENTER_ALIGNMENT
        commitButton.alignmentY = java.awt.Component.CENTER_ALIGNMENT
        updateButton.alignmentY = java.awt.Component.CENTER_ALIGNMENT
        mergeButton.alignmentY = java.awt.Component.CENTER_ALIGNMENT

        val leftPanel = JPanel().apply {
            layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.X_AXIS)
            border = JBUI.Borders.empty(2, 4)
            add(branchLabel)
            add(statusLabel)
            add(javax.swing.Box.createHorizontalStrut(8))
            add(commitButton)
            add(javax.swing.Box.createHorizontalStrut(8))
            add(updateButton)
            add(javax.swing.Box.createHorizontalStrut(4))
            add(mergeButton)
        }

        showChangesButton.alignmentY = java.awt.Component.CENTER_ALIGNMENT
        openInIdeButton.alignmentY = java.awt.Component.CENTER_ALIGNMENT
        openInTerminalButton.alignmentY = java.awt.Component.CENTER_ALIGNMENT
        revealButton.alignmentY = java.awt.Component.CENTER_ALIGNMENT

        val rightPanel = JPanel().apply {
            layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.X_AXIS)
            border = JBUI.Borders.empty(2, 4)
            add(showChangesButton)
            add(javax.swing.Box.createHorizontalStrut(4))
            add(openInIdeButton)
            add(javax.swing.Box.createHorizontalStrut(4))
            add(openInTerminalButton)
            add(javax.swing.Box.createHorizontalStrut(4))
            add(revealButton)
        }

        val bar = JPanel(BorderLayout())
        bar.add(leftPanel, BorderLayout.WEST)
        bar.add(rightPanel, BorderLayout.EAST)
        return bar
    }

    /**
     * Wire periodic + tab-focus refresh for a toolbar's status callback.
     * The ClaudeStatusService listener already covers the active case (status changes
     * while Claude is working); this fills the gap when Claude is idle but external
     * state (commits in the terminal, remote pulls, finished rebases) can drift.
     */
    private fun wireToolbarRefresh(refresh: () -> Unit) {
        val refreshAlarm = com.intellij.util.Alarm(com.intellij.util.Alarm.ThreadToUse.POOLED_THREAD, sessionDisposable)
        lateinit var tick: Runnable
        tick = Runnable {
            // Only the visible tab polls. A background tab's toolbar is repainted by the
            // selection listener below the moment it comes to the front, so nothing is stale
            // by the time anyone can see it.
            if (tabShowing) refresh()
            val sec = com.clauditor.settings.ClauditorSettings.getInstance().state.branchStatusRefreshSeconds
            if (sec > 0 && !refreshAlarm.isDisposed) {
                refreshAlarm.addRequest(tick, sec * 1000)
            }
        }
        val initialSec = com.clauditor.settings.ClauditorSettings.getInstance().state.branchStatusRefreshSeconds
        if (initialSec > 0) {
            refreshAlarm.addRequest(tick, initialSec * 1000)
        }

        val selectionListener = object : FileEditorManagerListener {
            override fun selectionChanged(event: com.intellij.openapi.fileEditor.FileEditorManagerEvent) {
                if (event.newFile == file) refresh()
            }
        }
        project.messageBus.connect(sessionDisposable).subscribe(
            FileEditorManagerListener.FILE_EDITOR_MANAGER, selectionListener
        )
    }

    /**
     * A brand-new worktree tab knows its directory up front (set eagerly at creation), but
     * the CLI creates that directory asynchronously a moment after spawn. During that window
     * nothing else refreshes the toolbars: pre-link status events are dropped (they key on
     * sessionId, still null), and the periodic branch-status poll may be disabled. This
     * bridges the gap with a short bounded poll that re-runs [refresh] until the worktree
     * dir exists or the session links — then the normal triggers take over.
     *
     * No-ops for anything that isn't a not-yet-created new worktree (no workingDir, dir
     * already present, or already linked), so it's safe to wire from every toolbar.
     */
    private fun wireNewWorktreeDirPoll(refresh: () -> Unit) {
        val worktreeDir = file.workingDir ?: return
        if (file.sessionId != null) return
        if (java.io.File(worktreeDir).isDirectory) return

        val alarm = com.intellij.util.Alarm(com.intellij.util.Alarm.ThreadToUse.POOLED_THREAD, sessionDisposable)
        val attempts = java.util.concurrent.atomic.AtomicInteger(0)
        lateinit var tick: Runnable
        tick = Runnable {
            refresh()
            // Stop once the worktree exists (refresh above just rendered it), once linking
            // wired the normal triggers, or after a backstop cap (~30s) so an abandoned
            // creation doesn't poll forever.
            val done = java.io.File(worktreeDir).isDirectory ||
                file.sessionId != null ||
                attempts.incrementAndGet() >= 40
            if (!done && !alarm.isDisposed) {
                alarm.addRequest(tick, 750)
            }
        }
        if (!alarm.isDisposed) alarm.addRequest(tick, 750)
    }

    /**
     * Failures route to the sticky group so they stay on screen until dismissed; successes use
     * the auto-hiding one. A single group can't express that difference, and a failure the user
     * has to act on must not disappear on a timer.
     */
    private fun showNotification(message: String, type: NotificationType, title: String = "") {
        val group = if (type == NotificationType.ERROR || type == NotificationType.WARNING) {
            "Clauditor Errors"
        } else {
            "Clauditor"
        }
        NotificationGroupManager.getInstance()
            .getNotificationGroup(group)
            .createNotification(title, message, type)
            .notify(project)
    }

    private data class GitResult(val exitCode: Int, val output: String, val timedOut: Boolean = false)

    private fun execGit(workDir: String, vararg args: String): String {
        return execGitWithExitCode(workDir, *args).output
    }

    private fun execGitWithExitCode(workDir: String, vararg args: String): GitResult {
        val res = com.clauditor.util.ProcessHelper.execWithTimeout(
            command = arrayOf("git", "-C", workDir, *args),
            timeoutMs = GIT_TIMEOUT_MS,
            extraEnv = mapOf("GIT_OPTIONAL_LOCKS" to "0")
        )
        // timedOut must survive the narrowing: a hung git exits -1 with partial output, which is
        // otherwise indistinguishable from an ordinary failure and gets reported as one.
        return GitResult(res.exitCode, res.output, res.timedOut)
    }

    /**
     * Build the body of a git failure notification.
     *
     * The governing rule is **git's own words are the message**. We only *prepend* an
     * interpretation when the output matches a pattern we are confident about; anything
     * unrecognised falls through to git's text rather than to a guess.
     *
     * This inverts the previous behaviour, which asserted one specific cause
     * ("Fast-forward not possible — update worktree first") for every non-zero exit and
     * discarded the real output — so a dirty tree, a stale `index.lock`, a missing branch, or a
     * timeout all told the user to go fix something unrelated.
     */
    private fun gitFailureMessage(result: GitResult): String {
        if (result.timedOut) {
            return "Timed out after ${GIT_TIMEOUT_MS / 1000}s. The repository may be busy, " +
                "or git may be waiting on credentials."
        }

        val output = result.output.trim()
        val hint = GIT_FAILURE_HINTS.firstOrNull { (pattern, _) ->
            output.contains(pattern, ignoreCase = true)
        }?.second

        val detail = if (output.isEmpty()) {
            "git exited with code ${result.exitCode} and produced no output."
        } else {
            output.take(GIT_OUTPUT_LIMIT) + if (output.length > GIT_OUTPUT_LIMIT) "…" else ""
        }

        // Notification content is rendered as HTML, so git's output has to be escaped or angle
        // brackets in a branch/path silently swallow the rest of the line.
        val escaped = com.intellij.openapi.util.text.StringUtil.escapeXmlEntities(detail)
            .replace("\n", "<br/>")
        return if (hint != null) "$hint<br/><br/>$escaped" else escaped
    }

    // Paths this session has written or edited, from its transcript, read incrementally.
    // Only paths are kept: the toolbar needs "which changed files did this session touch".
    private val opsTail = com.clauditor.util.JsonlTailReader()
    private val sessionFilePaths = java.util.LinkedHashSet<String>()
    private var cachedOpsPath: java.nio.file.Path? = null

    @Synchronized
    private fun getSessionFilePaths(): Set<String> {
        val jsonlPath = transcriptPath() ?: return emptySet()
        if (!java.nio.file.Files.exists(jsonlPath)) return emptySet()
        if (jsonlPath != cachedOpsPath) {
            cachedOpsPath = jsonlPath
            opsTail.reset()
            sessionFilePaths.clear()
        }
        try {
            opsTail.consume(jsonlPath, onRestart = { sessionFilePaths.clear() }) { line ->
                // Cheap substring gate first: most lines (API blobs, tool output) carry no
                // Write/Edit call and are never JSON-parsed.
                if (EDIT_OR_WRITE.containsMatchIn(line)) {
                    appendFilePaths(line, sessionFilePaths)
                }
            }
        } catch (_: Exception) {}
        return java.util.HashSet(sessionFilePaths)
    }

    private fun appendFilePaths(line: String, into: MutableSet<String>) {
        try {
            val obj = com.google.gson.JsonParser.parseString(line).asJsonObject
            if (obj.get("type")?.asString != "assistant") return
            val content = obj.getAsJsonObject("message")?.getAsJsonArray("content") ?: return
            for (block in content) {
                if (!block.isJsonObject) continue
                val b = block.asJsonObject
                if (b.get("type")?.asString != "tool_use") continue
                val name = b.get("name")?.asString
                if (name != "Write" && name != "Edit") continue
                b.getAsJsonObject("input")?.get("file_path")?.asString?.let { into.add(it) }
            }
        } catch (_: Exception) {}
    }

    /** Paint each combo entry (and the closed combo) in its own colour. */
    private fun colorize(
        combo: javax.swing.JComboBox<String>,
        labelOf: (String) -> String = { it },
        colorOf: (String) -> Color?
    ) {
        combo.renderer = com.intellij.ui.SimpleListCellRenderer.create { label, value, _ ->
            label.text = value?.let(labelOf) ?: ""
            label.foreground = value?.let(colorOf) ?: UIManager.getColor("Label.foreground")
            label.font = label.font.deriveFont(java.awt.Font.BOLD)
        }
        // The closed combo paints its value in the combo's own foreground, not the renderer's.
        fun sync() {
            combo.foreground = (combo.selectedItem as? String)?.let(colorOf) ?: UIManager.getColor("ComboBox.foreground")
            combo.font = combo.font.deriveFont(java.awt.Font.BOLD)
            fitWidth(combo, labelOf)
        }
        combo.addItemListener { sync() }
        sync()
    }

    /**
     * Icon-only buttons as squares. Some IDE themes (IntelliJ IDEA's) give every JButton a 72px
     * minimum width, which ate the toolbar's room for the summary.
     */
    private fun <T : javax.swing.AbstractButton> squareIcon(b: T): T {
        b.margin = JBUI.emptyInsets()
        // As tall as a text button; 48px wide (the theme default of 72 crowded out the summary).
        val h = maxOf(javax.swing.JButton("plan").preferredSize.height, JBUI.scale(28))
        val size = java.awt.Dimension(JBUI.scale(48), h)
        b.preferredSize = size
        b.minimumSize = size
        b.maximumSize = size
        return b
    }

    /** Size a combo to its longest label plus the arrow, instead of the theme's wide minimum. */
    /**
     * Size a combo to the option it is SHOWING (not the longest one) plus the arrow, so there's
     * no gap after the text; it resizes when the selection changes. The popup sizes itself.
     */
    private fun fitWidth(combo: javax.swing.JComboBox<String>, labelOf: (String) -> String) {
        val selected = combo.selectedItem as? String ?: return
        val fm = combo.getFontMetrics(combo.font.deriveFont(java.awt.Font.BOLD))
        val arrow = combo.components.firstOrNull { it is javax.swing.JButton }?.preferredSize?.width ?: JBUI.scale(20)
        val ins = combo.insets
        val w = fm.stringWidth(labelOf(selected)) + arrow + ins.left + ins.right + JBUI.scale(COMBO_TEXT_PAD)
        val size = java.awt.Dimension(w, combo.preferredSize.height)
        combo.preferredSize = size
        combo.minimumSize = size
        combo.maximumSize = size
        combo.revalidate()
        combo.parent?.let { it.revalidate(); it.repaint() }
    }

    // The buttons from ~/.overclauditor/config.json: text ones before fork, icon ones after
    // Messages. Re-read while the tab shows, so a config edit reaches tabs already open.
    private fun syncConfigButtons() {
        val row = configRow ?: return
        val cfg = com.clauditor.services.OverclauditorConfig.get()
        if (cfg === configShown) return
        configShown = cfg
        configComponents.forEach(row::remove)
        val slashButtons = cfg.buttons.filter { it.icon == null }.map { b ->
            javax.swing.JButton(b.label).apply {
                isFocusable = false
                toolTipText = b.tooltip
                addActionListener { runButton(b) }
            }
        }
        // All the same width, sized to the longest label rather than the theme's 72px minimum.
        val slashWidth = (slashButtons.maxOfOrNull { it.getFontMetrics(it.font).stringWidth(it.text) } ?: 0) + JBUI.scale(20)
        slashButtons.forEachIndexed { i, it ->
            it.margin = JBUI.insets(0, 4)
            val size = java.awt.Dimension(slashWidth, it.preferredSize.height)
            it.preferredSize = size
            it.minimumSize = size
            row.add(it, i)
        }
        val iconButtons = cfg.buttons.filter { it.icon != null }.map { b ->
            squareIcon(javax.swing.JButton(b.icon)).apply {
                isFocusable = false
                toolTipText = b.tooltip
                addActionListener { runButton(b) }
            }
        }
        iconButtons.forEach { row.add(it) }
        configComponents = slashButtons + iconButtons
        row.revalidate()
        row.repaint()
    }

    private fun runButton(b: com.clauditor.services.OverclauditorConfig.Button) {
        if (b.builtin != com.clauditor.services.OverclauditorConfig.COPY_LAST_CODE_BLOCK) { sendCommand(b.send); return }
        val path = transcriptPath() ?: return
        com.clauditor.util.ClauditorExecutor.submit {
            val text = com.clauditor.util.LastReply.copyText(path)
            ApplicationManager.getApplication().invokeLater {
                if (text.isNullOrEmpty()) {
                    showNotification("Nothing to copy yet", NotificationType.INFORMATION)
                } else {
                    com.intellij.openapi.ide.CopyPasteManager.getInstance().setContents(java.awt.datatransfer.StringSelection(text))
                    val first = text.lineSequence().first { it.isNotBlank() }.trim().take(60)
                    showNotification("Copied: $first", NotificationType.INFORMATION)
                }
            }
        }
    }

    /** Last-wins read of a top-level key from user, project and project-local Claude settings. */
    private fun claudeSetting(key: String): String? {
        val home = System.getProperty("user.home")
        val base = project.basePath
        val files = listOfNotNull(
            "$home/.claude/settings.json",
            base?.let { "$it/.claude/settings.json" },
            base?.let { "$it/.claude/settings.local.json" }
        )
        var value: String? = null
        for (f in files) {
            try {
                val text = java.nio.file.Files.readString(java.nio.file.Path.of(f))
                val obj = com.google.gson.JsonParser.parseString(text).asJsonObject
                obj.get(key)?.takeIf { it.isJsonPrimitive }?.asString?.let { value = it }
            } catch (_: Exception) {}
        }
        return value
    }

    private fun createEffortDropdown(): JComponent {
        val levels = arrayOf("low", "medium", "high", "xhigh", "max")
        val combo = com.intellij.openapi.ui.ComboBox(levels).apply { isSwingPopup = false }  // popup sizes to its items
        combo.isFocusable = false
        combo.toolTipText = "Effort level"
        colorize(combo, colorOf = { EFFORT_COLORS[it] })
        var updating = false

        (com.clauditor.services.OverclauditorConfig.get().defaultEffort ?: claudeSetting("effortLevel"))?.takeIf { it in levels }
            ?.let { updating = true; combo.selectedItem = it; updating = false }

        combo.addActionListener {
            if (updating) return@addActionListener
            val selected = combo.selectedItem as? String ?: return@addActionListener
            pickForSession("effort", selected)
        }

        val statusService = ClaudeStatusService.getInstance(project)
        val listener: (String, ClaudeStatus?) -> Unit = listener@{ sid, status ->
            val monitoringId = file.sessionId ?: return@listener
            if (sid != monitoringId) return@listener
            val level = status?.effortLevel?.takeIf { it in levels } ?: return@listener
            ApplicationManager.getApplication().invokeLater {
                if (combo.selectedItem != level) {
                    updating = true
                    combo.selectedItem = level
                    updating = false
                }
            }
        }
        statusService.addStatusListener(listener)
        Disposer.register(sessionDisposable, Disposable { statusService.removeStatusListener(listener) })

        return combo
    }

    private fun createModelDropdown(): JComponent {
        val aliases = arrayOf("fable", "opus", "sonnet", "haiku")

        // Map model IDs from the status line to the alias used in /model
        fun idToAlias(modelId: String): String? {
            val id = modelId.lowercase()
            return aliases.firstOrNull { id.contains(it) }
        }
        fun labelOf(alias: String) = alias.replaceFirstChar { it.uppercase() } + (MODEL_VERSIONS[alias]?.let { " $it" } ?: "")

        val combo = com.intellij.openapi.ui.ComboBox(aliases).apply { isSwingPopup = false }  // popup sizes to its items
        combo.isFocusable = false
        colorize(combo, ::labelOf) { a -> MODEL_COLORS[a] }
        var updating = false

        // Initial selection: live status, else the model the CLI starts with (settings.json)
        (file.modelId?.let { idToAlias(it) } ?: (com.clauditor.services.OverclauditorConfig.get().defaultModel ?: claudeSetting("model"))?.let { m -> aliases.firstOrNull { it == m } ?: idToAlias(m) })
            ?.let { updating = true; combo.selectedItem = it; updating = false }

        combo.addActionListener {
            if (updating) return@addActionListener
            val selected = combo.selectedItem as? String ?: return@addActionListener
            if (hookLive()) setModelInSession(selected) else pickForSession("model", selected)
        }

        // Sync selection when status updates report a different model
        val statusService = ClaudeStatusService.getInstance(project)
        val listener: (String, ClaudeStatus?) -> Unit = listener@{ sid, status ->
            val monitoringId = file.sessionId ?: return@listener
            if (sid != monitoringId) return@listener
            val matched = status?.modelId?.let { idToAlias(it) } ?: return@listener
            // "Opus 5.5" → remember 5.5 for opus, so labels follow new releases
            val learned = status.modelName?.substringAfter(' ', "")?.takeIf { it.isNotEmpty() && it != MODEL_VERSIONS[matched] }
            ApplicationManager.getApplication().invokeLater {
                if (learned != null) {
                    MODEL_VERSIONS[matched] = learned
                    fitWidth(combo, ::labelOf)
                    combo.repaint()
                }
                if (combo.selectedItem != matched) {
                    updating = true
                    combo.selectedItem = matched
                    updating = false
                }
            }
        }
        statusService.addStatusListener(listener)
        Disposer.register(sessionDisposable, Disposable { statusService.removeStatusListener(listener) })

        return combo
    }

    private fun setupDropTarget(component: JComponent) {
        val highlightColor = JBUI.CurrentTheme.Focus.focusColor()
        val highlightBorder = BorderFactory.createLineBorder(highlightColor, 2)
        val originalBorder = component.border

        DropTarget(component, DnDConstants.ACTION_COPY, object : DropTargetAdapter() {
            override fun dragEnter(dtde: DropTargetDragEvent) {
                if (dtde.transferable.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
                    dtde.acceptDrag(DnDConstants.ACTION_COPY)
                    component.border = highlightBorder
                    component.repaint()
                } else {
                    dtde.rejectDrag()
                }
            }

            override fun dragExit(dte: DropTargetEvent) {
                component.border = originalBorder
                component.repaint()
            }

            override fun drop(dtde: DropTargetDropEvent) {
                component.border = originalBorder
                component.repaint()

                if (!dtde.transferable.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
                    dtde.rejectDrop()
                    return
                }
                dtde.acceptDrop(DnDConstants.ACTION_COPY)
                try {
                    @Suppress("UNCHECKED_CAST")
                    val files = dtde.transferable.getTransferData(DataFlavor.javaFileListFlavor) as List<File>
                    val paths = files.map { it.absolutePath }
                    if (paths.isNotEmpty()) {
                        sendToTerminal(paths.joinToString(" "))
                    }
                    dtde.dropComplete(true)
                } catch (e: Exception) {
                    log.warn("Failed to handle file drop", e)
                    dtde.dropComplete(false)
                }
            }
        })
    }

    /**
     * A button or dropdown's input. A slash command typed after a half-written prompt would be
     * appended to it and submitted with it, so a draft is first stashed (ctrl+s): Claude Code
     * puts it back once the command has run. Ctrl+s on an empty box would instead pop an older
     * stash, so it is sent only when the input box shows text.
     */
    private fun sendCommand(text: String) {
        val stash = text.startsWith("/") && hasDraft()
        sendToTerminal(if (stash) "\u0013$text" else text)
    }

    private fun hasDraft(): Boolean = screenLines()?.let(::draftIn) ?: false

    private fun screenLines(): List<String>? {
        val buffer = terminalWidget?.terminalTextBuffer ?: return null
        buffer.lock()
        return try {
            (0 until buffer.screenLinesCount).map { buffer.getLine(it).text }
        } catch (_: Exception) { null } finally { buffer.unlock() }
    }

    /**
     * Set the model or effort for THIS session only. `/model x` and `/effort x` also save x as
     * the default for every new session (and say so); their pickers have a session-only key
     * ("s"). So open the picker, step to [target] reading the screen after each key, press s.
     * Anything unexpected: Esc out and say so, never fall back to saving a default.
     */
    // ---- In-session route: the bundled hooks module (claude-plugin/hooks) runs the request ----
    // Nothing is typed, so the prompt box and the user's draft stay as they are.

    /** The tab's status file; the hooks module reads `<it>.cmd` and answers in `<it>.cmd.done`. */
    @Volatile private var hookBase: Path? = null
    private val hookLock = Any()

    /** The module wrote `<status file>.hook` at session start: it is loaded (a CLI with mods). */
    private fun hookLive(): Boolean = hookBase?.let { Files.exists(Path.of("$it.hook")) } == true

    /** One request to the hooks module, waited on (never on the EDT): its ok, or null with no answer in time. */
    private fun viaHook(kind: String, value: String, timeoutMs: Long = 5000): Boolean? = synchronized(hookLock) {
        val base = hookBase ?: return null
        val cmd = Path.of("$base.cmd")
        val done = Path.of("$base.cmd.done")
        val seq = System.nanoTime().toString()
        try {
            Files.deleteIfExists(done)
            val tmp = Path.of("$base.cmd.tmp")
            val req = com.google.gson.JsonObject().apply { addProperty("seq", seq); addProperty("kind", kind); addProperty("value", value) }
            Files.writeString(tmp, req.toString())
            Files.move(tmp, cmd, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                Thread.sleep(100)
                val answer = try { com.google.gson.JsonParser.parseString(Files.readString(done)).asJsonObject } catch (_: Exception) { null }
                if (answer?.get("seq")?.asString != seq) continue
                Files.deleteIfExists(cmd)
                Files.deleteIfExists(done)
                if (answer.get("ok")?.asBoolean != true) log.warn("hooks module refused $kind $value: ${answer.get("error")?.asString}")
                return answer.get("ok")?.asBoolean == true
            }
            Files.deleteIfExists(cmd)
            null
        } catch (e: Exception) {
            log.warn("hooks module request $kind failed", e)
            null
        }
    }

    /** Model for THIS session: set through Claude's settings, then the user's saved default put back. */
    private fun setModelInSession(target: String) {
        com.clauditor.util.ClauditorExecutor.submit {
            val default = com.clauditor.util.UserModelDefault.read()
            val ok = viaHook("model", target)
            if (ok == null) Thread.sleep(3000)  // a late answer still saves the default: wait it out
            val restored = com.clauditor.util.UserModelDefault.restore(default)
            if (ok != true || !restored) ApplicationManager.getApplication().invokeLater {
                showNotification(
                    if (ok != true) "Couldn't set model to $target for this session"
                    else "Model set to $target, but the default in ~/.claude/settings.json couldn't be put back to ${default ?: "none"}",
                    NotificationType.WARNING
                )
            }
        }
    }

    private fun pickForSession(kind: String, target: String) {
        sendCommand("/$kind\r")
        com.clauditor.util.ClauditorExecutor.submit {
            val ok = try { drivePicker(kind, target) } catch (_: Exception) { false }
            if (!ok) {
                sendToTerminal("\u001b")
                ApplicationManager.getApplication().invokeLater {
                    showNotification("Couldn't set $kind to $target for this session", NotificationType.WARNING)
                }
            }
        }
    }

    private fun drivePicker(kind: String, target: String): Boolean {
        val deadline = System.currentTimeMillis() + 4000
        var steps = 0
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(120)
            val screen = screenLines() ?: return false
            if (screen.none { it.contains(SESSION_ONLY_HINT) }) continue  // picker not drawn yet
            val move = if (kind == "effort") effortMove(screen, target) else modelMove(screen, target)
            when {
                move == null -> return false
                move == 0 -> { sendToTerminal("s"); return true }
                ++steps > 10 -> return false
                kind == "effort" -> sendToTerminal(if (move > 0) "\u001b[C" else "\u001b[D")
                else -> sendToTerminal(if (move > 0) "\u001b[B" else "\u001b[A")
            }
            Thread.sleep(80)
        }
        return false
    }

    fun sendToTerminal(text: String) {
        val process = ptyProcess ?: return
        if (!process.isAlive) return
        try {
            process.outputStream.write(text.toByteArray(StandardCharsets.UTF_8))
            process.outputStream.flush()
        } catch (e: Exception) {
            log.warn("Failed to send input to terminal", e)
        }
    }

    /**
     * Tie a new, forked or new-worktree tab to the session Claude created for it. The status
     * line JSON the plugin captures for this tab carries the real `session_id`, so the link is
     * exact; it used to be guessed from transcript timestamps, which could pick the wrong session
     * or none (the tab then stayed "New Session" and wasn't restored after a restart).
     */
    private fun setupNewSessionLinking(
        sessionService: ClaudeSessionService,
        statusService: ClaudeStatusService,
        persistence: OpenSessionsPersistence,
        tempMonitoringId: String,
        tempStatusFile: Path,
        notifyFile: Path
    ) {
        val listener: (String, ClaudeStatus?) -> Unit = listener@{ sid, status ->
            if (sid != tempMonitoringId || file.sessionId != null) return@listener
            val real = status?.reportedSessionId?.takeIf { it.isNotBlank() } ?: return@listener
            ApplicationManager.getApplication().invokeLater {
                if (project.isDisposed || file.sessionId != null) return@invokeLater
                file.sessionId = real
                val listed = sessionService.getSessions().find { it.sessionId == real }
                listed?.let { file.baseName = it.tabTitle }
                if (file.workingDir == null && listed?.worktreeName != null && project.basePath != null) {
                    file.workingDir = com.clauditor.util.ClaudePathEncoder
                        .worktreeAbsolutePath(project.basePath!!, listed.worktreeName)
                }
                persistence.add(real)
                // Claude keeps writing the temp status/notify paths baked into its env at spawn.
                statusService.stopMonitoring(tempMonitoringId)
                statusService.startMonitoring(real, tempStatusFile, notifyFile)
                syncTitle(listed)
                refreshTabTitle(force = true)
                sessionService.refresh()  // list the new session (and fill its title) now
            }
        }
        statusService.addStatusListener(listener)
        Disposer.register(sessionDisposable, Disposable { statusService.removeStatusListener(listener) })
        // The status may already be in: link from it at once.
        statusService.getStatus(tempMonitoringId)?.let { listener(tempMonitoringId, it) }
    }

    private fun stopLoading() {
        if (loadingStopped.compareAndSet(false, true)) {
            ApplicationManager.getApplication().invokeLater { loadingPanel.stopLoading() }
        }
    }

    /** Tick the cache bar each second while the tab is on screen; subscribe to plan usage. */
    /** Every 2 s, off the EDT: the shells Claude Code has running (◐ while a background command runs). */
    private fun watchShells(process: Process) {
        val busy = java.util.concurrent.atomic.AtomicBoolean(false)
        val timer = javax.swing.Timer(2000) {
            if (!process.isAlive || !busy.compareAndSet(false, true)) return@Timer
            com.clauditor.util.ClauditorExecutor.submit {
                try {
                    val n = com.clauditor.util.BackgroundShells.count(process.toHandle(), com.clauditor.services.OverclauditorConfig.get().waiterCommands)
                    if (n != file.shellsRunning) ApplicationManager.getApplication().invokeLater {
                        file.shellsRunning = n
                        refreshTabTitle()
                    }
                } finally { busy.set(false) }
            }
        }
        timer.start()
        Disposer.register(sessionDisposable, Disposable { timer.stop() })
    }

    private fun startCacheTimer() {
        var ticks = 0
        val timer = javax.swing.Timer(1000) {
            if (!tabShowing) return@Timer
            paintCacheBar()
            if (ticks++ % 3 == 0) { refreshSummary(); syncConfigButtons() }
        }
        timer.initialDelay = 0
        timer.start()
        Disposer.register(sessionDisposable, Disposable { timer.stop() })

        val usage = com.clauditor.services.ClaudeUsageService.getInstance()
        val listener: () -> Unit = { rebuildUsageBars(usage.limits) }
        usage.addListener(listener)
        Disposer.register(sessionDisposable, Disposable { usage.removeListener(listener) })
    }

    private fun rebuildUsageBars(limits: List<com.clauditor.services.ClaudeUsageService.Limit>) {
        usagePanel.removeAll()
        for (l in limits) {
            val pct = l.percent
            usagePanel.add(JProgressBar(0, 100).apply {
                setUI(RoundedProgressBarUI())
                isStringPainted = true
                isOpaque = false
                border = JBUI.Borders.empty(5, 3)
                value = pct?.toInt()?.coerceIn(0, 100) ?: 0
                string = if (pct == null) "${l.label} —" else "${l.label} ${pct.toInt()}%"
                foreground = rampColor((pct ?: 0.0) / 100)
                preferredSize = java.awt.Dimension(JBUI.scale(95), preferredSize.height)
                maximumSize = preferredSize
                alignmentY = 0.5f
                toolTipText = l.resetsAt?.let { "${l.label}: resets in ${formatSpan(java.time.Duration.between(java.time.Instant.now(), it))}" }
                    ?: "${l.label}: no active window"
                cursor = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR)
                addMouseListener(object : java.awt.event.MouseAdapter() {
                    override fun mouseClicked(e: java.awt.event.MouseEvent) = showUsageMenu(e)
                })
            })
        }
        usagePanel.revalidate()
        usagePanel.repaint()
    }

    /** Right-click [c] for "Copy" items: each a label and the text it copies (blank ones are left out). */
    private fun copyMenu(c: JComponent, items: () -> List<Pair<String, String>>) {
        c.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mousePressed(e: java.awt.event.MouseEvent) = maybeShow(e)
            override fun mouseReleased(e: java.awt.event.MouseEvent) = maybeShow(e)
            private fun maybeShow(e: java.awt.event.MouseEvent) {
                if (!e.isPopupTrigger) return
                val actions = items().filter { it.second.isNotBlank() }.map { (label, text) ->
                    object : com.intellij.openapi.project.DumbAwareAction(label, null, AllIcons.Actions.Copy) {
                        override fun actionPerformed(ev: com.intellij.openapi.actionSystem.AnActionEvent) =
                            com.intellij.openapi.ide.CopyPasteManager.getInstance().setContents(java.awt.datatransfer.StringSelection(text.trim()))
                    }
                }
                if (actions.isEmpty()) return
                com.intellij.openapi.ui.popup.JBPopupFactory.getInstance()
                    .createActionGroupPopup(null, com.intellij.openapi.actionSystem.DefaultActionGroup(actions),
                        com.intellij.openapi.actionSystem.DataContext.EMPTY_CONTEXT,
                        com.intellij.openapi.ui.popup.JBPopupFactory.ActionSelectionAid.SPEEDSEARCH, false)
                    .show(com.intellij.ui.awt.RelativePoint(e))
            }
        })
    }

    /** Click on a usage bar: a one-item menu to open the plan's usage page on claude.ai. */
    private fun showUsageMenu(e: java.awt.event.MouseEvent) {
        val group = com.intellij.openapi.actionSystem.DefaultActionGroup(
            object : com.intellij.openapi.project.DumbAwareAction("Open Claude Usage Page", null, AllIcons.General.Web) {
                override fun actionPerformed(ev: com.intellij.openapi.actionSystem.AnActionEvent) =
                    com.intellij.ide.BrowserUtil.browse(USAGE_URL)
            }
        )
        com.intellij.openapi.ui.popup.JBPopupFactory.getInstance()
            .createActionGroupPopup(null, group, com.intellij.openapi.actionSystem.DataContext.EMPTY_CONTEXT,
                com.intellij.openapi.ui.popup.JBPopupFactory.ActionSelectionAid.SPEEDSEARCH, false)
            .show(com.intellij.ui.awt.RelativePoint(e))
    }

    private fun formatSpan(d: java.time.Duration): String {
        val m = d.toMinutes().coerceAtLeast(0)
        return when {
            m >= 1440 -> "${m / 1440}d ${(m % 1440) / 60}h"
            m >= 60 -> "${m / 60}h ${m % 60}m"
            else -> "${m}m"
        }
    }

    // ---- Tab title: pinned, changed only on a few events ----
    //
    // Titles used to follow the transcript's custom title forever, and the original plugin's
    // `claude --name` launch wrote one into every session, so a tab kept its launch name for
    // good. Now the title is pinned (TitleStore) and moves only when:
    //  - the user runs /rename (always wins; no automatic changes after it),
    //  - the CLI writes a new ai-title naming clearly different work (drasticChange),
    //  - the session enters a worktree it has never been in (not back to main or an old one), or
    //  - the session first writes or edits a file (a question turned into work).
    // The last two take the status line's session summary (2-5 words) as the new title.

    /** When a retitle event fired and is waiting for a fresh summary; 0 when none is. */
    private var retitlePendingSince = 0L
    /** Worktree from the first status report; titles aren't pinned before it is known. */
    private var knownWorktree: String? = null



    private fun applyTitle(title: String) {
        val short = com.clauditor.model.shortTitle(title)
        if (file.baseName != short) {
            file.baseName = short
            refreshTabTitle()
        }
    }

    /** API error in the latest reply: red badge, hollow until the tab is looked at; cleared on recovery. */
    private fun syncError(hasError: Boolean) {
        val next = when {
            !hasError -> null
            file.errorState != null -> file.errorState
            FileEditorManager.getInstance(project).selectedFiles.contains(file) -> ClaudeSessionVirtualFile.ErrorState.SEEN
            else -> ClaudeSessionVirtualFile.ErrorState.UNSEEN
        }
        if (next != file.errorState) {
            file.errorState = next
            refreshTabTitle()
        }
    }

    /** List changed: pin a first title, or follow a /rename or a new CLI title. */
    private fun syncTitle(s: com.clauditor.model.SessionDisplay?) {
        val sid = file.sessionId ?: return
        val store = com.clauditor.services.TitleStore
        val e = store.get(sid)
        if (e == null) {
            val title = s?.renamedTitle ?: s?.aiTitle?.takeUnless(::unfitTitle) ?: s?.name?.takeUnless(::unfitTitle)
                ?: summaryGist.takeUnless(::unfitTitle) ?: s?.firstPrompt ?: return
            val wt = knownWorktree
            if (wt == null) { applyTitle(title); return }  // pin once the worktree is known
            // In a worktree, the worktree's name is the session's name.
            val pinned = if (s?.renamedTitle == null && wt.isNotEmpty()) wt else title
            store.put(sid, com.clauditor.services.TitleStore.Entry(pinned, wt, false, s?.aiTitle, s?.renamedTitle, listOf(wt)))
            applyTitle(pinned)
            syncName()
            return
        }
        val fallback = s?.aiTitle?.takeUnless(::unfitTitle) ?: summaryGist.takeUnless(::unfitTitle)
            ?: s?.firstPrompt?.let { com.clauditor.model.shortTitle(it) }?.takeUnless(::unfitTitle)
        store.put(sid, reconcile(e, s?.renamedTitle, s?.aiTitle, fallback))
        applyTitle(store.get(sid)!!.title)
        syncName()
    }

    /** The title to hand Claude as its session name, waiting for the session to be idle. */
    @Volatile private var pendingName: String? = null

    /**
     * Give Claude the pinned title as its session name (`/rename`), so the cross-session address
     * other sessions use (ListAgents, SendMessage) is the worktree or task, not "emberskies-12".
     * Never over a user's own /rename.
     */
    private fun syncName() {
        val e = file.sessionId?.let { com.clauditor.services.TitleStore.get(it) } ?: return
        if (e.renamed != null || isNameFor(e.named, e.title) || unfitTitle(e.title)) { pendingName = null; return }
        // Two sessions in one worktree: the second is "comet-art-2", so each address is unique.
        val taken = FileEditorManager.getInstance(project).openFiles
            .filterIsInstance<ClaudeSessionVirtualFile>()
            .filter { it !== file }
            .mapNotNull { f -> f.sessionId?.let { com.clauditor.services.TitleStore.get(it)?.named } }
            .toSet()
        pendingName = uniqueName(e.title, taken)
        trySendName()
    }

    /** Send a pending /rename once Claude is idle at its prompt (not mid-reply, no dialog open). */
    private fun trySendName() {
        val name = pendingName ?: return
        if (file.isThinking || ptyProcess?.isAlive != true) return
        val screen = screenLines() ?: return
        if (!inputBoxIn(screen)) return
        val sid = file.sessionId ?: return
        val e = com.clauditor.services.TitleStore.get(sid) ?: return
        pendingName = null
        com.clauditor.services.TitleStore.put(sid, e.copy(named = name))
        val clean = name.replace(Regex("\\s+"), " ").trim()
        if (!hookLive()) { sendCommand("/rename $clean\r"); return }
        com.clauditor.util.ClauditorExecutor.submit {
            if (viaHook("rename", clean) == null) sendCommand("/rename $clean\r")
        }
    }

    private fun noteWorktree(wt: String) {
        if (file.currentWorktree != wt) { file.currentWorktree = wt; refreshTabTitle(force = true) }  // the tab's tree icon
        val first = knownWorktree == null
        knownWorktree = wt
        val sid = file.sessionId ?: return
        val e = com.clauditor.services.TitleStore.get(sid)
        if (e == null) {
            if (first) syncTitle(ClaudeSessionService.getInstance(project).getSessions().find { it.sessionId == sid })
            return
        }
        if (e.worktree == wt) return
        // /merge and /push step into main and back: only a worktree never seen before is new work.
        val next = enterWorktree(e, wt)
        com.clauditor.services.TitleStore.put(sid, next)
        if (next.title != e.title) { applyTitle(wt); syncName(); ClaudeSessionService.getInstance(project).refresh() }
    }

    private fun noteWorkStarted() {
        val sid = file.sessionId ?: return
        val e = com.clauditor.services.TitleStore.get(sid) ?: return
        if (e.workStarted) return
        com.clauditor.services.TitleStore.put(sid, e.copy(workStarted = true))
        if (e.worktree.isEmpty()) retitleEvent()  // in a worktree the name is the worktree's
    }

    /** Retitle from the summary: now if it is fresh (written in the last 2 minutes), else at its next write. */
    private fun retitleEvent() {
        val e = file.sessionId?.let { com.clauditor.services.TitleStore.get(it) } ?: return
        if (e.renamed != null) return
        retitlePendingSince = System.currentTimeMillis()
        val cliTitle = e.aiTitle?.takeUnless(::unfitTitle)
        if (cliTitle != null || summaryGist.isNotEmpty() && retitlePendingSince - summaryMtime < 120_000) pinGist()
    }

    private fun pinGist() {
        retitlePendingSince = 0
        val sid = file.sessionId ?: return
        val e = com.clauditor.services.TitleStore.get(sid) ?: return
        if (e.renamed != null || e.worktree.isNotEmpty()) return
        // The summary covers the LATEST request, which may be a side job (another session asking
        // for a fix): the CLI's own title covers the whole session, so it wins when it fits.
        val title = e.aiTitle?.takeUnless(::unfitTitle) ?: summaryGist.takeUnless { it.isEmpty() || unfitTitle(it) } ?: return
        com.clauditor.services.TitleStore.put(sid, e.copy(title = title))
        applyTitle(title)
        syncName()
        ClaudeSessionService.getInstance(project).refresh()  // the list row shows the pinned title too
    }

    /** ~/.claude/statusline-cache/<session>.summary: line 1 the gist, line 2 what to test. Re-read on mtime change. */
    private fun refreshSummary() {
        val sid = file.sessionId ?: return
        val cfg = com.clauditor.services.OverclauditorConfig.get()
        val f = when (cfg.summarySource) {
            com.clauditor.services.OverclauditorConfig.SummarySource.OFF -> { summaryLabel.text = ""; return }
            com.clauditor.services.OverclauditorConfig.SummarySource.FILE ->
                java.io.File(cfg.summaryFile?.replace("{sessionId}", sid) ?: return)
            com.clauditor.services.OverclauditorConfig.SummarySource.BUILTIN -> {
                transcriptPath()?.let { com.clauditor.services.SummaryService.ensure(sid, it) }
                com.clauditor.services.SummaryService.summaryFile(sid).toFile()
            }
        }
        val mtime = f.lastModified()
        if (mtime == 0L || mtime == summaryMtime) return
        summaryMtime = mtime
        val lines = try { f.readLines().map { it.trim() } } catch (_: Exception) { return }
        // A failed summarizer run (logged out, rate limited) can leave its error text in the file:
        // never show it, and never let it become a tab title.
        if (lines.any(::isCliErrorOutput)) return
        // A summarizer that couldn't do the job answers in a sentence, not a gist: show nothing.
        if (lines.getOrNull(0)?.let(::isTitleShaped) == false) return
        summaryGist = lines.getOrNull(0).orEmpty()
        summaryTest = lines.getOrNull(1).orEmpty()
        if (retitlePendingSince > 0 && mtime > retitlePendingSince) pinGist()
        summaryLabel.toolTipText = listOf(summaryGist, summaryTest).filter { it.isNotEmpty() }.joinToString(" - ")
        renderSummary()
    }

    /**
     * "gist - test" in the space the toolbar leaves. One line at the normal size when it fits;
     * otherwise two wrapped lines at the largest smaller size where both fit the row's height;
     * only past the smallest size is the second line cut with an ellipsis.
     */
    private fun renderSummary() {
        data class Word(val text: String, val color: String?, val bold: Boolean)
        val words = mutableListOf<Word>()
        summaryGist.split(' ').filter { it.isNotEmpty() }.forEach { words += Word(it, "#2AA198", false) }
        if (summaryGist.isNotEmpty() && summaryTest.isNotEmpty()) words += Word("-", null, false)
        summaryTest.split(' ').filter { it.isNotEmpty() }.forEach { words += Word(it, "#5FD7FF", true) }
        if (words.isEmpty()) { summaryLabel.text = ""; return }

        val availW = summaryLabel.width - summaryLabel.insets.left - summaryLabel.insets.right
        val availH = summaryLabel.height
        fun metrics(size: Float, bold: Boolean) =
            summaryLabel.getFontMetrics(summaryBaseFont.deriveFont(if (bold) java.awt.Font.BOLD else java.awt.Font.PLAIN, size))
        fun width(w: Word, size: Float) = metrics(size, w.bold).stringWidth(w.text)
        fun wrap(size: Float): List<List<Word>> {
            val space = metrics(size, false).stringWidth(" ")
            val lines = mutableListOf(mutableListOf<Word>())
            var x = 0
            for (w in words) {
                val ww = width(w, size)
                if (lines.last().isNotEmpty() && x + space + ww > availW) { lines += mutableListOf<Word>(); x = 0 }
                x += (if (lines.last().isEmpty()) 0 else space) + ww
                lines.last() += w
            }
            return lines
        }

        val base = summaryBaseFont.size2D
        var size = base
        var lines: List<List<Word>> = listOf(words)
        if (availW > 0) {
            lines = wrap(base)
            if (lines.size > 1) {
                size = MIN_SUMMARY_FONT
                var s = base - 1f
                while (s >= MIN_SUMMARY_FONT) {
                    val l = wrap(s)
                    if (l.size <= 2 && (availH <= 0 || 2 * metrics(s, true).height <= availH)) { size = s; lines = l; break }
                    s -= 1f
                }
                if (size == MIN_SUMMARY_FONT) lines = wrap(size)
                if (lines.size > 2) {
                    // Still too long at the smallest size: keep two lines, end the second with …
                    val second = lines[1].toMutableList()
                    val dots = metrics(size, true).stringWidth("…")
                    val space = metrics(size, false).stringWidth(" ")
                    while (second.size > 1 && second.sumOf { width(it, size) + space } + dots > availW) second.removeAt(second.lastIndex)
                    second[second.lastIndex] = second.last().let { it.copy(text = it.text + "…") }
                    lines = listOf(lines[0], second)
                }
            }
        }

        fun esc(t: String) = com.intellij.openapi.util.text.StringUtil.escapeXmlEntities(t)
        fun html(w: Word): String {
            val t = if (w.bold) "<b>${esc(w.text)}</b>" else esc(w.text)
            return if (w.color != null) "<span style='color:${w.color}'>$t</span>" else t
        }
        // Ask for the one-line width (no more): BoxLayout shrinks it from there when space is short.
        // Measured by the label's own HTML view, which is what is drawn; font metrics on the bare
        // words came out wider and left a gap before the buttons.
        summaryLabel.font = summaryBaseFont
        summaryLabel.text = "<html><nobr>" + words.joinToString(" ") { html(it) } + "</nobr></html>"
        summaryLabel.preferredSize = null
        val natural = summaryLabel.preferredSize.width
        summaryLabel.font = summaryBaseFont.deriveFont(size)
        if (lastSummaryNatural != natural) {
            lastSummaryNatural = natural
            summaryLabel.parent?.revalidate()
        }
        summaryLabel.preferredSize = java.awt.Dimension(natural, 1)
        summaryLabel.maximumSize = java.awt.Dimension(natural, Int.MAX_VALUE)
        summaryLabel.text = "<html><nobr>" + lines.joinToString("<br>") { l -> l.joinToString(" ") { html(it) } } + "</nobr></html>"
    }

    private fun paintCacheBar() {
        val exp = cacheExpiresAt
        if (exp == null) {
            cacheProgress.value = 0
            cacheProgress.string = "Cache: —"
            return
        }
        val ttl = cacheTtl.toMillis()
        val left = java.time.Duration.between(java.time.Instant.now(), exp).toMillis().coerceIn(0, ttl)
        val frac = left.toDouble() / ttl
        cacheProgress.value = (frac * 1000).toInt()
        val secs = left / 1000
        cacheProgress.string = if (left == 0L) "Cache expired" else "Cache %d:%02d".format(secs / 60, secs % 60)
        cacheProgress.foreground = rampColor(1 - frac)
    }

    private fun updateContextBar(status: ClaudeStatus?) {
        ApplicationManager.getApplication().invokeLater {
            val usedPercent = status?.contextUsedPercent
            if (usedPercent == null) {
                // Don't hide the bar if it was previously shown — keep last known values
                return@invokeLater
            }
            val pct = usedPercent.toInt().coerceIn(0, 100)
            contextProgress.value = pct
            contextProgress.string = "Context: $pct%"
            contextProgress.foreground = rampColor(usedPercent / 100)
            thinkingLabel.text = if (status.thinkingEnabled == true) "thinking" else ""
            remainingLabel.text = when {
                status.contextRemainingTokens != null && status.contextWindowSize != null ->
                    "${formatTokens(status.contextRemainingTokens)} / ${formatTokens(status.contextWindowSize)}"
                status.contextRemainingTokens != null ->
                    "${formatTokens(status.contextRemainingTokens)} left"
                else -> ""
            }
            costLabel.text = status.costUsd?.let { String.format("$%.2f", it) } ?: ""
            status.cliVersion?.let { running ->
                versionLinkTarget = running.replace('.', '-')
                val statusService = ClaudeStatusService.getInstance(project)
                statusService.refreshVersions()
                val installed = statusService.getInstalledCliVersion()
                val published = statusService.getPublishedCliVersion()

                val hasPendingUpgrade = installed != null && isNewerVersion(installed, running)
                val hasNewerPublished = published != null
                        && isNewerVersion(published, running)
                        && (installed == null || isNewerVersion(published, installed))

                val starSuffix = if (hasNewerPublished) " *" else ""
                versionLabel.text = if (hasPendingUpgrade) {
                    "v$running (update: v$installed)$starSuffix"
                } else {
                    "v$running$starSuffix"
                }
                versionLabel.foreground = if (hasPendingUpgrade) COLOR_YELLOW
                    else UIManager.getColor("Label.disabledForeground")

                val baseTip = "View release notes for v$running"
                versionLabel.toolTipText =
                    if (hasNewerPublished) "$baseTip — v$published published" else baseTip

                reconnectButton?.let {
                    if (hasPendingUpgrade) {
                        it.icon = com.intellij.icons.AllIcons.Actions.ForceRefresh
                        it.toolTipText = "Reconnect — update available (v$running \u2192 v$installed)"
                    } else {
                        it.icon = com.intellij.icons.AllIcons.Actions.Refresh
                        it.toolTipText = "Reconnect — close and resume this session"
                    }
                }
            }
            contextBar.isVisible = true
        }
    }

    /**
     * Tear down the PTY and all session-scoped state, then re-run startTerminalSession()
     * inside the same FileEditor. Keeping the editor instance means the tab stays put —
     * we don't have to close+reopen the file (which would append the tab to the end of
     * the strip).
     */
    private fun restartSession() {
        try {
            ptyProcess?.destroyForcibly()
        } catch (_: Exception) {}
        ptyProcess = null

        Disposer.dispose(sessionDisposable)
        sessionDisposable = Disposer.newDisposable(rootDisposable, "claude-session")

        focusComponent = null
        historyPanel = null
        historySplitter = null
        lastTitle = null

        // Reset class-level UI components so they don't show stale state until the new PTY reports back.
        // (reconnectButton is rebuilt fresh inside createToolbar — nothing to reset on it here.)
        contextBar.isVisible = false
        contextProgress.value = 0
        contextProgress.string = "Context: —"
        thinkingLabel.text = ""
        remainingLabel.text = ""
        costLabel.text = ""
        versionLabel.text = ""
        versionLinkTarget = null

        // JBLoadingPanel delegates add() into its inner contentPanel but inherits
        // Container.remove(), so removing via loadingPanel itself is a silent no-op —
        // the dead session's UI would stay stacked above the new one, eating clicks.
        currentContent?.let { loadingPanel.contentPanel.remove(it) }
        currentContent = null

        file.isThinking = false
        file.notifyState = null
        file.isUnresponsive = false
        file.isExternallyOpen = false
        refreshTabTitle()

        loadingStopped.set(false)
        loadingPanel.startLoading()
        loadingPanel.revalidate()
        loadingPanel.repaint()

        startTerminalSession()
        // Cover the external→resume path: showExternalPanel skipped persistence.add, but now we have a live PTY.
        file.sessionId?.let { OpenSessionsPersistence.getInstance(project).add(it) }

        // Nothing re-queries getPreferredFocusedComponent on an in-place swap, so
        // without this the prompt isn't typeable until the user switches tabs.
        focusComponent?.let { fc ->
            ApplicationManager.getApplication().invokeLater {
                com.intellij.openapi.wm.IdeFocusManager.getInstance(project).requestFocus(fc, true)
            }
        }
    }

    private fun refreshTabTitle(force: Boolean = false) {
        // The status glyph now lives in the tab icon, not the title text, so the name alone
        // no longer changes when Claude's state cycles. Key the dedup on glyph + name so a
        // pure status change still triggers updateFilePresentation (which refreshes the icon).
        val signature = "${file.statusGlyph()} ${file.computeTabTitle()}"
        if (!force && signature == lastTitle) return
        lastTitle = signature
        ApplicationManager.getApplication().invokeLater {
            (FileEditorManager.getInstance(project) as? FileEditorManagerEx)
                ?.updateFilePresentation(file)
        }
    }

    override fun getComponent(): JComponent = loadingPanel
    override fun getPreferredFocusedComponent(): JComponent? = focusComponent
    override fun getName(): String = file.computeTabTitle()
    override fun isModified(): Boolean = false
    override fun isValid(): Boolean = true
    override fun setState(state: FileEditorState) {}
    override fun addPropertyChangeListener(listener: PropertyChangeListener) {}
    override fun removePropertyChangeListener(listener: PropertyChangeListener) {}
    override fun getFile(): VirtualFile = file
    override fun dispose() { Disposer.dispose(rootDisposable) }

    companion object {
        /**
         * The title rules for a pinned entry when the session list reports [renamedTitle] (the
         * transcript's /rename title) and [aiTitle] (the CLI's own). [fallback] repairs a title
         * that isn't title-shaped. In order: a worktree session pinned before worktree names were
         * titles takes its worktree's name (once); an unfit title is repaired; a user /rename wins
         * (the plugin's own /rename, recorded in `named`, doesn't count); a new CLI title replaces
         * the title only outside a worktree and only for drastically different work.
         */
        /** [base], or base-2, base-3... the first not in [taken]. */
        internal fun uniqueName(base: String, taken: Set<String>): String =
            generateSequence(1) { it + 1 }.map { if (it == 1) base else "$base-$it" }.first { it !in taken }

        /** Whether the session's name [named] was given for [title] (itself, or title-N). */
        internal fun isNameFor(named: String?, title: String): Boolean =
            named != null && (named == title || Regex("^" + Regex.escape(title) + "-\\d+$").matches(named))

        internal fun reconcile(
            e: com.clauditor.services.TitleStore.Entry, renamedTitle: String?, aiTitle: String?, fallback: String?
        ): com.clauditor.services.TitleStore.Entry = when {
            e.renamed == null && e.named == null && e.worktree.isNotEmpty() && e.title != e.worktree -> e.copy(title = e.worktree)
            e.renamed == null && unfitTitle(e.title) -> if (fallback != null) e.copy(title = fallback) else e
            renamedTitle != null && renamedTitle != e.renamed && renamedTitle != e.named -> e.copy(title = renamedTitle, renamed = renamedTitle)
            e.renamed == null && aiTitle != null && aiTitle != e.aiTitle && !unfitTitle(aiTitle) ->
                if (e.worktree.isEmpty() && drasticChange(e.title, aiTitle)) e.copy(title = aiTitle, aiTitle = aiTitle) else e.copy(aiTitle = aiTitle)
            else -> e
        }

        /**
         * The session is now in [wt] ("" for main). Only a worktree never seen before is new work
         * and names the session; /merge and /push step into main and back without retitling.
         */
        internal fun enterWorktree(e: com.clauditor.services.TitleStore.Entry, wt: String): com.clauditor.services.TitleStore.Entry {
            if (e.worktree == wt) return e
            val seen = e.worktrees ?: listOf(e.worktree)
            val entered = wt.isNotEmpty() && wt !in seen && e.renamed == null
            return e.copy(worktree = wt, worktrees = (seen + wt).distinct(), title = if (entered) wt else e.title)
        }

        private const val USAGE_URL = "https://claude.ai/settings/usage"
        /** Both pickers' footers name the session-only key with this phrase. */
        private const val SESSION_ONLY_HINT = "this session only"
        private val EFFORT_LEVELS = listOf("low", "medium", "high", "xhigh", "max")

        /**
         * The /effort picker: a ▲ on the slider over the level labels. 0 when ▲ is over
         * [target], +1/-1 to step right/left, null if the picker can't be read.
         */
        internal fun effortMove(screen: List<String>, target: String): Int? {
            val want = EFFORT_LEVELS.indexOf(target).takeIf { it >= 0 } ?: return null
            for (i in 0 until screen.size - 1) {
                val col = screen[i].indexOf('▲').takeIf { it >= 0 } ?: continue
                val labels = screen[i + 1]
                val centers = EFFORT_LEVELS.map { l -> Regex("\\b$l\\b").find(labels)?.range?.let { (it.first + it.last) / 2 } ?: return null }
                val at = centers.indices.minByOrNull { kotlin.math.abs(centers[it] - col) } ?: return null
                return want.compareTo(at)
            }
            return null
        }

        /**
         * The /model picker: numbered rows, the ❯ one the cursor. 0 when the cursor is on
         * [target] (an alias such as "opus"; the "Default" row never counts), +1/-1 to step
         * down/up, null when the target isn't in the plain list or the cursor can't be found.
         */
        internal fun modelMove(screen: List<String>, target: String): Int? {
            val rowRe = Regex("^\\s*(❯)?\\s*\\d+\\.\\s+(.*)$")
            val rows = screen.mapNotNull { rowRe.find(it) }
            val cursor = rows.indexOfFirst { it.groupValues[1].isNotEmpty() }.takeIf { it >= 0 } ?: return null
            val want = rows.indexOfFirst { val n = it.groupValues[2].trim(); !n.startsWith("Default") && n.lowercase().startsWith(target.lowercase()) }
                .takeIf { it >= 0 } ?: return null
            return want.compareTo(cursor)
        }

        /**
         * Whether Claude Code's input box (the last "❯" line right under a ─ rule) holds typed
         * text. The start-up placeholder ('Try "…"') isn't a draft.
         */
        /** Whether Claude's input box is on screen (it is at its prompt, no picker or dialog). */
        internal fun inputBoxIn(screen: List<String>): Boolean =
            screen.indices.any { i -> i > 0 && screen[i].startsWith("❯") && screen[i - 1].trimStart().startsWith("─") }

        internal fun draftIn(screen: List<String>): Boolean {
            for (i in screen.indices.reversed()) {
                val line = screen[i].trimEnd()
                if (!line.startsWith("❯") || i == 0 || !screen[i - 1].trimStart().startsWith("─")) continue
                val text = line.removePrefix("❯").trim()
                return text.isNotEmpty() && !PLACEHOLDER.matches(text)
            }
            return false
        }
        private val PLACEHOLDER = Regex("^Try \"[^\"]*\"$")

        /** Green at 0 through yellow and orange to red at 1, so every step of usage shows. */
        private fun rampColor(frac: Double): Color {
            val f = frac.coerceIn(0.0, 1.0).toFloat()
            return Color.getHSBColor((1f - f) * 120f / 360f, 0.70f, 0.85f)
        }

        /**
         * The worktree a cwd is in ("" for the main checkout), either slash style: its folder
         * name. An Agent-tool worktree's folder is a generated `agent-<hex>` id, so it goes by its
         * branch once the agent has named one (user, 2026-11-21: a tab read "agent-a2c7…" for
         * branch `fable-explosion`); the default `worktree-agent-<hex>` branch leaves the folder.
         */
        internal fun worktreeOf(cwd: String, branchOf: (String) -> String? = ::branchOf): String {
            val m = Regex("^(.*?[/\\\\]\\.claude[/\\\\]worktrees[/\\\\])([^/\\\\]+)").find(cwd) ?: return ""
            val folder = m.groupValues[2]
            if (!AGENT_FOLDER.matches(folder)) return folder
            val branch = branchOf(m.groupValues[1] + folder)
            return if (branch.isNullOrBlank() || branch == "worktree-$folder") folder else branch
        }
        private val AGENT_FOLDER = Regex("^agent-[0-9a-f]{8,}$")

        /** The branch checked out in the worktree at [dir], from its `.git` file and HEAD; null if detached or unreadable. */
        private fun branchOf(dir: String): String? = try {
            val gitFile = java.nio.file.Path.of(dir, ".git")
            val gitDir = java.nio.file.Files.readString(gitFile).trim().removePrefix("gitdir:").trim()
                .let { gitFile.parent.resolve(it) }
            java.nio.file.Files.readString(gitDir.resolve("HEAD")).trim()
                .takeIf { it.startsWith("ref: refs/heads/") }?.removePrefix("ref: refs/heads/")
        } catch (_: Exception) { null }

        private const val MIN_SUMMARY_FONT = 9f

        private val ERROR_TEXT = Regex(
            "(?i)\\b(error|errors|invalid api key|api key|/login|please run|log ?in|unauthori[sz]ed|forbidden|" +
                "rate.?limit|usage limit|limit reached|overloaded|credit balance|quota|failed|failure|exception|timed? ?out|" +
                "not logged|authenticat\\w*|permission denied)\\b"
        )

        /** Titles are conservative: anything that reads like an error never becomes one. */
        internal fun looksLikeError(text: String): Boolean = ERROR_TEXT.containsMatchIn(text)

        /**
         * Whether [text] can't be a tab title: it reads like an error, or it isn't shaped like a
         * title. A summarizer that couldn't do its job answers in a sentence ("Cannot build the
         * status line: the images did not come through..."), and no word list catches every one;
         * a title is short, has no colon, code or path, and doesn't end in a full stop.
         */
        internal fun unfitTitle(text: String): Boolean {
            val t = text.trim()
            return t.isEmpty() || looksLikeError(t) || !isTitleShaped(t)
        }

        private val STOP = setOf("the", "and", "for", "with", "from", "into", "onto", "fix", "fixes", "fixing", "add", "update")

        private fun contentWords(t: String): Set<String> =
            t.lowercase().split(Regex("[^a-z0-9]+")).filter { it.length >= 3 && it !in STOP }.map { it.removeSuffix("s") }.toSet()

        /** Whether [new] names clearly different work from [current]: at most a third of the smaller title's words shared. */
        internal fun drasticChange(current: String, new: String): Boolean {
            val a = contentWords(current)
            val b = contentWords(new)
            if (a.isEmpty() || b.isEmpty()) return true
            return (a intersect b).size.toDouble() / minOf(a.size, b.size) <= 1.0 / 3
        }

        internal fun isTitleShaped(t: String): Boolean =
            t.length <= 48 && t.split(Regex("\\s+")).size <= 8 && t.none { it == ':' || it == '`' || it == '/' || it == '\\' } &&
                !t.endsWith(".")

        private val CLI_ERROR = Regex(
            "(?i)(invalid api key|please run /login|not logged in|api error|authentication_error|" +
                "rate limit|overloaded_error|credit balance|usage limit|\\b(401|403|429|500|529)\\b.*error)"
        )

        /** Summary text is narrower: only what a failed `claude -p` prints is hidden. */
        internal fun isCliErrorOutput(text: String): Boolean = CLI_ERROR.containsMatchIn(text)
        /** Room the combo's value painter needs beyond the bare text (its left inset). */
        private const val COMBO_TEXT_PAD = 10

        /** A Write/Edit tool call anywhere in a transcript line (JSON spacing may vary). */
        private val EDIT_OR_WRITE = Regex("\"name\"\\s*:\\s*\"(Edit|Write)\"")

        private val COLOR_GREEN = Color(0x5B, 0xA8, 0x5B)
        private val COLOR_YELLOW = Color(0xD4, 0xA0, 0x1E)
        private val COLOR_RED = Color(0xD4, 0x4B, 0x4B)
        private val COLOR_ORANGE = Color(0xE0, 0x7B, 0x2E)
        private val COLOR_BLUE = Color(0x4A, 0x90, 0xD9)
        private val COLOR_PURPLE = Color(0xA8, 0x6B, 0xD6)
        private val COLOR_GRAY = Color(0x8C, 0x8C, 0x8C)

        private val MODEL_COLORS = linkedMapOf(
            "fable" to COLOR_BLUE, "opus" to COLOR_PURPLE, "sonnet" to COLOR_ORANGE, "haiku" to COLOR_GREEN
        )
        private val EFFORT_COLORS = mapOf(
            "low" to COLOR_GRAY, "medium" to COLOR_BLUE, "high" to COLOR_YELLOW, "xhigh" to COLOR_ORANGE, "max" to COLOR_RED
        )

        /** Project skills sent as slash commands from the git row, in display order. */

        /** Version shown beside each model; seeded with current releases, updated from the status line. */
        private val MODEL_VERSIONS = java.util.concurrent.ConcurrentHashMap(
            mapOf("fable" to "5.2", "opus" to "5.5", "sonnet" to "5.5", "haiku" to "5.5")
        )

        private const val GIT_TIMEOUT_MS = 15_000L
        private const val GIT_OUTPUT_LIMIT = 400

        // Worktree toolbar button labels. A running operation appends [BUSY_SUFFIX]; the label is
        // restored in a finally so it can't stick on a failure or an early return.
        private const val UPDATE_LABEL = "↓ Update"
        private const val MERGE_LABEL = "↑ Merge to project"
        private const val BUSY_SUFFIX = "…"

        /**
         * Substring → interpretation, checked in order, first match wins. Deliberately short:
         * every entry is a failure mode we can name with confidence. Anything not listed shows
         * git's raw output, which is a better answer than a confident wrong one.
         */
        private val GIT_FAILURE_HINTS: List<Pair<String, String>> = listOf(
            "not possible to fast-forward" to
                "The project branch has commits the worktree doesn't. Update the worktree first, then merge.",
            "would be overwritten by" to
                "There are uncommitted changes in the target directory. Commit or stash them first.",
            "cannot rebase: you have unstaged changes" to
                "The worktree has uncommitted changes. Commit or stash them first.",
            "please commit your changes or stash them" to
                "There are uncommitted changes in the target directory. Commit or stash them first.",
            "already a rebase-merge directory" to
                "A rebase is already in progress here — finish it with git rebase --continue or --abort.",
            "index.lock" to
                "Another git process is running in this repository. Wait for it to finish, or remove a stale index.lock.",
            "refusing to merge unrelated histories" to
                "These branches share no history, so git won't merge them.",
            "not something we can merge" to
                "That branch doesn't exist from the project's point of view.",
            "does not point to a valid object" to
                "The branch reference is broken or was deleted."
        )

        private fun formatTokens(tokens: Long): String = when {
            tokens >= 1_000_000 -> String.format("%.1fM", tokens / 1_000_000.0)
            tokens >= 1_000 -> String.format("%.0fk", tokens / 1_000.0)
            else -> tokens.toString()
        }

        private fun isNewerVersion(a: String, b: String): Boolean {
            val pa = a.split('.').map { it.toIntOrNull() ?: 0 }
            val pb = b.split('.').map { it.toIntOrNull() ?: 0 }
            val n = maxOf(pa.size, pb.size)
            for (i in 0 until n) {
                val ai = pa.getOrElse(i) { 0 }
                val bi = pb.getOrElse(i) { 0 }
                if (ai != bi) return ai > bi
            }
            return false
        }
    }
}
