package ai.shosta.app.data.memory

/**
 * Layer C + prompt assembly (plan 004).
 *
 * Builds the EXACT message list sent to the native engine for one turn.
 * Everything is budgeted in REAL tokens (the caller supplies a counter, in
 * production `LlamaEngine::countTokens`), never in characters alone:
 *
 *   n_ctx
 *     - memory inline block (compacted to [memoryBudget])
 *     - reserve for the model's answer ([reserveOutputTokens])
 *   = transcript budget → newest-first greedy inclusion; the latest user
 *     message is ALWAYS included or the assembly fails loudly.
 *
 * KV-prefix-stability rule (important): the working-memory block is embedded
 * INLINE in the LATEST user message only, behind a fence. Older turns are
 * re-emitted byte-identically every turn, so the assembled prompt of turn
 * N+1 is the assembled prompt of turn N plus appended turns — the native
 * incremental KV path (and the Phase 1 reuse accounting) is preserved.
 * (Earlier drafts put a system preamble at the head or before the last
 * turn; any of those invalidate the whole-history prefix whenever the
 * memory changes, forcing a full re-prefill every turn.)
 *
 * When messages had to be dropped to fit the budget, assembly sets
 * [Assembly.needsKvReset] — the caller MUST reset the native KV state
 * explicitly (logged, reason "prompt_compaction"), because the previous turn's
 * KV can no longer be a prefix of this prompt. When nothing was dropped,
 * assembly is byte-stable for unchanged input and the incremental KV path
 * stays in effect.
 */
class PromptAssembler(
    private val tokenCounter: (String) -> Int,
    private val nCtx: Int,
) {
    data class Assembly(
        /** role -> content list for the native engine. The last entry is always the latest user message. */
        val messages: List<Pair<String, String>>,
        /** Tokens reported for the assembled prompt. */
        val promptTokens: Int,
        /** Occupancy of the prompt vs n_ctx in [0,1]. */
        val occupancy: Float,
        /** How many oldest transcript messages were dropped to fit the budget. */
        val droppedMessages: Int,
        /** True when messages were dropped or memory was compacted - caller must reset KV. */
        val needsKvReset: Boolean,
        /** Working memory after in-assembly compaction. */
        val memory: WorkingMemory,
        /** Tokens of the inline memory block (0 when memory was empty). */
        val memoryTokens: Int,
    )

    companion object {
        const val PROACTIVE_COMPACT_AT = 0.75f
        const val PROACTIVE_TARGET = 0.70f

        /** Memory budget: nCtx/8, clamped to [128, 1024] tokens. */
        fun memoryBudget(nCtx: Int): Int = (nCtx / 8).coerceIn(128, 1024)

        /** Output reserve: nCtx/4, clamped to [256, 1024] tokens. */
        fun reserveOutputTokens(nCtx: Int): Int = (nCtx / 4).coerceIn(256, 1024)

        /** Conservative per-message chat-template overhead (role tags, newlines). */
        private const val PER_MESSAGE_OVERHEAD = 6

        const val MEMORY_FENCE_OPEN = "[Shosta working memory - persistent, compact]"
        const val MEMORY_FENCE_CLOSE = "[end working memory]"

        /** Render the fenced inline memory block for embedding in the latest user message. */
        fun memoryInlineBlock(memory: WorkingMemory): String =
            buildString {
                append(MEMORY_FENCE_OPEN).append('\n')
                append(memory.render())
                append('\n').append(MEMORY_FENCE_CLOSE).append("\n\n")
            }
    }

    /**
     * Assemble the prompt for one turn.
     *
     * @param memory the current Layer-C state (compacted in-place if needed)
     * @param history the FULL transcript (USER/ASSISTANT, chronological),
     *   INCLUDING the latest user message as the last element.
     * @throws PromptTooLongException if even the latest user message cannot fit.
     */
    fun assemble(
        memory: WorkingMemory,
        history: List<Pair<String, String>>,
        /** >1 shrinks the transcript budget (used by the CONTEXT_OVERFLOW retry). */
        reserveMultiplier: Float = 1f,
    ): Assembly {
        require(history.isNotEmpty()) { "empty history" }
        require(history.last().first == "user") { "history must end with the latest user message" }
        val reserve = (reserveOutputTokens(nCtx) * reserveMultiplier).toInt()
            .coerceAtMost(nCtx - 64)
        val memBudget = memoryBudget(nCtx)

        // 1) Compact the memory into its own budget first (deterministic).
        val compactedMemory = memory.compactToBudget(memBudget, tokenCounter)
        val inlineBlock = if (compactedMemory.isEmpty()) "" else memoryInlineBlock(compactedMemory)
        val memoryTokens = if (inlineBlock.isEmpty()) 0 else tokenCounter(inlineBlock)

        val transcriptBudget = (nCtx - reserve - memoryTokens).coerceAtLeast(0)

        // 2) Greedily include transcript messages from the newest backwards.
        val included = ArrayDeque<Pair<String, String>>()
        var used = 0
        for (i in history.indices.reversed()) {
            val msg = history[i]
            // The latest user message carries the inline memory block.
            val t = tokenCounter(msg.second) + PER_MESSAGE_OVERHEAD +
                if (i == history.lastIndex) memoryTokens else 0
            if (used + t <= transcriptBudget) {
                included.addFirst(msg)
                used += t
            } else if (included.isEmpty()) {
                throw PromptTooLongException(
                    "latest message needs $t tokens; budget is $transcriptBudget (n_ctx=$nCtx)",
                )
            } else {
                break
            }
        }

        // 3) Proactive compaction (backstop): drop oldest above the water mark.
        var list = included.toList()
        var occ = (memoryTokens + used).toFloat() / nCtx
        while (occ > PROACTIVE_COMPACT_AT && list.size > 1) {
            val head = list.first()
            used -= tokenCounter(head.second) + PER_MESSAGE_OVERHEAD
            list = list.drop(1)
            occ = (memoryTokens + used).toFloat() / nCtx
        }

        // 4) Embed the memory block into the LATEST user message only.
        val assembled = list.mapIndexed { idx, msg ->
            if (idx == list.lastIndex && msg.first == "user" && inlineBlock.isNotEmpty()) {
                msg.copy(second = inlineBlock + msg.second)
            } else {
                msg
            }
        }

        // Memory changes NEVER invalidate the prefix: the old inline block is
        // frozen inside the historical user message. Only dropping turns does.
        val promptTokens = memoryTokens + used
        val needsKvReset = (history.size - list.size) > 0
        return Assembly(
            messages = assembled,
            promptTokens = promptTokens,
            occupancy = promptTokens.toFloat() / nCtx,
            droppedMessages = history.size - list.size,
            needsKvReset = needsKvReset,
            memory = compactedMemory,
            memoryTokens = memoryTokens,
        )
    }

    private fun WorkingMemory.isEmpty(): Boolean =
        goal.isEmpty() && constraints.isEmpty() && activeTask.isEmpty() &&
            successCriteria.isEmpty() && plan.isEmpty() && completedSteps.isEmpty() &&
            decisions.isEmpty() && nextAction.isEmpty() && artifacts.isEmpty()
}

class PromptTooLongException(message: String) : IllegalStateException(message)
