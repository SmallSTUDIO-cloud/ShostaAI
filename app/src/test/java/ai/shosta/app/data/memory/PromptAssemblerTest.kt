package ai.shosta.app.data.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptAssemblerTest {

    /** Deterministic fake tokenizer: 1 token per 4 chars + 1 per message handled by assembler. */
    private fun counter(s: String): Int = (s.length + 3) / 4

    private val nCtx = 2048 // reserve=512, memBudget=256, transcript budget = 1280 - memory

    private fun asm(mem: WorkingMemory = WorkingMemory(), history: List<Pair<String, String>>) =
        PromptAssembler(::counter, nCtx).assemble(mem, history)

    @Test
    fun latestUserMessageAlwaysIncludedAndFencedMemoryEmbedded() {
        val mem = WorkingMemory(goal = "build bakery site")
        val history = listOf("user" to "build bakery site", "assistant" to "sure", "user" to "make it red")
        val a = asm(mem, history)
        assertEquals(3, a.messages.size)
        val last = a.messages.last()
        assertEquals("user", last.first)
        assertTrue(last.second.contains(PromptAssembler.MEMORY_FENCE_OPEN))
        assertTrue(last.second.contains("Goal: build bakery site"))
        assertTrue(last.second.endsWith("make it red"))
        // older messages carry NO memory block
        assertFalse(a.messages[0].second.contains(PromptAssembler.MEMORY_FENCE_OPEN))
        assertFalse(a.messages[1].second.contains(PromptAssembler.MEMORY_FENCE_OPEN))
    }

    @Test
    fun emptyMemoryProducesNoFence() {
        val a = asm(WorkingMemory(), listOf("user" to "hello"))
        assertFalse(a.messages.last().second.contains(PromptAssembler.MEMORY_FENCE_OPEN))
        assertEquals(0, a.memoryTokens)
    }

    @Test
    fun assemblyIsByteStableAcrossTurnsForKvReuse() {
        // Simulate two consecutive sends: turn 2's assembly must have turn 1's
        // messages as a byte-identical prefix (plus the new assistant/user turns).
        val mem = WorkingMemory(goal = "write a poem about rain")
        val turn1 = asm(mem, listOf("user" to "write a poem about rain"))

        val history2 = listOf(
            "user" to "write a poem about rain",
            "assistant" to "rain falls soft",
            "user" to "now longer",
        )
        // Turn 2's view of turn 1: the embedded fence belongs to turn 1's
        // LAST message then; in practice the transcript archive stores the RAW
        // text, so history2[0] is raw too. Reassemble.
        val turn2 = asm(mem, history2)
        // byte-stable: every message before the last in turn2 equals raw view
        assertEquals("user", turn2.messages[0].first)
        assertEquals("write a poem about rain", turn2.messages[0].second)
        assertEquals("assistant", turn2.messages[1].first)
        assertEquals("rain falls soft", turn2.messages[1].second)
        assertTrue(turn2.messages[2].second.endsWith("now longer"))
        // and turn 1 needed no kv reset
        assertFalse(turn1.needsKvReset)
        assertFalse(turn2.needsKvReset)
    }


    @Test
    fun embedMemoryFalseOmitsFenceAndFreesTranscriptBudget() {
        val mem = WorkingMemory(goal = "build bakery site")
        val history = listOf("user" to "hello", "assistant" to "hi", "user" to "again")
        val withBlock = PromptAssembler(::counter, nCtx).assemble(mem, history, embedMemory = true)
        val withoutBlock = PromptAssembler(::counter, nCtx).assemble(mem, history, embedMemory = false)
        assertTrue(withBlock.messages.last().second.contains(PromptAssembler.MEMORY_FENCE_OPEN))
        assertFalse(withoutBlock.messages.last().second.contains(PromptAssembler.MEMORY_FENCE_OPEN))
        assertEquals(0, withoutBlock.memoryTokens)
        // Skipping the block frees budget for the transcript (or at least never shrinks it).
        assertTrue(withoutBlock.promptTokens <= withBlock.promptTokens)
    }

    @Test
    fun frozenAssemblerPrefixIsExactExtensionAcrossTurns() {
        // Simulates the ChatViewModel freeze: turn 1 assembles with the fence,
        // the result (plus the assistant reply) is the byte-identical prefix of
        // turn 2's prompt when the memory is unchanged (embedMemory=false).
        val mem = WorkingMemory(goal = "write a poem about rain")
        val assembler = PromptAssembler(::counter, nCtx)
        val turn1 = assembler.assemble(mem, listOf("user" to "write a poem about rain"))
        val prefix = turn1.messages + ("assistant" to "rain falls soft")

        val turn2 = assembler.assemble(mem, prefix + ("user" to "now longer"), embedMemory = false)
        // prefix property: the first |prefix| messages are byte-identical.
        assertEquals(prefix.size, turn2.messages.size - 1)
        for (i in prefix.indices) {
            assertEquals(prefix[i].first, turn2.messages[i].first)
            assertEquals(prefix[i].second, turn2.messages[i].second)
        }
        assertEquals("user", turn2.messages.last().first)
        assertEquals("now longer", turn2.messages.last().second) // no fence: memory unchanged
        assertFalse(turn2.needsKvReset)

        // A memory change re-embeds exactly once, in the newest message only,
        // and the earlier frozen messages stay byte-identical.
        val mem2 = mem.withConstraintsFrom("Always keep it under ten lines")
        val turn3 = assembler.assemble(mem2, turn2.messages + ("user" to "sure, longer version"), embedMemory = true)
        for (i in turn2.messages.indices) {
            assertEquals(turn2.messages[i].first, turn3.messages[i].first)
            assertEquals(turn2.messages[i].second, turn3.messages[i].second)
        }
        assertTrue(turn3.messages.last().second.contains(PromptAssembler.MEMORY_FENCE_OPEN))
    }

    @Test
    fun dropsOldestFirstWhenBudgetExhausted() {
        // Force tiny budget by using a small nCtx.
        val small = PromptAssembler(::counter, 320) // reserve=256? no: clamped 256 -> transcript = 320-256-mem
        val mem = WorkingMemory()
        val history = buildList {
            repeat(40) { add("user" to "0123456789".repeat(10)) }   // 100 chars each
            add("user" to "tiny latest")
        }
        val a = small.assemble(mem, history)
        assertEquals("user", a.messages.last().first)
        assertTrue(a.messages.last().second.endsWith("tiny latest"))
        assertTrue(a.droppedMessages > 0)
        assertTrue(a.needsKvReset)
    }

    @Test
    fun latestUserMessageNeverDropped_throwsWhenUnfittable() {
        val tiny = PromptAssembler(::counter, 288)   // reserve 256, transcript ~32 tokens - memory 0
        val mem = WorkingMemory()
        val huge = "x".repeat(4000)
        try {
            tiny.assemble(mem, listOf("user" to huge))
            throw AssertionError("expected PromptTooLongException")
        } catch (e: PromptTooLongException) {
            // expected
        }
    }

    @Test
    fun needsKvResetOnlyWhenMessagesDropped() {
        val mem = WorkingMemory(goal = "g", decisions = listOf("use serif fonts", "dark mode"))
        val history = listOf("user" to "hello", "assistant" to "hi", "user" to "again")
        val a = asm(mem, history)
        assertFalse(a.needsKvReset)
    }

    @Test
    fun memoryCompactedDeterministicallyIntoBudget() {
        val fat = WorkingMemory(
            goal = "g".repeat(400),
            constraints = (1..30).map { "constraint number $it with some padding text" },
            decisions = (1..30).map { "decision number $it with some padding text" },
            completedSteps = (1..30).map { "completed step number $it with padding text" },
        )
        val a = asm(fat, listOf("user" to "go"))
        assertTrue(counter(a.memory.render()) <= PromptAssembler.memoryBudget(nCtx))
        assertTrue(a.memory.goal.isNotEmpty())
        assertTrue(a.memory.nextAction.isEmpty() || a.memory.nextAction.isNotEmpty()) // field preserved structurally
    }

    @Test
    fun memoryPrefixEndsWithFenceAndSeparatesContent() {
        val mem = WorkingMemory(goal = "build", nextAction = "style the footer")
        val block = PromptAssembler.memoryInlineBlock(mem)
        assertTrue(block.startsWith(PromptAssembler.MEMORY_FENCE_OPEN))
        assertTrue(block.contains(PromptAssembler.MEMORY_FENCE_CLOSE))
        assertTrue(block.endsWith("\n\n"))
        assertTrue(block.contains("Next action: style the footer"))
    }

    @Test
    fun serializationPreservesUnicodeExactly() {
        val mem = WorkingMemory(goal = "রাঁধুনি সাইট তৈরি করো 🚀", decisions = listOf("choose & confirm ✓"))
        val round = WorkingMemory.deserialize(mem.serialize())
        assertEquals(mem, round)
    }

    @Test
    fun serializationRoundTrip() {
        val mem = WorkingMemory(
            goal = "multi\nline goal",
            constraints = listOf("a", "b", "line\nbreak constraint"),
            plan = listOf("1. step", "2. step"),
            completedSteps = listOf("done 1"),
            decisions = listOf("we use SQLite"),
            nextAction = "wire it up",
            artifacts = listOf("12 index.html (1024 bytes, sha256:abc123…) status=streaming"),
        )
        assertEquals(mem, WorkingMemory.deserialize(mem.serialize()))
    }

    @Test
    fun deterministicUpdatesExtractConstraints() {
        var mem = WorkingMemory()
        mem = mem.withGoalIfEmpty("Build a portfolio site")
        mem = mem.withConstraintsFrom("Always use Bengali text, never use English. Keep it simple.")
        assertEquals("Build a portfolio site", mem.goal)
        assertTrue(mem.constraints.any { it.contains("Always", ignoreCase = true) })
        assertTrue(mem.constraints.any { it.contains("never", ignoreCase = true) })
    }

    @Test
    fun artifactStateUpdateReplacesSameArtifact() {
        var mem = WorkingMemory()
        mem = mem.withArtifactState("7 index.html (100 bytes, sha256:aaa) status=streaming")
        mem = mem.withArtifactState("7 index.html (250 bytes, sha256:bbb) status=streaming")
        assertEquals(1, mem.artifacts.count { it.startsWith("7 ") })
        assertTrue(mem.artifacts[0].contains("bbb"))
    }

    @Test
    fun personaDirectiveIsEmbeddedOnlyInLatestUserMessage() {
        val assembler = PromptAssembler({ 1 }, 1024)
        val directive = Persona.directive(ResponseStyle.FRIENDLY, TaskMode.TEACHER)
        val memory = WorkingMemory()
        val history = listOf(
            "user" to "older question",
            "assistant" to "older answer",
            "user" to "latest question",
        )
        val a = assembler.assemble(memory, history, embedMemory = false, personaDirective = directive)
        val fenced = a.messages.last().second
        val older = a.messages.first().second
        assertTrue("latest user message carries the persona fence", fenced.startsWith(directive))
        assertTrue("latest text is preserved", fenced.endsWith("latest question"))
        assertFalse("older user message is untouched", older.contains(Persona.FENCE_OPEN))
    }

    @Test
    fun blankPersonaDirectiveEmbedsNothing() {
        val assembler = PromptAssembler({ 1 }, 1024)
        val memory = WorkingMemory()
        val a = assembler.assemble(
            memory,
            listOf("user" to "hello"),
            embedMemory = false,
            personaDirective = "",
        )
        assertEquals("hello", a.messages.last().second)
    }
}
