package com.clauditor.util

import com.intellij.ide.plugins.DynamicPluginListener
import com.intellij.ide.plugins.IdeaPluginDescriptor
import com.intellij.openapi.application.PathManager
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/**
 * Where the plugin keeps its own files. Caches live in the IDE's system folder (the
 * platform-standard place), not the user's home, and are removed with the plugin. The only
 * file in the home folder is the user-written ~/.overclauditor/config.json.
 */
object OcPaths {
    private const val PLUGIN_ID = "com.overclauditor"

    /** Session-list index, pinned titles, built-in summaries. */
    val dataDir: Path by lazy {
        val dir = Path.of(PathManager.getSystemPath(), "overclauditor")
        migrateFromHome(dir)
        dir
    }

    /** Builds before this one kept caches in ~/.overclauditor; move them once. */
    private fun migrateFromHome(dir: Path) {
        val old = Path.of(System.getProperty("user.home"), ".overclauditor")
        for (name in listOf("session-index", "titles.json", "summary")) {
            val from = old.resolve(name)
            val to = dir.resolve(name)
            if (!Files.exists(from) || Files.exists(to)) continue
            try {
                Files.createDirectories(dir)
                Files.move(from, to)
            } catch (_: Exception) {}
        }
    }

    private val BUNDLED = listOf(
        ".claude-plugin/plugin.json", "commands/merge.md", "commands/push.md", "commands/pull.md",
        "scripts/git-merge-lock.sh", "hooks/hooks.json", "hooks/register.ts"
    )

    /**
     * The Claude Code plugin bundled in this jar (commands /overclauditor:merge, :push, :pull, and the
     * hooks module that runs the model dropdown and session naming inside the session),
     * unpacked into [dataDir] and passed to each session with --plugin-dir. Nothing goes into
     * ~/.claude; it is rewritten only when the bundled copy changes. Null if unpacking failed.
     */
    fun bundledClaudePlugin(): Path? = try {
        val root = dataDir.resolve("claude-plugin")
        for (rel in BUNDLED) {
            val bytes = OcPaths::class.java.getResourceAsStream("/claude-plugin/$rel")?.use { it.readBytes() } ?: return null
            val target = root.resolve(rel)
            if (!Files.exists(target) || !Files.readAllBytes(target).contentEquals(bytes)) {
                Files.createDirectories(target.parent)
                Files.write(target, bytes)
                if (rel.endsWith(".sh")) target.toFile().setExecutable(true)
            }
        }
        root
    } catch (_: Exception) { null }

    const val STATUSLINE_SCRIPT = "clauditor-statusline.sh"
    const val NOTIFY_SCRIPT = "clauditor-notify.sh"
    private val SHARED_SCRIPTS = setOf(STATUSLINE_SCRIPT, NOTIFY_SCRIPT)

    /**
     * A hook or status-line script every session's --settings names. The path is fixed and the
     * file is never deleted while the plugin is installed: a `claude` process keeps running
     * through a plugin update or IDE restart and calls the path its settings named at launch,
     * so a per-instance temp name that dispose deleted broke every older session's hooks
     * (exit 127). Rewritten (atomically) only when the text changes, so a running session picks
     * up a new build's script; the scripts read everything per-session from the environment.
     * They live in [dataDir], not $TMPDIR: macOS deletes temp files unused for three days, and
     * every session's hooks then failed (exit 127) until the next launch rewrote them.
     */
    @Synchronized
    fun sharedScript(name: String, text: String, dir: Path = dataDir.resolve("scripts")): Path {
        Files.createDirectories(dir)
        val target = dir.resolve(name)
        val bytes = text.toByteArray()
        val current = try { Files.readAllBytes(target) } catch (_: Exception) { null }
        if (current == null || !current.contentEquals(bytes) || !Files.isExecutable(target)) {
            val tmp = Files.createTempFile(dir, "$name.", ".tmp")
            Files.write(tmp, bytes)
            tmp.toFile().setExecutable(true)
            try {
                Files.move(tmp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            } catch (e: Exception) {
                // Windows refuses to replace a file a hook has open; keep the old one this time.
                Files.deleteIfExists(tmp)
                if (current == null) throw e
            }
        }
        return target
    }

    /**
     * Temp files the status line, notify hooks and launch settings leave if the IDE dies
     * mid-session. The shared scripts stay unless [includeShared] (uninstall).
     */
    fun sweepStaleTempFiles(
        maxAgeMs: Long = 24L * 3600 * 1000,
        includeShared: Boolean = false,
        dir: File = File(System.getProperty("java.io.tmpdir"))
    ) {
        val now = System.currentTimeMillis()
        dir.listFiles { f -> f.name.startsWith("clauditor-") }
            ?.filter { includeShared || it.name !in SHARED_SCRIPTS }
            ?.filter { now - it.lastModified() > maxAgeMs }
            ?.forEach { runCatching { it.delete() } }
    }

    /** Uninstall (or disable): remove the caches and temp files so nothing is left behind. */
    class CleanupOnUnload : DynamicPluginListener {
        override fun beforePluginUnload(pluginDescriptor: IdeaPluginDescriptor, isUpdate: Boolean) {
            if (pluginDescriptor.pluginId.idString != PLUGIN_ID) return
            // The unload closes every session tab next; they are still "open" to the restore list.
            com.clauditor.services.OpenSessionsPersistence.unloading = true
            if (isUpdate) return
            runCatching { File(PathManager.getSystemPath(), "overclauditor").deleteRecursively() }
            com.clauditor.editor.releaseDoubleClick()
            sweepStaleTempFiles(maxAgeMs = 0, includeShared = true)
        }
    }
}
