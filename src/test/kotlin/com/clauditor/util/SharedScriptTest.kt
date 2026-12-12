package com.clauditor.util

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The hook scripts a running session's settings name must outlive the plugin instance that wrote them. */
class SharedScriptTest {
    private val dir = Files.createTempDirectory("shared")

    @Test
    fun `one fixed path, rewritten only when the text changes`() {
        val a = OcPaths.sharedScript(OcPaths.NOTIFY_SCRIPT, "#!/bin/bash\nexit 0\n", dir)
        assertEquals(dir.resolve("clauditor-notify.sh"), a)
        assertTrue(Files.isExecutable(a))
        val stamp = Files.getLastModifiedTime(a)
        Thread.sleep(20)
        // a second plugin instance (another project, or after an update) gets the same file, untouched
        assertEquals(a, OcPaths.sharedScript(OcPaths.NOTIFY_SCRIPT, "#!/bin/bash\nexit 0\n", dir))
        assertEquals(stamp, Files.getLastModifiedTime(a))
        // a new build's text replaces it in place: old sessions call the same path
        OcPaths.sharedScript(OcPaths.NOTIFY_SCRIPT, "#!/bin/bash\necho v2 >/dev/null\nexit 0\n", dir)
        assertEquals("#!/bin/bash\necho v2 >/dev/null\nexit 0\n", Files.readString(a))
        assertTrue(Files.isExecutable(a))
        assertEquals(listOf("clauditor-notify.sh"), dir.toFile().list()!!.toList(), "no temp file left")
    }

    @Test
    fun `the daily sweep keeps the shared scripts, uninstall removes them`() {
        val notify = OcPaths.sharedScript(OcPaths.NOTIFY_SCRIPT, "x", dir).toFile()
        val status = OcPaths.sharedScript(OcPaths.STATUSLINE_SCRIPT, "y", dir).toFile()
        val settings = dir.resolve("clauditor-settings-1.json").toFile().apply { writeText("{}") }
        val old = System.currentTimeMillis() - 48L * 3600 * 1000
        listOf(notify, status, settings).forEach { it.setLastModified(old) }

        OcPaths.sweepStaleTempFiles(dir = dir.toFile())
        assertTrue(notify.exists())
        assertTrue(status.exists())
        assertFalse(settings.exists())

        OcPaths.sweepStaleTempFiles(maxAgeMs = 0, includeShared = true, dir = dir.toFile())
        assertFalse(notify.exists())
        assertFalse(status.exists())
    }

    @Test
    fun `by default the scripts live outside the OS temp folder, which macOS purges`() {
        val p = OcPaths.sharedScript("clauditor-test-default.sh", "#!/bin/bash\nexit 0\n")
        try {
            assertTrue(Files.isExecutable(p))
            assertFalse(p.startsWith(java.nio.file.Path.of(System.getProperty("java.io.tmpdir")).toRealPath()))
            assertFalse(p.startsWith(java.nio.file.Path.of(System.getProperty("java.io.tmpdir"))))
        } finally { Files.deleteIfExists(p) }
    }
}
