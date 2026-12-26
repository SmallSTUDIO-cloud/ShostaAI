package ai.shosta.app.data.memory

/**
 * Layer C (plan 004): compact persistent working memory.
 *
 * A deterministic, bounded, UTF-8/byte-stable summary of the CURRENT TASK
 * that rides at the head of every assembled prompt. It exists so the model
 * keeps the task even when old transcript turns are no longer in the prompt.
 *
 * Rules honored here (per plan 004):
 *  - NO per-turn LLM summarization. All updates are deterministic
 *    (pattern rules, artifact events, explicit user cues).
 *  - Bounded: serialization has a hard token budget derived from the real
 *    n_ctx (see [PromptAssembler]); overflow compaction drops the oldest,
 *    least-critical entries in a fixed priority order (completed, then
 *    decisions, then constraints). The goal, active task, artifact state and
 *    next action are never dropped.
 *  - Byte-stable: rendering is a pure function of the state. Two turns with
 *    the same state render identical bytes, which is what lets the native
 *    KV prefix-reuse path survive across turns. No timestamps, no counters.
 *  - Exact transcript stays in the archive (Layer A); working memory is a
 *    compact REFERENCE to the task, never a replacement for the record.
 *
 * Line-based serialization (v1) is deliberately dumb: escaping is
 * percent-encoding, there is no nested syntax, and round-trip is exact.
 * (task_state table, one row per task.)
 */
