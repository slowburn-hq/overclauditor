package com.clauditor.toolwindow

import com.google.gson.JsonElement
import com.google.gson.JsonObject

/** One labelled part of an answer as the panel draws it; a null [label] is the plain answer.
 *  [own] is false for a mid-turn question's "turn reply": that answers the question that
 *  started the turn, so the filter box does not count it as this question's answer. */
data class QaSection(val label: String?, val text: String, val own: Boolean = true)

/**
 * One question and Claude's answer. A question that starts a turn is answered by the turn's
 * [final] reply. One asked mid-turn (typed while busy, or a bench Submit while busy) is not
 * reliably answered by either the [reply] Claude wrote right after it or the turn's [final]
 * one, so [matched] is the reply that shares the most words with it, if any does.
 */
data class QaPair(val question: String, val bench: Boolean = false, val midTurn: Boolean = false) {
    var reply: String? = null
    var final: String = ""
    var matched: String? = null
    internal var matchScore = 0.0
    /** Turns still searched for [matched]: this one and [QaCollector.MATCH_TURNS] after it. */
    internal var turnsLeft = QaCollector.MATCH_TURNS
    internal val words: Set<String> = QaCollector.keywords(question)

    /** What the panel shows under the question, in order. */
    fun sections(): List<QaSection> {
        if (!midTurn) return if (final.isBlank()) emptyList() else listOf(QaSection(null, final))
        val out = ArrayList<QaSection>()
        val m = matched
        if (m != null) {
            out += QaSection("matched", m)
            if (final.isNotBlank() && !final.contains(m)) out += QaSection("turn reply", final, own = false)
        } else {
            out += QaSection("no linked answer", "")
            val r = reply?.takeIf { it.isNotBlank() && !final.contains(it) }
            if (r != null) out += QaSection("first reply", r)
            if (final.isNotBlank()) out += QaSection("turn reply", final, own = false)
        }
        return out
    }

    /** A mid-turn question nothing could be linked to. */
    val unlinked: Boolean get() = midTurn && matched == null

    /** Every section's text in one string. */
    val answer: String get() = sections().joinToString("\n\n") { it.text }.trim()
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
 *
 * A mid-turn question is often answered later, or between tool calls, so it is linked by
 * words: every assistant text from when it was asked through [MATCH_TURNS] more turns is
 * scored by the share of the question's distinctive words it contains, and the best one past
 * [MATCH_MIN] wins. Questions too short to match (`do 1 and 2`) stay unlinked and say so.
 * Not thread-safe; the panel holds its own lock.
 */
class QaCollector(private val keep: Int = 200) {
    val pairs = ArrayList<QaPair>()
    /** Questions the running turn answers. */
    private val open = ArrayList<QaPair>()
    /** Mid-turn questions still waiting for their first reply text. */
    private val awaiting = ArrayList<QaPair>()
    /** Mid-turn questions still looking for a [QaPair.matched] reply. */
    private val seeking = ArrayList<QaPair>()
    private val parts = ArrayList<String>()

