package com.clauditor.toolwindow

import com.clauditor.util.ClaudePathEncoder
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.terminal.JBTerminalWidget
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBList
import com.intellij.util.Alarm
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Container
import java.nio.file.Files
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.*

/** One Q&A entry as drawn: a snapshot of its [QaPair], plus where to find it in the terminal. */
data class QaView(
    val question: String,
    val bench: Boolean,
    val unlinked: Boolean,
    val sections: List<QaSection>,
    /** First line of the question, as searched for in the terminal buffer. */
    val searchKey: String,
    /** Which match of [searchKey] in the terminal, oldest first. */
    val occurrence: Int
) {
    constructor(p: QaPair, searchKey: String, occurrence: Int) :
        this(p.question, p.bench, p.unlinked, p.sections(), searchKey, occurrence)
}

data class MessageEntry(
    val text: String,
    val searchKey: String,
    /** Typed by the user, not sent by a plugin (the bench), a peer session, a task or the harness. */
    val mine: Boolean = true
)

/**
 * Reads user messages from the session JSONL and displays them as a clickable list.
 * Clicking searches the terminal text buffer for the message and scrolls to it.
 */
class MessageHistoryPanel(
    private val project: Project,
    private val widget: JBTerminalWidget,
    private val sessionIdProvider: () -> String?,
    private val workingDirProvider: () -> String?,
    parent: Disposable,
    /** Q&A wants a wide panel to read answers in; the editor resizes its splitter. */
    private val onWide: (Boolean) -> Unit = {}
) : JPanel(BorderLayout()), Disposable {

    private val log = Logger.getInstance(MessageHistoryPanel::class.java)
    private val listModel = DefaultListModel<MessageEntry>()
    private val list = JBList(listModel)
    private val gson = Gson()
    private val refreshAlarm = Alarm(Alarm.ThreadToUse.POOLED_THREAD, this)

    // Transcripts reach tens of MB, so parse only what was appended since the last pass
    // rather than the whole file every 3s. [entries] accumulates across passes.
    private val entries = mutableListOf<MessageEntry>()
    private val tail = com.clauditor.util.JsonlTailReader()
    private var lastPath: java.nio.file.Path? = null
    @Volatile private var visible = false
    /** Show only what the user typed (no bench, peer-session, task or harness messages): on by default. */
    private val onlyMine = JCheckBox("Typed", true).apply {
        toolTipText = "Hide messages from plugins, other sessions, background tasks and Claude Code itself"
        isOpaque = false
    }

    /** Q&A: each typed question with Claude's reply under it, read from the transcript on disk. */
    private val qa = QaCollector()
    private val messagesMode = JRadioButton("Messages", true).apply { isOpaque = false; isFocusable = false }
    private val qaMode = JRadioButton("Q&A").apply { isOpaque = false; isFocusable = false }
    private val cards = java.awt.CardLayout()
    private val center = JPanel(cards)
    private val qaPane = JTextPane().apply {
        isEditable = false
        border = JBUI.Borders.empty(6, 8)
    }
    private val qaScroll = ScrollPaneFactory.createScrollPane(qaPane)
    /** Narrows Q&A to questions whose own text or answer holds this phrase (QaPhrase). */
    private val qaFilter = com.intellij.ui.SearchTextField(false).apply {
        textEditor.emptyText.text = "Filter"
    }
    /** Shows only mid-turn questions no reply could be linked to. */
    private val qaUnlinked = JCheckBox("Unlinked").apply {
        toolTipText = "Only questions sent mid-turn that no reply could be matched to"
        isOpaque = false
    }
    /** The last pairs read, so the filter redraws without a transcript read. */
    private var qaShown: List<QaView> = emptyList()
    /** Where each drawn question sits in [qaPane], for click-to-scroll. */
    private var qaRanges: List<Pair<IntRange, QaView>> = emptyList()

    init {
        border = JBUI.Borders.empty()
        preferredSize = java.awt.Dimension(JBUI.scale(220), 0)

        list.cellRenderer = MessageEntryRenderer()
        list.selectionMode = ListSelectionModel.SINGLE_SELECTION

        list.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                val idx = list.locationToIndex(e.point)
                if (idx < 0) return
                if (!list.getCellBounds(idx, idx).contains(e.point)) return
                scrollToMessage(idx)
            }
        })

        val header = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(4, 8)
            val label = JLabel("Messages")
            label.font = label.font.deriveFont(java.awt.Font.BOLD)
            add(label, BorderLayout.WEST)
            val modes = JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 0, 0)).apply {
                isOpaque = false
                add(messagesMode); add(qaMode)
            }
            add(modes, BorderLayout.CENTER)
            add(onlyMine, BorderLayout.SOUTH)
        }
        ButtonGroup().apply { add(messagesMode); add(qaMode) }
        onlyMine.addActionListener { showEntries(synchronized(this) { entries.toList() }) }
        messagesMode.addActionListener { setQaMode(false) }
        qaMode.addActionListener { setQaMode(true) }

        center.add(ScrollPaneFactory.createScrollPane(list), "messages")
        val qaTop = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(2, 8)
            add(qaFilter, BorderLayout.CENTER)
            add(qaUnlinked, BorderLayout.EAST)
        }
        center.add(JPanel(BorderLayout()).apply {
            add(qaTop, BorderLayout.NORTH)
            add(qaScroll, BorderLayout.CENTER)
        }, "qa")
        qaFilter.addDocumentListener(object : com.intellij.ui.DocumentAdapter() {
            override fun textChanged(e: javax.swing.event.DocumentEvent) = showQa(qaShown)
        })
        qaUnlinked.addActionListener { showQa(qaShown) }
        // A click on a question scrolls the terminal to where it was asked.
        qaPane.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                val pos = qaPane.viewToModel2D(e.point)
                val hit = qaRanges.firstOrNull { pos in it.first } ?: return
                scrollToKey(hit.second.searchKey, hit.second.occurrence)
            }
        })
        qaPane.addMouseMotionListener(object : java.awt.event.MouseMotionAdapter() {
            override fun mouseMoved(e: MouseEvent) {
                val pos = qaPane.viewToModel2D(e.point)
                qaPane.cursor = java.awt.Cursor.getPredefinedCursor(
                    if (qaRanges.any { pos in it.first }) java.awt.Cursor.HAND_CURSOR else java.awt.Cursor.TEXT_CURSOR)
            }
        })
        add(header, BorderLayout.NORTH)
        add(center, BorderLayout.CENTER)

        Disposer.register(parent, this)
        trackVisibility()
        ApplicationManager.getApplication().executeOnPooledThread { loadMessages() }
        scheduleRefresh()
    }

    private fun scheduleRefresh() {
        if (refreshAlarm.isDisposed) return
        refreshAlarm.addRequest({
            // Nothing to show while the sidebar is collapsed, and the tail read makes
            // catching up on becoming visible cheap.
            if (visible) loadMessages()
            scheduleRefresh()
        }, 3000)
    }

    /** Reload immediately when the sidebar is opened, rather than waiting out the tick. */
    private fun trackVisibility() {
        visible = isShowing
        addHierarchyListener { e ->
            if (e.changeFlags and java.awt.event.HierarchyEvent.SHOWING_CHANGED.toLong() == 0L) return@addHierarchyListener
            val nowVisible = isShowing
            val became = nowVisible && !visible
            visible = nowVisible
            if (became) ApplicationManager.getApplication().executeOnPooledThread { loadMessages() }
        }
    }

    /**
     * Parse whatever has been appended to the transcript since the last call and append the
     * new user messages to the list.
     *
     * Synchronized because the alarm thread, the visibility listener, and construction can
     * all reach it; the tail state must not interleave.
     */
    @Synchronized
    private fun loadMessages() {
        val sessionId = sessionIdProvider() ?: return
        val cwd = workingDirProvider() ?: project.basePath ?: return
        // A session that entered a worktree mid-way keeps writing its transcript under the
        // project dir it STARTED in, not the worktree's, so fall back to wherever it lives.
        val jsonlPath = lastPath?.takeIf { it.fileName.toString() == "$sessionId.jsonl" && Files.exists(it) }
            ?: ClaudePathEncoder.projectDirCandidates(cwd)
                .map { it.resolve("$sessionId.jsonl") }
                .firstOrNull { Files.exists(it) }
            ?: com.clauditor.util.SessionSettings.locate(sessionId, null)
            ?: return

        // A different transcript (session linked or rebound) invalidates the tail state.
        if (jsonlPath != lastPath) {
            lastPath = jsonlPath
            tail.reset()
            entries.clear()
            qa.clear()
        }

        // Only repaint when the *list* changed: appended lines are mostly assistant/tool
        // records, and rebuilding the model on every one would churn the EDT for nothing.
        var changed = false
        var qaChanged = false
        try {
            tail.consume(
                jsonlPath,
                onRestart = { entries.clear(); qa.clear(); changed = true; qaChanged = true },
                onLine = { line ->
                    val obj = parseObject(line) ?: return@consume
                    (parseUserRecord(obj) ?: parseQueuedRecord(obj))?.let { entries.add(it); changed = true }
                    if (qa.accept(obj)) qaChanged = true
                }
            )
        } catch (_: Exception) {
            return
        }
        if (changed) {
            val snapshot = entries.toList()
            ApplicationManager.getApplication().invokeLater { showEntries(snapshot) }
        }
        if (qaChanged) {
            val seen = HashMap<String, Int>()
            val views = qa.pairs.map { p ->
                val key = p.question.lineSequence().first().trim().take(40)
                QaView(p, key, seen.merge(key, 1, Int::plus)!!)
            }
            ApplicationManager.getApplication().invokeLater { qaShown = views; showQa(views) }
        }
    }

    private fun parseObject(line: String): JsonObject? =
        if (line.isBlank()) null else try { gson.fromJson(line, JsonObject::class.java) } catch (_: Exception) { null }

    private fun setQaMode(on: Boolean) {
        cards.show(center, if (on) "qa" else "messages")
        onlyMine.isVisible = !on
        onWide(on)
    }

    /** Fill the Q&A view, newest question first, its answer under it, narrowed by the filter
     *  box and the Unlinked box. Keeps the reader's scroll position across the 3s refresh. EDT only. */
    private fun showQa(views: List<QaView>) {
        val bar = qaScroll.verticalScrollBar
        val keep = bar.value
        val doc = javax.swing.text.DefaultStyledDocument()
        val base = list.font
        fun style(bold: Boolean = false, italic: Boolean = false, color: java.awt.Color, above: Int = 0, below: Int = 0, size: Int = base.size) =
            javax.swing.text.SimpleAttributeSet().apply {
                javax.swing.text.StyleConstants.setBold(this, bold)
                javax.swing.text.StyleConstants.setItalic(this, italic)
                javax.swing.text.StyleConstants.setFontFamily(this, base.family)
                javax.swing.text.StyleConstants.setFontSize(this, size)
                javax.swing.text.StyleConstants.setForeground(this, color)
                javax.swing.text.StyleConstants.setSpaceAbove(this, JBUI.scale(above).toFloat())
                javax.swing.text.StyleConstants.setSpaceBelow(this, JBUI.scale(below).toFloat())
            }
        val q = style(bold = true, color = com.intellij.ui.JBColor.namedColor("Link.activeForeground", com.intellij.ui.JBColor.BLUE), above = 12)
        val label = style(italic = true, color = com.intellij.ui.JBColor.GRAY, above = 4, size = base.size - 1)
        val warn = style(italic = true, color = com.intellij.ui.JBColor.namedColor("Label.errorForeground", com.intellij.ui.JBColor.RED), above = 4, size = base.size - 1)
        val a = style(color = com.intellij.ui.JBColor.foreground(), below = 2)
        fun put(text: String, attrs: javax.swing.text.AttributeSet): IntRange {
            val at = doc.length
            doc.insertString(at, text + "\n", null)
            doc.setParagraphAttributes(at, doc.length - at, attrs, false)
            doc.setCharacterAttributes(at, doc.length - at, attrs, true)
            return at until doc.length
        }
        val phrase = QaPhrase.regex(qaFilter.text)
        // The editor's own search-result colours, so a match reads in any theme.
        val found = com.intellij.openapi.editor.colors.EditorColorsManager.getInstance().globalScheme
            .getAttributes(com.intellij.openapi.editor.colors.EditorColors.TEXT_SEARCH_RESULT_ATTRIBUTES)
        val hit = javax.swing.text.SimpleAttributeSet().apply {
            javax.swing.text.StyleConstants.setBackground(this, found?.backgroundColor ?: com.intellij.ui.JBColor.YELLOW)
            found?.foregroundColor?.let { javax.swing.text.StyleConstants.setForeground(this, it) }
        }
        fun mark(text: String, at: Int) {
            if (phrase == null) return
            for (r in QaPhrase.ranges(phrase, text)) doc.setCharacterAttributes(at + r.first, r.last - r.first + 1, hit, false)
        }
        val ranges = ArrayList<Pair<IntRange, QaView>>()
        for (v in views.asReversed()) {
            if (qaUnlinked.isSelected && !v.unlinked) continue
            val sections = QaPhrase.shown(phrase, v.question, v.sections) ?: continue
            val prefix = if (v.bench) "Bench: " else "Q: "
            val qr = put(prefix + v.question, q)
            mark(v.question, qr.first + prefix.length)
            ranges += qr to v
            if (sections.isEmpty()) put("\u2026", a)
            for (s in sections) {
                if (s.label != null) put(s.label, if (s.label == "no linked answer") warn else label)
                if (s.text.isNotEmpty()) mark(s.text, put(s.text, a).first)
            }
        }
        qaRanges = ranges
        qaPane.styledDocument = doc
        SwingUtilities.invokeLater { bar.value = keep }
    }

    /** Fill the list from [all], newest first, leaving out what the user did not type while
     *  the box is ticked. EDT only. */
    private fun showEntries(all: List<MessageEntry>) {
        listModel.clear()
        all.asReversed().filter { !onlyMine.isSelected || it.mine }.forEach { listModel.addElement(it) }
    }

    private fun scrollToMessage(listIndex: Int) {
        val entry = listModel.getElementAt(listIndex)
        val searchKey = entry.searchKey.take(40)

        // Count the OLDER entries (below it: the list is newest first) that share the search
        // key, the order they appear in the terminal
        var targetOccurrence = 1
        for (i in listIndex + 1 until listModel.size()) {
            if (listModel.getElementAt(i).searchKey.take(40) == searchKey) {
                targetOccurrence++
            }
        }
        scrollToKey(searchKey, targetOccurrence)
    }

    /** Scroll the terminal to the [targetOccurrence]th line holding [searchKey]. */
    private fun scrollToKey(searchKey: String, targetOccurrence: Int) {
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val textBuffer = widget.terminalTextBuffer
                var found = 0

                textBuffer.lock()
                var targetRow: Int? = null
                val historyLines: Int
                val screenLines: Int
                try {
                    historyLines = textBuffer.historyLinesCount
                    screenLines = textBuffer.screenLinesCount
                    for (row in -historyLines until screenLines) {
                        val lineText = textBuffer.getLine(row).getText().trim()
                        if (lineText.contains(searchKey)) {
                            found++
                            if (found == targetOccurrence) {
                                targetRow = row
                                break
                            }
                        }
                    }
                } finally {
                    textBuffer.unlock()
                }

                if (targetRow != null) {
                    ApplicationManager.getApplication().invokeLater {
                        doScroll(targetRow, historyLines)
                    }
                } else {
                    // Dump some buffer lines for debugging
                    val sampleLines = mutableListOf<String>()
                    textBuffer.lock()
                    try {
                        val h = textBuffer.historyLinesCount
                        val s = textBuffer.screenLinesCount
                        val start = -h
                        val end = minOf(start + 30, s)
                        for (row in start until end) {
                            val lt = textBuffer.getLine(row).getText()
                            sampleLines.add("  row=$row: [${lt.take(80)}]")
                        }
                    } finally {
                        textBuffer.unlock()
                    }
                    log.info("Message not found in terminal buffer: searchKey='$searchKey', historyLines=$historyLines, screenLines=$screenLines\nSample lines:\n${sampleLines.joinToString("\n")}")
                }
            } catch (e: Exception) {
                log.warn("Failed to search terminal buffer", e)
            }
        }
    }

    private fun doScroll(row: Int, historyLines: Int) {
        try {
            val scrollBar = findScrollBar(widget)
            if (scrollBar != null) {
                val target = row + historyLines
                scrollBar.value = target.coerceIn(scrollBar.minimum, scrollBar.maximum - scrollBar.visibleAmount)
            } else {
                log.warn("Could not find scrollbar in terminal widget")
            }
        } catch (e: Exception) {
            log.warn("Failed to scroll terminal", e)
        }
    }

    private fun findScrollBar(container: Container): JScrollBar? {
        for (comp in container.components) {
            if (comp is JScrollBar && comp.orientation == JScrollBar.VERTICAL) return comp
            if (comp is Container) {
                val found = findScrollBar(comp)
                if (found != null) return found
            }
        }
        return null
    }

    override fun dispose() {}

    companion object {
        private val sharedGson = Gson()

        /** A message that starts with `<`: a harness record, not something the user typed. */
        fun isTagged(text: String): Boolean = text.trimStart().startsWith("<")

        /**
         * Whether a user record is something the user typed. Claude Code marks each one with
         * `origin.kind`: `human` for the prompt box; `plugin` (the bench inbox), `peer` (another
         * session's message), `task-notification`, `auto-continuation` otherwise. Records with no
         * origin are the harness's own (slash-command echoes, interrupts, skill bodies) or come
         * from a CLI too old to write one; those count as typed only when they are plain text.
         */
        fun isMine(obj: JsonObject, text: String): Boolean {
            val kind = obj.getAsJsonObject("origin")?.get("kind")?.asString
            if (kind != null) return kind == "human"
            if (obj.get("isMeta")?.asBoolean == true) return false
            if (obj.get("isCompactSummary")?.asBoolean == true) return false
            val t = text.trimStart()
            return !isTagged(t) && !t.startsWith("[Request interrupted")
        }

        /** A user message from one transcript line, or null for any other record type. */
        fun parseUserRecord(line: String): MessageEntry? {
            if (line.isBlank()) return null
            return try { parseUserRecord(sharedGson.fromJson(line, JsonObject::class.java)) } catch (_: Exception) { null }
        }

        /** A user message from one parsed transcript record, or null for any other record type. */
        fun parseUserRecord(obj: JsonObject): MessageEntry? {
            if (obj.get("type")?.takeIf { it.isJsonPrimitive }?.asString != "user") return null
            val text = extractText(obj) ?: return null
            // Use the first line as the search key for terminal buffer matching
            val firstLine = text.lineSequence().first().trim()
            return if (firstLine.isEmpty()) null else MessageEntry(text, firstLine, isMine(obj, text))
        }

        /** A question typed while Claude was busy: queued, then handed to it mid-turn. */
        fun parseQueuedRecord(obj: JsonObject): MessageEntry? {
            if (obj.get("type")?.takeIf { it.isJsonPrimitive }?.asString != "attachment") return null
            val a = obj.getAsJsonObject("attachment") ?: return null
            if (a.get("type")?.takeIf { it.isJsonPrimitive }?.asString != "queued_command") return null
            if (a.getAsJsonObject("origin")?.get("kind")?.takeIf { it.isJsonPrimitive }?.asString != "human") return null
            val text = QaCollector.promptText(a.get("prompt")) ?: return null
            val firstLine = text.lineSequence().first().trim()
            return if (firstLine.isEmpty()) null else MessageEntry(text, firstLine, true)
        }

        fun extractText(obj: JsonObject): String? {
            val message = obj.getAsJsonObject("message") ?: return null
            val content = message.get("content") ?: return null
            return when {
                content.isJsonPrimitive -> content.asString
                content.isJsonArray -> {
                    content.asJsonArray
                        .firstOrNull { it.isJsonObject && it.asJsonObject.get("type")?.asString == "text" }
                        ?.asJsonObject?.get("text")?.asString
                }
                else -> null
            }
        }
    }

    private class MessageEntryRenderer : ColoredListCellRenderer<MessageEntry>() {
        override fun customizeCellRenderer(
            list: JList<out MessageEntry>,
            value: MessageEntry,
            index: Int,
            selected: Boolean,
            hasFocus: Boolean
        ) {
            icon = AllIcons.General.User
            val preview = value.text.lineSequence().first().let {
                if (it.length > 50) it.take(47) + "\u2026" else it
            }
            append(preview, SimpleTextAttributes.REGULAR_ATTRIBUTES)
        }
    }
}
