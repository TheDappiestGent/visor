package com.macedonga.visor.connection

/**
 * Reactions as the phone's texts hold them: a message of its own that quotes the one it is about. An iPhone writes
 * "Liked “…”"; Google Messages marks its own with invisible spaces around the emoji and the quote, which it reads back.
 */
internal object Reactions {
    /** [quoted] is the text reacted to, or empty for "an image" and the like. */
    class Parsed(val emoji: String, val quoted: String, val removed: Boolean)

    /** One text of a chat: [actor] tells who wrote it, [media] whether it has a photo or video. */
    class Row(val text: String, val date: Long, val actor: String, val media: Boolean)

    /** [on]: for a row's index, each actor's emoji. [folded]: the rows that were only reactions. [lost]: reactions to a text not among the rows. */
    class Folded(val on: Map<Int, Map<String, String>>, val folded: Set<Int>, val lost: Int)

    fun parse(text: String): Parsed? {
        GOOGLE.matchEntire(text)?.let { m ->
            val removed = m.groupValues[1] == GONE
            return Parsed(m.groupValues[2], m.groupValues[3], removed)
        }
        val t = text.filterNot { it in INVISIBLE }.trim()
        for ((words, emoji) in TAPBACKS) {
            val about = t.removePrefix("$words ").takeIf { it != t } ?: continue
            return target(about)?.let { Parsed(emoji, it, false) }
        }
        for ((words, emoji) in REMOVED) {
            val about = t.removePrefix("Removed $words from ").takeIf { it != t } ?: continue
            return target(about)?.let { Parsed(emoji, it, true) }
        }
        val m = ANY.matchEntire(t) ?: return null
        val emoji = m.groupValues[2]
        if (!isEmoji(emoji)) return null
        return target(m.groupValues[4])?.let { Parsed(emoji, it, m.groupValues[1] == "Removed " || m.groupValues[3] != "to") }
    }

    fun isEmoji(text: String): Boolean =
        text.length in 1..MAX_EMOJI && text.none { it.isLetter() || it.isWhitespace() } && text.any { it.code >= 0x80 }

    /** What a reaction names: the quoted text, empty for a photo or video, or null when it is neither. */
    private fun target(about: String): String? =
        QUOTED.matchEntire(about)?.let { it.groupValues[1] } ?: "".takeIf { about.lowercase() in MEDIA }

    /** Puts the reactions among [rows] (any order) on the messages they are about. A person has one reaction to a message, the last. */
    fun fold(rows: List<Row>): Folded {
        val parsed = rows.map { parse(it.text) }
        val on = HashMap<Int, LinkedHashMap<String, String>>()
        val folded = HashSet<Int>()
        var lost = 0
        for (i in rows.indices.sortedBy { rows[it].date }) {
            val reaction = parsed[i] ?: continue
            val about = rows.indices
                .filter { parsed[it] == null && rows[it].date <= rows[i].date + LATE_MS && isAbout(reaction, rows[it]) }
                .maxByOrNull { rows[it].date }
            if (about == null) {
                lost++
                continue
            }
            folded += i
            val given = on.getOrPut(about) { LinkedHashMap() }
            if (!reaction.removed) given[rows[i].actor] = reaction.emoji
            else if (given[rows[i].actor] == reaction.emoji) given.remove(rows[i].actor)
        }
        return Folded(on, folded, lost)
    }

    private fun isAbout(reaction: Parsed, row: Row): Boolean {
        if (reaction.quoted.isEmpty()) return row.media
        val quoted = plain(reaction.quoted)
        val text = plain(row.text)
        if (quoted == text) return true
        // A long text is quoted by its beginning.
        val start = quoted.removeSuffix("…").removeSuffix("...").trimEnd()
        return start.length < quoted.length && start.isNotEmpty() && text.startsWith(start)
    }

    /** Without what the two copies of a text differ by: curly quotes, runs of spaces, invisible characters. */
    private fun plain(text: String): String = text.filterNot { it in INVISIBLE }
        .replace('“', '"').replace('”', '"').replace('’', '\'').replace('‘', '\'').replace(SPACES, " ").trim()

    /** A reaction to [text] as Google Messages writes one in a text, for its other end to show as a reaction. */
    fun write(emoji: String, text: String, removed: Boolean): String {
        val quoted = if (text.length > MAX_QUOTE) text.take(MAX_QUOTE).trimEnd().let { if (it.last().isHighSurrogate()) it.dropLast(1) else it } + "…" else text
        return if (removed) "$HAIR$GONE$emoji$GONE removed from “$HAIR$quoted$HAIR”$HAIR" else "$HAIR$GIVEN$emoji$GIVEN to “$HAIR$quoted$HAIR”$HAIR"
    }

    /** The form of a text without what it says, for the event log: letters as x, digits as 0. */
    fun shape(text: String): String = text.take(MAX_SHAPE).map { c ->
        when {
            c.isLetter() -> "x"
            c.isDigit() -> "0"
            c in INVISIBLE || c.category == CharCategory.SPACE_SEPARATOR && c != ' ' -> "<%04x>".format(c.code)
            c == '\n' -> " "
            else -> c.toString()
        }
    }.joinToString("").replace(Regex("x{2,}"), "x+")

    /** Whether a text that [parse] does not read could still be a reaction: an emoji and a quote. */
    fun resembles(text: String): Boolean =
        text.any { it.isSurrogate() || it in '\u2600'..'\u27bf' || it == '\u203c' } && text.any { it in "“”\"«»„" } || GIVEN in text || GONE in text

    private const val HAIR = "\u200a"
    private const val GIVEN = "\u200b"
    private const val GONE = "\u200c"
    private const val INVISIBLE = "\u200a\u200b\u200c\u200e\u200f\u2060\ufeff"
    private const val LATE_MS = 60_000L
    private const val MAX_EMOJI = 24
    private const val MAX_QUOTE = 100
    private const val MAX_SHAPE = 60
    private val SPACES = Regex("\\s+")

    // A hair space, words, the emoji between two marks, words, then the quoted text between hair spaces.
    private val GOOGLE = Regex("(?s)$HAIR[^$HAIR$GIVEN$GONE]*([$GIVEN$GONE])([^$GIVEN$GONE]+)\\1[^$HAIR$GIVEN$GONE]*$HAIR(.*?)$HAIR[^$HAIR]*$HAIR?")
    private val QUOTED = Regex("(?s)[“\"](.+)[”\"]")
    private val ANY = Regex("(?s)(Reacted |Removed |)(\\S+) (to|from|removed from) (.+)")
    private val TAPBACKS = listOf("Loved" to "❤️", "Liked" to "👍", "Disliked" to "👎", "Laughed at" to "😂", "Emphasized" to "‼️", "Emphasised" to "‼️", "Questioned" to "❓")
    private val REMOVED = listOf("a heart" to "❤️", "a like" to "👍", "a dislike" to "👎", "a laugh" to "😂", "an exclamation" to "‼️", "a question mark" to "❓")
    private val MEDIA = setOf("an image", "a photo", "a picture", "a movie", "a video", "an attachment", "a gif")
}
