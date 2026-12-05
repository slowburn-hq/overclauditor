package com.clauditor.toolwindow

import com.google.gson.Gson
import com.google.gson.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals

/** Record shapes are copied from real transcripts (2026-12-01). */
class QaCollectorTest {
    private val gson = Gson()
    private fun obj(json: String) = gson.fromJson(json, JsonObject::class.java)
    private fun j(s: String) = gson.toJson(s)
    private fun human(t: String) = obj("""{"type":"user","origin":{"kind":"human"},"message":{"role":"user","content":${j(t)}}}""")
    private fun peer(t: String) = obj("""{"type":"user","origin":{"kind":"peer","name":"sky"},"message":{"role":"user","content":${j(t)}}}""")
    private fun task(t: String) = obj("""{"type":"user","origin":{"kind":"task-notification"},"message":{"role":"user","content":${j(t)}}}""")
    private fun bench(t: String) = obj("""{"type":"user","origin":{"kind":"plugin","name":"bench-inbox"},"message":{"role":"user","content":${j(t)}}}""")
    private fun queued(t: String) = obj("""{"type":"attachment","attachment":{"type":"queued_command","prompt":${j(t)},"commandMode":"prompt","origin":{"kind":"human"},"humanTurn":true}}""")
    private fun queuedTask(t: String) = obj("""{"type":"attachment","attachment":{"type":"queued_command","prompt":${j(t)},"commandMode":"task-notification","origin":{"kind":"task-notification"}}}""")
    private fun benchMidTurn(t: String) = obj("""{"type":"attachment","attachment":{"type":"hook_additional_context","content":[${j(t)}],"hookName":"tool.call","hookEvent":"PostToolUse"}}""")
    private val toolResult = obj("""{"type":"user","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"x","content":"ok"}]}}""")
    private fun text(t: String) = obj("""{"type":"assistant","message":{"content":[{"type":"text","text":${j(t)}}]}}""")
    private val toolUse = obj("""{"type":"assistant","message":{"content":[{"type":"tool_use","id":"x","name":"Bash","input":{}}]}}""")

    private fun run(vararg recs: JsonObject) = QaCollector().also { c -> recs.forEach { c.accept(it) } }.pairs.map { it.question to it.answer }

    private val benchText = """The bench-inbox plugin sent a message:
Bench feedback from the user on your batches (ink-smooth-normals). A note outranks a tick; [CHANGED] items replace what you were sent before.
Batch 3636 (crew) 'Regolith ink, more lines':
- http://bench.localhost:8742/crew/3636  note: "all 3 look better, show me the briar too"  [NEW]

This is how Claude Code surfaces a prompt a plugin submits between turns."""

    @Test
    fun `answer is the text after the turn's last tool call`() {
        assertEquals(listOf("why is it slow?" to "The loop allocates.\n\nFix: reuse the buffer."),
            run(human("why is it slow?"), text("Reading the profiler."), toolUse, toolResult,
                text("The loop allocates."), text("Fix: reuse the buffer.")))
    }

    @Test
    fun `question typed while busy gets its quick reply and the turn's final one`() {
        assertEquals(listOf(
            "build the map" to "Map built.",
            "is 4 the max smoothing?" to "Yes, 4 is the max. Carrying on.\n\nMap built."),
            run(human("build the map"), text("Starting."), toolUse, toolResult,
                queued("is 4 the max smoothing?"), text("Yes, 4 is the max. Carrying on."), toolUse, toolResult,
                text("Map built.")))
    }

    @Test
    fun `a quick reply that is also the final one shows once`() {
        assertEquals(listOf("a" to "done", "b" to "done"), run(human("a"), toolUse, queued("b"), text("done")))
    }

    @Test
    fun `bench submit between turns is a question, its note is the text`() {
        assertEquals(listOf("all 3 look better, show me the briar too" to "Here are the briar shots."),
            run(bench(benchText), toolUse, text("Here are the briar shots.")))
    }

    @Test
    fun `bench submit while busy is a question, the old note is skipped`() {
        val mid = "The user pressed Submit on the bench while you were working (read it now, as a mid-turn message):\n" +
            "Batch 3659 (crew) 'Flatter paint: two ways':\n- http://bench.localhost:8742/crew/3659  note: \"show me overhead views\"  [CHANGED, was note: \"show me views\"]"
        assertEquals(listOf("make it flatter" to "Overhead views posted.", "show me overhead views" to "Overhead views posted."),
            run(human("make it flatter"), toolUse, benchMidTurn(mid), toolUse, text("Overhead views posted.")))
    }

    @Test
    fun `bench submit with ticks only names the batches`() {
        assertEquals("picks: Flatter paint", QaCollector.benchQuestion("Batch 1 (crew) 'Flatter paint':\n- http://x  [NEW]"))
    }

