package ai.shosta.app.voice

/**
 * Converts assistant markdown into something worth sending to a speech
 * engine: strips code/links/markup, collapses whitespace and bounds the
 * length so an "read aloud" tap can never launch a 10-minute monologue.
 * Pure Kotlin - unit-tested.
 */
object VoiceText {

    private val FENCED_CODE = Regex("```[\\s\\S]*?```")
    private val INLINE_CODE = Regex("`([^`]*)`")
    private val IMAGE = Regex("!\\[([^]]*)]\\([^)]*\\)")
    private val LINK = Regex("\\[([^]]*)]\\([^)]*\\)")
    private val BARE_URL = Regex("https?://\\S+")
    private val HEADING = Regex("(?m)^#{1,6}\\s*")
    private val LIST_BULLET = Regex("(?m)^\\s*([-*+]|\\d+\\.)\\s+")
    private val HTML_TAG = Regex("<[^>]+>")
    private val MARKUP_PUNCT = Regex("[*_~#>|]")
    private val WHITESPACE = Regex("\\s+")
    private const val DORI = '।' // Bengali sentence terminator

    fun speakable(raw: String, maxChars: Int = 600): String {
        if (raw.isBlank()) return ""
        var s = raw
        s = s.replace(FENCED_CODE, " Code omitted. ")
        s = s.replace(INLINE_CODE, "$1")
        s = s.replace(IMAGE, "$1")
        s = s.replace(LINK, "$1")
        s = s.replace(BARE_URL, "")
        s = s.replace(HEADING, "")
        s = s.replace(LIST_BULLET, "")
        s = s.replace(HTML_TAG, "")
        s = s.replace(MARKUP_PUNCT, "")
        s = s.replace(WHITESPACE, " ").trim()
        if (s.length <= maxChars) return s

        val cut = s.substring(0, maxChars)
        val stops = charArrayOf(DORI, '.', '!', '?', ';', ':')
        val lastStop = cut.lastIndexOfAny(stops)
        val end = if (lastStop >= maxChars / 2) lastStop + 1 else maxChars
        return cut.substring(0, end).trim()
    }
}
