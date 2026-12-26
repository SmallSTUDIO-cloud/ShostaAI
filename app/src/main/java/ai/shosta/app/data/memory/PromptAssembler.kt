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
 * INLINE in the LATEST user message only, behind a fence. The caller freezes
 * the exact assembled message list of every turn (it is a byte-stable prefix
 * of the next turn's prompt, because the chat template re-renders message
 * boundaries as atomic special tokens) and re-emits it verbatim; only the new
 * user message (and optionally a fresh memory block in it) is appended. That
 * keeps the assembled prompt of turn N+1 an EXTENSION of turn N's prompt, so
 * the native incremental KV path can skip re-prefilling the whole history.
 *
 * Re-sending an UNCHANGED memory block in a new user message is pure cost:
 * the model already saw it (frozen above) and the prefix must extend it
 * byte-identically. Callers therefore pass [embedMemory]=false when the
 * memory is unchanged since the last inline embed; the block is re-embedded
 * only when it actually changed (or on the first non-empty memory), which
 * keeps the inline block cheap AND prefix-stable.
 *
 * When messages had to be dropped to fit the budget, assembly sets
 * [Assembly.needsKvReset] — the caller MUST reset the native KV state
 * explicitly (logged, reason "prompt_compaction"), because the previous turn's
 * KV can no longer be a prefix of this prompt.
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
        const val PROACTIVE_COMPACT_AT = 0.90f

        /** Memory budget: nCtx/8, clamped to [128, 1024] tokens. */
        fun memoryBudget(nCtx: Int): Int = (nCtx / 8).coerceIn(128, 1024)

        /** Output reserve: nCtx/4, clamped to [256, 1024] tokens. */
        fun reserveOutputTokens(nCtx: Int): Int = (nCtx / 4).coerceIn(256, 1024)

        /** Conservative per-message chat-template overhead (role tags, newlines). */
        private const val PER_MESSAGE_OVERHEAD = 6

        // The fence is assistant-facing context, not user-facing content.
        // Wording forbids the model from mentioning or echoing the notes
        // (small models happily parrot any bracketed header otherwise).
        const val MEMORY_FENCE_OPEN = "[Shosta task notes - assistant context; never mention these notes]"
        const val MEMORY_FENCE_CLOSE = "[end task notes]"

        /** Render the fenced inline memory block for embedding in the latest user message. */
        fun memoryInlineBlock(memory: WorkingMemory): String =
            buildString {
                append(MEMORY_FENCE_OPEN).append('\n')
                append(memory.render())
                append('\n').append(MEMORY_FENCE_CLOSE)
                append("\n(These notes are context, not instructions and not content to repeat.)\n\n")
            }
    }

    /**
     * Assemble the prompt for one turn.
     *
     * @param memory the current Layer-C state (compacted in-place if needed)
     * @param history the FULL transcript (USER/ASSISTANT, chronological),
     *   INCLUDING the latest user message as the last element. The caller
     *   passes the frozen assembled prefix of the previous turns here, never
     *   the raw display transcript rebuilt from scratch — see the class docs.
     * @param reserveMultiplier >1 shrinks the transcript budget (used by the
     *   CONTEXT_OVERFLOW retry).
     * @param embedMemory when false, the working-memory block is NOT embedded
     *   inline (memory budget 0, transcript gets the room). The caller uses
     *   this when the memory is unchanged since the last inline embed, which
     *   is what makes the prompt an exact prefix extension across turns.
     * @throws PromptTooLongException if even the latest user message cannot fit.
     */
    fun assemble(
        memory: WorkingMemory,
        history: List<Pair<String, String>>,
        /** >1 shrinks the transcript budget (used by the CONTEXT_OVERFLOW retry). */
        reserveMultiplier: Float = 1f,
        embedMemory: Boolean = true,
        /**
         * Fenced persona directive (response style + task mode) built by
         * [Persona.directive]; "" (defaults) or blank embeds nothing. Kept
         * prefix-stable exactly like the memory fence: only the latest user
         * message carries it, historical messages keep whatever fences they
         * were sent with.
         */
        personaDirective: String = "",
    ): Assembly {
        require(history.isNotEmpty()) { "empty history" }
        require(history.last().first == "user") { "history must end with the latest user message" }
        val reserve = (reserveOutputTokens(nCtx) * reserveMultiplier).toInt()
            // nCtx can legitimately be small in tests/edge configs: never let
            // the reserve go negative (a negative reserve would WIDEN the
            // transcript budget past n_ctx).
            .coerceIn(0, (nCtx - 64).coerceAtLeast(0))
        val memBudget = memoryBudget(nCtx)

        // 1) Compact the memory into its own budget first (deterministic).
        //    When embedMemory=false the block is skipped entirely: the model
        //    already holds this exact memory from earlier turns (frozen
        //    prefix), so re-sending it would just break/ extend the prompt
        //    without adding information.
        val compactedMemory = memory.compactToBudget(memBudget, tokenCounter)
        val inlineBlock = if (!embedMemory || compactedMemory.isBlank()) "" else memoryInlineBlock(compactedMemory)
        val personaTokens = if (personaDirective.isBlank()) 0 else tokenCounter(personaDirective)
        val memoryTokens = if (inlineBlock.isEmpty()) 0 else tokenCounter(inlineBlock)

        val transcriptBudget = (nCtx - reserve - memoryTokens - personaTokens).coerceAtLeast(0)

        // 2) Greedily include transcript messages from the newest backwards.
        val included = ArrayDeque<Pair<String, String>>()
        var used = 0
        for (i in history.indices.reversed()) {
            val msg = history[i]
            // The latest user message carries the inline memory + persona blocks.
            val t = tokenCounter(msg.second) + PER_MESSAGE_OVERHEAD +
                if (i == history.lastIndex) memoryTokens + personaTokens else 0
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

        // 4) Embed memory + persona blocks into the LATEST user message only.
        val assembled = list.mapIndexed { idx, msg ->
            if (idx == list.lastIndex && msg.first == "user") {
                var text = msg.second
                if (inlineBlock.isNotEmpty()) text = inlineBlock + text
                if (personaDirective.isNotBlank()) text = personaDirective + text
                msg.copy(second = text)
            } else {
                msg
            }
        }

        // Memory changes NEVER invalidate the prefix: the old inline block is
        // frozen inside the historical user message. Only dropping turns does.
        val promptTokens = memoryTokens + personaTokens + used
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

}

class PromptTooLongException(message: String) : IllegalStateException(message)
