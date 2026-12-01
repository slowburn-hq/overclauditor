package com.clauditor.toolwindow

import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.Test

class MessageFilterTest {
    @Test
    fun taggedMessagesAreHarnessRecords() {
        assertTrue(MessageHistoryPanel.isTagged("<task-notification>done</task-notification>"))
        assertTrue(MessageHistoryPanel.isTagged("  \n<command-name>/merge</command-name>"))
        assertFalse(MessageHistoryPanel.isTagged("fix the <div> layout"))
        assertFalse(MessageHistoryPanel.isTagged("merge it"))
    }

    private fun mine(json: String) = MessageHistoryPanel.parseUserRecord(json)!!.mine

    @Test
    fun onlyTypedMessagesAreMine() {
        val msg = """"message":{"role":"user","content":"TEXT"}"""
        assertTrue(mine("""{"type":"user","origin":{"kind":"human"},${msg.replace("TEXT", "fix it")}}"""))
        assertTrue(mine("""{"type":"user","origin":{"kind":"human"},${msg.replace("TEXT", "<b> bold")}}"""))
        assertFalse(mine("""{"type":"user","origin":{"kind":"plugin","name":"bench-inbox"},${msg.replace("TEXT", "Bench feedback")}}"""))
        assertFalse(mine("""{"type":"user","origin":{"kind":"peer","name":"sky"},${msg.replace("TEXT", "FYI")}}"""))
        assertFalse(mine("""{"type":"user","origin":{"kind":"task-notification"},${msg.replace("TEXT", "done")}}"""))
        assertFalse(mine("""{"type":"user","isMeta":true,${msg.replace("TEXT", "Base directory for this skill")}}"""))
        assertFalse(mine("""{"type":"user",${msg.replace("TEXT", "[Request interrupted by user]")}}"""))
        assertFalse(mine("""{"type":"user",${msg.replace("TEXT", "<command-name>/login</command-name>")}}"""))
        // A CLI too old to write an origin: plain text counts as typed.
        assertTrue(mine("""{"type":"user",${msg.replace("TEXT", "merge it")}}"""))
    }
}
