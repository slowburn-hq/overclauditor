package com.clauditor.toolwindow

import com.google.gson.JsonElement
import com.google.gson.JsonObject

/**
 * One question and Claude's answer. [reply] is the first thing Claude wrote after a question
 * asked mid-turn (its quick answer before carrying on); [final] is the turn's closing reply.
 */
data class QaPair(val question: String, val bench: Boolean = false) {
    var reply: String? = null
    var final: String = ""
    /** Shown under the question: the quick reply (when the final one does not repeat it), then the final one. */
    val answer: String
        get() = listOfNotNull(reply?.takeIf { it.isNotBlank() && !final.contains(it) }, final.ifBlank { null })
            .joinToString("\n\n")
}

/**
 * Pairs each question with its answer, from transcript records fed in order. Reads only what
 * is already on disk: no model call, so the Q&A view costs no tokens.
 *
 * Questions come four ways (checked against real transcripts, 2026-12-01):
 *  - typed while Claude is idle: a `user` record, origin `human`;
 *  - typed while Claude is busy: an `attachment` of type `queued_command`, origin `human`;
 *  - bench Submit while idle: a `user` record, origin `plugin` / `bench-inbox`;
 *  - bench Submit while busy: an `attachment` of type `hook_additional_context`.
 *
 * Every question asked during one turn shares that turn's final reply (the assistant text after
 * its LAST tool call, not the narration between tool calls). A question asked mid-turn also
 * keeps the first text Claude wrote after it. Another session's message ends the turn's
 * questions; a background task finishing does not (Claude often answers after it).
 * Not thread-safe; the panel holds its own lock.
 */
class QaCollector(private val keep: Int = 200) {
    val pairs = ArrayList<QaPair>()
    /** Questions the running turn answers. */
    private val open = ArrayList<QaPair>()
    /** Mid-turn questions still waiting for their first reply text. */
    private val awaiting = ArrayList<QaPair>()
    private val parts = ArrayList<String>()

    fun clear() {
        pairs.clear(); open.clear(); awaiting.clear(); parts.clear()
    }

    /** Feed one transcript record; true when [pairs] changed. */
    fun accept(obj: JsonObject): Boolean = when (str(obj.get("type"))) {
        "user" -> acceptUser(obj)
        "attachment" -> acceptAttachment(obj.getAsJsonObject("attachment"))
        "assistant" -> acceptAssistant(obj)
        else -> false
    }

    private fun acceptUser(obj: JsonObject): Boolean {
        // Tool results carry no text block: they belong to the running turn.
        val text = MessageHistoryPanel.extractText(obj) ?: return false
        val origin = obj.getAsJsonObject("origin")
        if (str(origin?.get("kind")) == "plugin" && str(origin?.get("name")) == "bench-inbox") {
            return startTurn(QaPair(benchQuestion(text), bench = true))
        }
        if (MessageHistoryPanel.isMine(obj, text)) return startTurn(QaPair(questionText(text)))
        if (str(origin?.get("kind")) == "peer") { open.clear(); awaiting.clear() }
        return false
    }

    private fun acceptAttachment(a: JsonObject?): Boolean {
        a ?: return false
        return when (str(a.get("type"))) {
            "queued_command" -> {
                if (str(a.getAsJsonObject("origin")?.get("kind")) != "human") return false
                val text = promptText(a.get("prompt"))?.takeIf { it.isNotBlank() } ?: return false
                midTurn(QaPair(questionText(text)))
            }
            "hook_additional_context" -> {
                val text = a.get("content")?.takeIf { it.isJsonArray }?.asJsonArray
                    ?.mapNotNull { str(it) }?.firstOrNull { it.contains(BENCH_MARK) } ?: return false
                midTurn(QaPair(benchQuestion(text), bench = true))
            }
            else -> false
        }
    }

    private fun startTurn(q: QaPair): Boolean {
        open.clear(); awaiting.clear(); parts.clear()
        open += q
        add(q)
        return true
    }

    private fun midTurn(q: QaPair): Boolean {
        open += q
        awaiting += q
        add(q)
        return true
    }

    private fun add(q: QaPair) {
        pairs += q
        if (pairs.size > keep) pairs.removeAt(0)
    }

    private fun acceptAssistant(obj: JsonObject): Boolean {
        if (open.isEmpty()) return false
        val content = obj.getAsJsonObject("message")?.get("content")
        if (content == null || !content.isJsonArray) return false
        var changed = false
        for (b in content.asJsonArray) {
            if (!b.isJsonObject) continue
            when (str(b.asJsonObject.get("type"))) {
                "tool_use" -> parts.clear()
                "text" -> str(b.asJsonObject.get("text"))?.let { t ->
                    parts += t
                    for (q in awaiting) q.reply = t.trim()
                    if (awaiting.isNotEmpty()) changed = true
                    awaiting.clear()
                }
            }
        }
        val final = parts.joinToString("\n\n").trim()
        for (q in open) if (q.final != final) { q.final = final; changed = true }
        return changed
    }

    companion object {
        private const val BENCH_MARK = "pressed Submit on the bench"
        private val COMMAND = Regex("<command-name>(.*?)</command-name>")
        private val ARGS = Regex("<command-args>(.*?)</command-args>", RegexOption.DOT_MATCHES_ALL)
        /** A bench item's note; `[CHANGED, was note: "…"]` is the old one and is skipped. */
        private val NOTE = Regex("""(?<!was )note: "((?:[^"\\]|\\.)*)"""")
        private val BATCH = Regex("""^Batch \d+ \([^)]*\) '(.*)':""", RegexOption.MULTILINE)

        private fun str(e: JsonElement?): String? = e?.takeIf { it.isJsonPrimitive }?.asString

        /** A typed slash command reads as `/merge args`, not its tag wrapper. */
        fun questionText(text: String): String {
            val cmd = COMMAND.find(text)?.groupValues?.get(1) ?: return text.trim()
            val args = ARGS.find(text)?.groupValues?.get(1)?.trim().orEmpty()
            return if (args.isEmpty()) cmd else "$cmd $args"
        }

        /** A bench Submit reads as its notes, else the batches it ticked. */
        fun benchQuestion(text: String): String {
            val notes = NOTE.findAll(text).map { it.groupValues[1].replace("\\\"", "\"") }.toList()
            if (notes.isNotEmpty()) return notes.joinToString("\n")
            val batches = BATCH.findAll(text).map { it.groupValues[1] }.toList()
            return if (batches.isNotEmpty()) "picks: " + batches.joinToString(", ") else "picks"
        }

        /** A queued prompt is a string, or blocks when an image was pasted with it. */
        fun promptText(p: JsonElement?): String? = when {
            p == null -> null
            p.isJsonPrimitive -> p.asString
            p.isJsonArray -> p.asJsonArray.firstOrNull { it.isJsonObject && str(it.asJsonObject.get("type")) == "text" }
                ?.asJsonObject?.get("text")?.let { str(it) }
            else -> null
        }
    }
}