    fun clear() {
        pairs.clear(); open.clear(); awaiting.clear(); seeking.clear(); parts.clear()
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
                midTurn(QaPair(questionText(text), midTurn = true))
            }
            "hook_additional_context" -> {
                val text = a.get("content")?.takeIf { it.isJsonArray }?.asJsonArray
                    ?.mapNotNull { str(it) }?.firstOrNull { it.contains(BENCH_MARK) } ?: return false
                midTurn(QaPair(benchQuestion(text), bench = true, midTurn = true))
            }
            else -> false
        }
    }

    private fun startTurn(q: QaPair): Boolean {
        open.clear(); awaiting.clear(); parts.clear()
        seeking.removeAll { --it.turnsLeft < 0 }
        open += q
        add(q)
        return true
    }

    private fun midTurn(q: QaPair): Boolean {
        open += q
        awaiting += q
        if (q.words.size >= MATCH_WORDS) seeking += q
        add(q)
        return true
    }

    private fun add(q: QaPair) {
        pairs += q
        if (pairs.size > keep) pairs.removeAt(0)
    }

    private fun acceptAssistant(obj: JsonObject): Boolean {
        if (open.isEmpty() && seeking.isEmpty()) return false
        val content = obj.getAsJsonObject("message")?.get("content")
        if (content == null || !content.isJsonArray) return false
        var changed = false
        for (b in content.asJsonArray) {
            if (!b.isJsonObject) continue
            when (str(b.asJsonObject.get("type"))) {
                "tool_use" -> parts.clear()
                "text" -> str(b.asJsonObject.get("text"))?.let { t ->
                    parts += t
                    if (match(t)) changed = true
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

    /** Score [text] against every question still seeking; true when one took it. */
    private fun match(text: String): Boolean {
        if (seeking.isEmpty()) return false
        val w = keywords(text)
        var changed = false
        for (q in seeking) {
            val shared = q.words.count { it in w }
            val score = shared.toDouble() / q.words.size
            if (shared >= MATCH_WORDS && score >= MATCH_MIN && score > q.matchScore) {
                q.matchScore = score; q.matched = text.trim(); changed = true
            }
        }
        return changed
    }

    companion object {
        /** Turns after the one it was asked in that a mid-turn question's answer is looked for. */
        const val MATCH_TURNS = 3
        /** Share of the question's distinctive words a reply must hold to be its answer. */
        const val MATCH_MIN = 0.5
        /** Distinctive words a question needs to be matched at all. */
        const val MATCH_WORDS = 2
        private val WORD = Regex("[a-z0-9]+")
        private val STOP = setOf(
            "the", "and", "for", "are", "but", "not", "you", "your", "all", "any", "can", "had", "has", "have",
            "her", "his", "how", "its", "our", "out", "she", "him", "was", "were", "who", "why", "what", "when",
            "where", "which", "with", "that", "this", "these", "those", "there", "their", "them", "they", "then",
            "than", "from", "into", "onto", "about", "would", "could", "should", "will", "just", "also", "like",
            "make", "made", "more", "most", "some", "such", "only", "very", "much", "many", "each", "other",
            "does", "did", "doing", "done", "been", "being", "get", "got", "let", "lets", "use", "using", "one",
            "two", "now", "yes", "yeah", "okay", "think", "know", "want", "need", "see", "look", "looks", "show",
            "way", "thing", "things", "still", "too", "here", "over", "after", "before", "again", "same",
            "dont", "isnt", "cant", "wont", "didnt", "doesnt", "thats", "whats", "im", "ive", "ill", "ok"
        )

        /** Distinctive words: lower case, 3+ letters, no stop words, a plural's s dropped. */
        fun keywords(text: String): Set<String> =
            WORD.findAll(text.lowercase().replace("'", "")).map { it.value }
                .filter { it.length >= 3 && it !in STOP }
                .map { if (it.length > 4 && it.endsWith("s") && !it.endsWith("ss")) it.dropLast(1) else it }
                .toSet()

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

/** The Q&A filter box: the typed phrase as one unit, any case, any run of spaces or line
 *  breaks standing for one space, so a phrase wrapped in an answer still matches. */
object QaPhrase {
    fun regex(typed: String): Regex? {
        val words = typed.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return null
        return Regex(words.joinToString("\\s+") { Regex.escape(it) }, RegexOption.IGNORE_CASE)
    }

    /** The sections drawn under [question] for [phrase], or null when the question is
     *  filtered out. Only its own sections are searched and, while filtering, drawn: a
     *  reply it shares with another question is never what makes it a match. */
    fun shown(phrase: Regex?, question: String, sections: List<QaSection>): List<QaSection>? {
        if (phrase == null) return sections
        val own = sections.filter { it.own }
        return if (phrase.containsMatchIn(question) || own.any { phrase.containsMatchIn(it.text) }) own else null
    }

    /** Where [phrase] occurs in [text]. */
    fun ranges(phrase: Regex, text: String): List<IntRange> = phrase.findAll(text).map { it.range }.toList()
}
