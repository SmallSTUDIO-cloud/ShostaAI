package ai.shosta.app.data.memory

/**
 * Deterministic, zero-dependency intent classification for the chat path.
 *
 * Purpose (directive, natural assistant behavior): ordinary conversation
 * ("hello", "thanks", "how are you") must NEVER be treated as the start of a
 * "project task". The working-memory layer only becomes relevant when the
 * user is actually asking for work; this classifier is the gate.
 *
 * Rules (pure functions, unit-tested):
 *  - Long messages (>= [LONG_TASK_CHARS] chars) are overwhelmingly task
 *    requests; classify as task.
 *  - Messages containing an explicit task/imperative verb, or a
 *    collaboration opener ("help me", "can you", "i need", ...), are tasks.
 *  - Everything else is casual chat. The default is CASUAL: refusing to
 *    misfile a chat message costs nothing; misfiling a greeting as a task
 *    poisons the persistent working memory for the whole session.
 */
object TaskIntent {

    internal const val LONG_TASK_CHARS = 160

    private val TASK_VERB = Regex(
        """\b(write|create|fix|build|implement|debug|refactor|generate|convert|extract|summari[sz]e|analy[sz]e|translate|transcribe|plan|design|optimi[sz]e|explain|compare|review|test|deploy|configure|install|set\s?up|scaffold|add|remove|update|delete|document|finish|complete|continue|resume|patch|compile|port|migrate|benchmark|profile|integrate|validate|verify|draw|render|compute|calculate|sort|filter|parse|format|clean\s?up)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val REQUEST_OPENER = Regex(
        """(?i)^\s*(hi[, ]+)?(help\s+me|can|could|would)\s+(you|u)\b|^\s*i\s+(need|want|would\s+like)\b|^\s*please\b|^\s*(let's|lets)\b""",
    )

    /** True when [text] looks like a request for work rather than chit-chat. */
    fun looksLikeTask(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        if (t.length >= LONG_TASK_CHARS) return true
        if (TASK_VERB.containsMatchIn(t)) return true
        if (REQUEST_OPENER.containsMatchIn(t)) return true
        return false
    }
}
