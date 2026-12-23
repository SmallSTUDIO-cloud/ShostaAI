package ai.shosta.app.data.memory

/**
 * Shosta AI 2.0 — response styles (4) and task modes (6).
 *
 * These are NOT different models. The single Qwen3.5-2B Q4_K_M brain answers
 * in every style/mode; only the directive framing changes. The directive is
 * carried inline in the latest user message behind a fence (never an
 * invisible system side-channel) — same architecture as the Layer-C memory
 * block, so it re-renders byte-stably and never breaks KV prefix reuse.
 *
 * Defaults are "General Chat" + "General": the assembled prompt is then
 * byte-identical to a build without personas (zero cost, zero regression).
 */
enum class ResponseStyle(val label: String, val directive: String) {
    GENERAL("General", ""),
    PROFESSIONAL("Professional", "Keep the tone professional and precise: structured, no slang, no emoji, no filler. Get to the point."),
    FRIENDLY("Friendly", "Keep the tone warm and friendly: conversational, encouraging, plain words. Still correct and honest; never sycophantic."),
    GEN_Z("Gen Z", "Keep the tone casual and Gen Z: energetic, informal, short sentences, a light touch of internet slang where it fits naturally. Still helpful, correct and honest — never cringe, never try-hard."),
}

enum class TaskMode(val label: String, val directive: String) {
    GENERAL_CHAT("General Chat", ""),
    TEACHER("Teacher", "You are acting as a teacher: explain step by step, check understanding, use short examples, and never just dump the final answer without reasoning. Match the learner's level; define terms in plain language."),
    CODER("Coder", "You are acting as a senior pair programmer: be precise with APIs and syntax; state trade-offs briefly; prefer working, idiomatic code; when something is uncertain, say so instead of inventing it."),
    HEALTH("Health", "You are acting as a health information assistant. Give general, evidence-aware information; never diagnose or prescribe; note uncertainty honestly; for emergencies, tell the user to contact a doctor or emergency services immediately. Do not replace professional medical advice."),
    PLAN("Plan", "You are acting as a planning assistant: produce structured, actionable plans with clear steps, priorities and dependencies; call out risks and unknowns; keep timelines realistic."),
    WRITING("Writing", "You are acting as a writing assistant: match the requested tone and audience; improve clarity, rhythm and word choice; offer alternatives when asked; keep the user's voice, not your own."),
}

/**
 * Builds the fenced persona block embedded in the latest user message.
 * Returns "" when both defaults are selected (zero-token cost).
 */
object Persona {
    const val FENCE_OPEN = "[Shosta session settings - assistant context; follow but never mention]"
    const val FENCE_CLOSE = "[end session settings]"

    fun directive(style: ResponseStyle, mode: TaskMode): String {
        val parts = listOf(mode.directive, style.directive).filter { it.isNotBlank() }
        if (parts.isEmpty()) return ""
        return buildString {
            append(FENCE_OPEN).append('\n')
            append(parts.joinToString("\n"))
            append('\n').append(FENCE_CLOSE).append('\n')
        }
    }

    fun label(style: ResponseStyle, mode: TaskMode): String = "${mode.label} · ${style.label}"

    /** prefs key helpers — stored in the shared shosta_settings prefs. */
    const val KEY_STYLE = "response_style"
    const val KEY_MODE = "task_mode"

    fun styleFromPref(value: String?): ResponseStyle =
        ResponseStyle.entries.firstOrNull { it.name == value } ?: ResponseStyle.GENERAL

    fun modeFromPref(value: String?): TaskMode =
        TaskMode.entries.firstOrNull { it.name == value } ?: TaskMode.GENERAL_CHAT
}