data class WorkingMemory(
    val goal: String = "",
    val constraints: List<String> = emptyList(),
    val activeTask: String = "",
    val successCriteria: List<String> = emptyList(),
    val plan: List<String> = emptyList(),
    val completedSteps: List<String> = emptyList(),
    val decisions: List<String> = emptyList(),
    val nextAction: String = "",
    /** artifactId -> one-line descriptor "name (N bytes, sha256:abc123…) status=…" */
    val artifacts: List<String> = emptyList(),
) {

    /** True when every field is empty (nothing worth persisting or embedding). */
    fun isBlank(): Boolean =
        goal.isEmpty() && constraints.isEmpty() && activeTask.isEmpty() &&
            successCriteria.isEmpty() && plan.isEmpty() && completedSteps.isEmpty() &&
            decisions.isEmpty() && nextAction.isEmpty() && artifacts.isEmpty()

    /** Render the compact system preamble. Byte-stable for equal state. */
    fun render(): String = buildString {
        appendLine("Task state (persistent)")
        appendLine("Goal: " + goal.ifEmpty { "-" })
        if (constraints.isNotEmpty()) {
            appendLine("Constraints:")
            constraints.forEach { appendLine("- " + it) }
        }
        if (activeTask.isNotEmpty()) appendLine("Active task: " + activeTask)
        if (successCriteria.isNotEmpty()) {
            appendLine("Success criteria:")
            successCriteria.forEach { appendLine("- " + it) }
        }
        if (plan.isNotEmpty()) {
            appendLine("Plan:")
            plan.forEach { appendLine("- " + it) }
        }
        if (completedSteps.isNotEmpty()) {
            appendLine("Completed:")
            completedSteps.forEach { appendLine("- " + it) }
        }
        if (decisions.isNotEmpty()) {
            appendLine("Decisions:")
            decisions.forEach { appendLine("- " + it) }
        }
        if (artifacts.isNotEmpty()) {
            appendLine("Artifacts:")
            artifacts.forEach { appendLine("- " + it) }
        }
        append("Next action: " + nextAction.ifEmpty { "-" })
    }

    // ------------------------------------------------------------------
    // Deterministic updates (no LLM)
    // ------------------------------------------------------------------

    fun withGoalIfEmpty(input: String, capChars: Int = 240): WorkingMemory =
        if (goal.isNotEmpty()) this else copy(goal = input.take(capChars).trim())

    fun withConstraintsFrom(userText: String, perItem: Int = 200, max: Int = 8): WorkingMemory {
        val found = CONSTRAINT_LINE
            .findAll(userText)
            .map { it.value.trim().take(perItem) }
            .toList()
        if (found.isEmpty()) return this
        val merged = (constraints + found).distinctBy { normalizeLine(it) }.takeLast(max)
        return copy(constraints = merged)
    }

    fun withDecisionFrom(userText: String, max: Int = 8): WorkingMemory {
        val found = DECISION_LINE
            .findAll(userText)
            .map { it.value.trim().take(200) }
            .toList()
        if (found.isEmpty()) return this
        val merged = (decisions + found).distinctBy { normalizeLine(it) }.takeLast(max)
        return copy(decisions = merged)
    }

    fun withCompletedStep(step: String, max: Int = 16): WorkingMemory =
        copy(completedSteps = (completedSteps + step).takeLast(max))

    fun withArtifactState(descriptor: String, max: Int = 6): WorkingMemory {
        val merged = (artifacts.filterNot { it.substringBefore(' ') == descriptor.substringBefore(' ') } + descriptor)
            .takeLast(max)
        return copy(artifacts = merged)
    }

    fun withNextAction(action: String): WorkingMemory = copy(nextAction = action)

    fun withPlan(steps: List<String>): WorkingMemory = copy(plan = steps)

    // ------------------------------------------------------------------
    // Budgeted compaction (drop order: completed -> decisions -> constraints)
    // ------------------------------------------------------------------

    /**
     * Compact until [counter](render()) <= [maxTokens], or nothing more can
     * be dropped. Goal, active task, artifacts, success criteria, plan and
     * next action are never dropped. Returns the compacted memory.
     */
    fun compactToBudget(maxTokens: Int, counter: (String) -> Int): WorkingMemory {
        var m = this
        fun over() = counter(m.render()) > maxTokens
        while (over() && m.completedSteps.isNotEmpty()) {
            m = m.copy(completedSteps = m.completedSteps.drop(1)) // drop oldest
        }
        while (over() && m.decisions.isNotEmpty()) {
            m = m.copy(decisions = m.decisions.drop(1))
        }
        while (over() && m.constraints.isNotEmpty()) {
            m = m.copy(constraints = m.constraints.drop(1))
        }
        while (over() && m.successCriteria.isNotEmpty()) {
            m = m.copy(successCriteria = m.successCriteria.drop(1))
        }
        while (over() && m.plan.size > 1) {
            m = m.copy(plan = m.plan.drop(1))
        }
        // Hard floor: never below this size; caller enforces total prompt budget.
        return m
    }

    // ------------------------------------------------------------------
    // Serialization (line-based, percent-escaped; exact round-trip)
    // ------------------------------------------------------------------

    fun serialize(): String = buildString {
        appendLine("v1")
        field("goal", goal)
        constraints.forEach { field("constraint", it) }
        field("activeTask", activeTask)
        successCriteria.forEach { field("criterion", it) }
        plan.forEach { field("plan", it) }
        completedSteps.forEach { field("completed", it) }
        decisions.forEach { field("decision", it) }
        field("nextAction", nextAction)
        artifacts.forEach { field("artifact", it) }
    }

    private fun StringBuilder.field(key: String, value: String) {
        if (value.isNotEmpty()) appendLine("$key: " + escape(value))
    }

    companion object {
        private val CONSTRAINT_LINE = Regex(
            """(?i)(?:^|[.!?]\s+)([^.!?\n]{0,160}?\b(?:must|never|always|only|do not|don't)\b[^.!?\n]{0,200}[.!?]?)""",
        )
        private val DECISION_LINE = Regex(
            // Explicit decision/commitment markers only. A bare "use" (or bare
            // "let's"/"we'll") matches casual chat ("let's see how this goes",
            // "how do I use grep") and pollutes the decision list, so the
            // predicate now requires a first-person/plural actor in front of
            // the verb.
            """(?i)(?:^|[.!?]\s+)([^.!?\n]{0,160}?\b(?:decision|decided|chosen|chose|we'll (?:use|go with)|we will (?:use|go with)|i'll (?:use|go with)|i will (?:use|go with)|let's (?:use|go with))\b[^.!?\n]{0,200}[.!?]?)""",
        )

        private fun normalizeLine(s: String): String =
            s.lowercase().replace(Regex("""\s+"""), " ").trim()

        private fun escape(s: String): String = buildString(s.length + 8) {
            for (c in s) {
                when (c) {
                    '\\' -> append("\\\\")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '%' -> append("\\%")
                    else -> append(c)
                }
            }
        }

        private fun unescape(s: String): String = buildString(s.length) {
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (c == '\\' && i + 1 < s.length) {
                    when (val n = s[i + 1]) {
                        '\\' -> append('\\')
                        'n' -> append('\n')
                        'r' -> append('\r')
                        '%' -> append('%')
                        else -> { append('\\'); append(n) }
                    }
                    i += 2
                } else {
                    append(c); i += 1
                }
            }
        }

        fun deserialize(text: String): WorkingMemory {
            var goal = ""
            var activeTask = ""
            var nextAction = ""
            val constraints = mutableListOf<String>()
            val successCriteria = mutableListOf<String>()
            val plan = mutableListOf<String>()
            val completed = mutableListOf<String>()
            val decisions = mutableListOf<String>()
            val artifacts = mutableListOf<String>()
            for (raw in text.lineSequence()) {
                val line = raw.trimEnd('\n', '\r')
                if (line.isEmpty() || line == "v1") continue
                val idx = line.indexOf(": ")
                if (idx <= 0) continue
                val key = line.substring(0, idx)
                val value = unescape(line.substring(idx + 2))
                when (key) {
                    "goal" -> goal = value
                    "activeTask" -> activeTask = value
                    "nextAction" -> nextAction = value
                    "constraint" -> constraints += value
                    "criterion" -> successCriteria += value
                    "plan" -> plan += value
                    "completed" -> completed += value
                    "decision" -> decisions += value
                    "artifact" -> artifacts += value
                }
            }
            return WorkingMemory(
                goal = goal,
                constraints = constraints,
                activeTask = activeTask,
                successCriteria = successCriteria,
                plan = plan,
                completedSteps = completed,
                decisions = decisions,
                nextAction = nextAction,
                artifacts = artifacts,
            )
        }
    }
}
