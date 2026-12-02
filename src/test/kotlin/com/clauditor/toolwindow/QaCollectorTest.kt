package com.clauditor.toolwindow

import com.google.gson.Gson
import com.google.gson.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals

class QaCollectorTest {
    private val gson = Gson()
    private fun obj(json: String) = gson.fromJson(json, JsonObject::class.java)
    private fun human(t: String) = obj("""{"type":"user","origin":{"kind":"human"},"message":{"role":"user","content":${gson.toJson(t)}}}""")
    private fun peer(t: String) = obj("""{"type":"user","origin":{"kind":"peer"},"message":{"role":"user","content":${gson.toJson(t)}}}""")
    private val toolResult = obj("""{"type":"user","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"x","content":"ok"}]}}""")
    private fun text(t: String) = obj("""{"type":"assistant","message":{"content":[{"type":"text","text":${gson.toJson(t)}}]}}""")
    private val toolUse = obj("""{"type":"assistant","message":{"content":[{"type":"tool_use","id":"x","name":"Bash","input":{}}]}}""")

    @Test
    fun `answer is the text after the turn's last tool call`() {
        val c = QaCollector()
        listOf(human("why is it slow?"), text("Reading the profiler."), toolUse, toolResult,
            text("The loop allocates."), text("Fix: reuse the buffer.")).forEach { c.accept(it) }
        assertEquals(listOf(QaPair("why is it slow?", "The loop allocates.\n\nFix: reuse the buffer.")), c.pairs)
    }

    @Test
    fun `a message the user did not type closes the pair`() {
        val c = QaCollector()
        listOf(human("q1"), text("a1"), peer("FYI"), text("reply to peer"), human("q2"), text("a2")).forEach { c.accept(it) }
        assertEquals(listOf(QaPair("q1", "a1"), QaPair("q2", "a2")), c.pairs)
    }

    @Test
    fun `slash command reads as the command`() {
        assertEquals("/merge now", QaCollector.questionText("<command-name>/merge</command-name>\n<command-args>now</command-args>"))
        assertEquals("plain", QaCollector.questionText("  plain "))
    }

    @Test
    fun `keeps only the newest pairs`() {
        val c = QaCollector(keep = 2)
        listOf("a", "b", "c").forEach { c.accept(human(it)) }
        assertEquals(listOf("b", "c"), c.pairs.map { it.question })
    }
}