    @Test
    fun `a background task finishing keeps the question open, a peer message closes it`() {
        assertEquals(listOf("q1" to "answer after task", "q2" to "a2"),
            run(human("q1"), toolUse, task("<task-notification>done</task-notification>"), queuedTask("<task-notification>x</task-notification>"),
                text("answer after task"), peer("FYI"), text("reply to peer"), human("q2"), text("a2")))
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

    @Test
    fun `queued question shows in the Messages list as typed`() {
        val e = MessageHistoryPanel.parseQueuedRecord(queued("is 4 the max?"))!!
        assertEquals("is 4 the max?", e.text)
        assertEquals(true, e.mine)
        assertEquals(null, MessageHistoryPanel.parseQueuedRecord(queuedTask("<task-notification>x</task-notification>")))
    }

    @Test
    fun `a mid-turn question is linked to the later reply that shares its words`() {
        val c = QaCollector()
        listOf(human("build the map"), toolUse, queued("is there another way to do flatter paint?"), text("Carrying on."),
            toolUse, text("Map built."), human("next"), toolUse,
            text("Flatter paint, another way: quantise the shading."), human("later"),
            text("flatter paint again")).forEach { c.accept(it) }
        val q = c.pairs[1]
        assertEquals(false, q.unlinked)
        assertEquals(listOf(QaSection("matched", "Flatter paint, another way: quantise the shading."), QaSection("turn reply", "Map built.", own = false)), q.sections())
    }

    @Test
    fun `no reply sharing enough words leaves it unlinked, and it says so`() {
        val c = QaCollector()
        listOf(human("build the map"), toolUse, queued("is smoothing 4 the max amount?"), text("Carrying on."),
            toolUse, text("Map built.")).forEach { c.accept(it) }
        val q = c.pairs[1]
        assertEquals(true, q.unlinked)
        assertEquals(listOf(QaSection("no linked answer", ""), QaSection("first reply", "Carrying on."), QaSection("turn reply", "Map built.", own = false)), q.sections())
    }

    @Test
    fun `the search stops after three more turns`() {
        val c = QaCollector()
        c.accept(human("go")); c.accept(toolUse); c.accept(queued("flatter paint options?"))
        repeat(4) { c.accept(human("t$it")); c.accept(text("ok")) }
        c.accept(text("flatter paint options: two"))
        assertEquals(true, c.pairs[1].unlinked)
    }

    @Test
    fun `keywords drop stop words, short words and plural s`() {
        assertEquals(setOf("smoothing", "max", "amount", "crease"), QaCollector.keywords("is that the max amount of smoothing? creases"))
    }

    @Test
    fun `filter matches the whole phrase, any case, across a line break`() {
        val p = QaPhrase.regex("  Max  AMOUNT ")!!
        assertEquals(listOf(8..17, 27..36), QaPhrase.ranges(p, "is that max amount, or the max\namount?"))
        assertEquals(emptyList<IntRange>(), QaPhrase.ranges(p, "amount max, max of the amount"))
        assertEquals(null, QaPhrase.regex("   "))
        assertEquals(listOf(0..3), QaPhrase.ranges(QaPhrase.regex("a.b?")!!, "a.b? axb"))
    }

    @Test
    fun `filter highlights every match, unicode and punctuation literal`() {
        val p = QaPhrase.regex("Café — Ok")!!
        assertEquals(listOf(0..8, 10..19), QaPhrase.ranges(p, "café — ok café\t—  OK"))
        assertEquals(listOf(0..8), QaPhrase.ranges(p, "CAFÉ — OK"))
        assertEquals(listOf(3..5), QaPhrase.ranges(QaPhrase.regex("(x)")!!, "xx (x) x"))
        assertEquals(listOf(0..2), QaPhrase.ranges(QaPhrase.regex("a\\b")!!, "a\\b ab"))
    }

    @Test
    fun `filter searches each question with its own answer only`() {
        val c = QaCollector()
        listOf(human("Build the map"), text("Starting."), toolUse, queued("is the paint flatter now with quantise shading?"),
            text("Flatter paint, another way: quantise the shading."), toolUse, toolResult,
            text("Map built and the shoreline glows.")).forEach { c.accept(it) }
        val (start, mid) = c.pairs
        assertEquals(false, mid.unlinked)
        val shore = QaPhrase.regex("shoreline glows")
        // The turn's final reply answers the question that started the turn...
        assertEquals(listOf(QaSection(null, "Map built and the shoreline glows.")), QaPhrase.shown(shore, start.question, start.sections()))
        // ...not the mid-turn one it is drawn under as "turn reply".
        assertEquals(null, QaPhrase.shown(shore, mid.question, mid.sections()))
        // Its own matched reply still finds it, and the shared reply is left out while filtering.
        assertEquals(listOf(QaSection("matched", "Flatter paint, another way: quantise the shading.")),
            QaPhrase.shown(QaPhrase.regex("ANOTHER way"), mid.question, mid.sections()))
        assertEquals(null, QaPhrase.shown(QaPhrase.regex("another way"), start.question, start.sections()))
        // The question's own text matches too; no filter draws every section.
        assertEquals(1, QaPhrase.shown(QaPhrase.regex("paint FLATTER"), mid.question, mid.sections())!!.size)
        assertEquals(mid.sections(), QaPhrase.shown(null, mid.question, mid.sections()))
        // A phrase split across the question and its answer is not one match.
        assertEquals(null, QaPhrase.shown(QaPhrase.regex("map starting"), start.question, start.sections()))
    }
}
