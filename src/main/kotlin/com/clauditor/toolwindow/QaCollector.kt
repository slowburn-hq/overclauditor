package com.clauditor.toolwindow

import com.google.gson.JsonObject

/** One question the user typed and Claude's final reply to it (empty while the turn runs). */
data class QaPair(val question: String, var answer: String = "")

/**
 * Pairs each typed question with its answer, from transcript records fed in order. Reads only
 * what is already on disk: no model call, so the Q&A view costs no tokens.
 *
 * The answer is the assistant text after the turn's LAST tool call: the reply, not the
 * "reading X now" narration between tool calls. A message the user did not type (the bench,
 * a peer session, a task notification) closes the pair, so its reply is not filed under the
 * question. Not thread-safe; the panel holds its own lock.
 */
class QaCollector(private val keep: Int = 200) {
    val pairs = ArrayList<QaPair>()
    private var open: QaPair? = null
    private val parts = ArrayList<String>()

    fun clear() {
        pairs.clear(); open = null; parts.clear()
    }

    /** Feed one transcript record; true when [pairs] changed. */
    fun accept(obj: JsonObject): Boolean = when (obj.get("type")?.takeIf { it.isJsonPrimitive }?.asString) {
        "user" -> acceptUser(obj)
        "assistant" -> acceptAssistant(obj)
        else -> false
    }

    private fun acceptUser(obj: JsonObject): Boolean {
        // Tool results carry no text block: they belong to the running turn.
        val text = MessageHistoryPanel.extractText(obj) ?: return false
        if (MessageHistoryPanel.isMine(obj, text)) {
            val q = QaPair(questionText(text))
            open = q
            parts.clear()
            pairs += q
            if (pairs.size > keep) pairs.removeAt(0)
            return true
        }
        val kind = obj.getAsJsonObject("origin")?.get("kind")?.asString
        if (kind != null && kind != "human" && kind != "auto-continuation") open = null
        return false
    }

    private fun acceptAssistant(obj: JsonObject): Boolean {
        val q = open ?: return false
        val content = obj.getAsJsonObject("message")?.get("content")
        if (content == null || !content.isJsonArray) return false
        for (b in content.asJsonArray) {
            if (!b.isJsonObject) continue
            when (b.asJsonObject.get("type")?.asString) {
                "tool_use" -> parts.clear()
                "text" -> b.asJsonObject.get("text")?.asString?.let { parts += it }
            }
        }
        val answer = parts.joinToString("\n\n").trim()
        if (answer == q.answer) return false
        q.answer = answer
        return true
    }

    companion object {
        private val COMMAND = Regex("<command-name>(.*?)</command-name>")
        private val ARGS = Regex("<command-args>(.*?)</command-args>", RegexOption.DOT_MATCHES_ALL)

        /** A typed slash command reads as `/merge args`, not its tag wrapper. */
        fun questionText(text: String): String {
            val cmd = COMMAND.find(text)?.groupValues?.get(1) ?: return text.trim()
            val args = ARGS.find(text)?.groupValues?.get(1)?.trim().orEmpty()
            return if (args.isEmpty()) cmd else "$cmd $args"
        }
    }
}
