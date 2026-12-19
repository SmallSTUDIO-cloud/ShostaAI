# Android / Kotlin module

Scope: `app/src/main/java/ai/shosta/app/**` — Kotlin coroutine + Flow, ViewModels, lifecycle, prompt assembly, memory. Rules below were verified against this repo unless marked otherwise.

## Verified repo conventions

- Kotlin + Compose BOM (material3) UI; version catalog in `gradle/libs.versions.toml` — check it before pinning a new dependency.
- Native engine calls run on `Dispatchers.IO` under a mutex (`engine/LlamaEngine.kt`); UI state flows as `StateFlow`.
- State collection in Compose goes through the local bridge `ui/ComposeHelpers.kt` (`StateFlow.asComposeState()`), **not** `collectAsStateWithLifecycle` — the project deliberately does not depend on `lifecycle-runtime-compose` for this. Do not add it for this purpose.
- NDK pinned: `ndkVersion = "29.0.13113456"` (`app/build.gradle.kts`). Do not change NDK, CMake or llama.cpp patches without the native module's constraints and green CI native proofs.
- R8 off: `isMinifyEnabled=false`, `isShrinkResources=false` — see `AGENTS.md`.
- App logs via `android.util.Log` (e.g. tag `ShostaUI`), never raw stdout for user-critical paths.

## Prompt assembly — the contract you must not break (verified)

`data/memory/PromptAssembler.kt` is the single place that decides what text reaches the engine. Key verified facts:

- `PROACTIVE_COMPACT_AT = 0.90f` — when the *assembled prompt* occupancy exceeds this, the assembler drops the **oldest** transcript messages to fit and sets `Assembly.needsKvReset = true`.
- Memory has its own budget: `memoryBudget(nCtx) = clamp(nCtx/8, 128, 1024)` tokens; output reserve `reserveOutputTokens = clamp(nCtx/4, 256, 1024)` — subtracted from the transcript budget up front.
- The working-memory block is embedded **inline only in the latest user message**, behind the fence constants `MEMORY_FENCE_OPEN`/`MEMORY_FENCE_CLOSE` ("never mention these notes").
- Re-sending an unchanged memory block is forbidden by the design: prefix stability requires the new turn's prompt to *extend* the frozen previous prompt byte-identically; `embedMemory=false` is used when the fingerprint is unchanged (see caller in `chat/ChatViewModel.kt`).
- KV-prefix-stability rule: any assembly that drops messages (or compacts memory) makes `needsKvReset == true`; the caller `ChatViewModel.kt` then calls `LlamaEngine.clearContext("prompt_compaction")` so native KV is rebuilt explicitly. **Never skip `clearContext("prompt_compaction")` when `needsKvReset` — stale KV is a correctness bug, not an optimization.**
- The latest user message is always included; assembly failing loudly beats silent truncation (see `PromptTooLongException` handling).

## Working with Kotlin here

Recommendation (adapted from ECC `kotlin-patterns` / `kotlin-coroutines-flows`):

- Prefer `val`, immutable data classes, sealed hierarchies for state (`Loading/Success/Error`-style); exhaustive `when` without `else` on sealed types.
- Null-safety: no `!!` without a comment justifying it; use Elvis/early-return at module boundaries.
- Coroutines: structured concurrency (`coroutineScope`, `viewModelScope`); never `GlobalScope`; `withContext(Dispatchers.IO)` around native/file calls; cancellation must remain cooperative (the Stop path relies on it).
- Flows: expose immutable `StateFlow`; collect with lifecycle-awareness (see `asComposeState()`); don't collect in loops per recomposition.
- Don't block the main thread in composition or in `viewModelScope` launches; keep native `startTurn`/`generateBatch` off the UI dispatcher.
- Exceptions: catch at boundaries (ViewModel), surface honest error notes to the UI; never swallow `ShostaEngineException` silently.
- Data persistence: archive = `data/archive/TranscriptDb.kt`; memory/task state = `data/memory/WorkingMemoryStore.kt`. Don't invent a third store.

## Testing expectations

See `testing-verification.md`. In particular, `app/src/test/java/ai/shosta/app/data/memory/PromptAssemblerTest.kt` and `ContextBudgetTest.kt` encode the assembly/budget contract — any change touching `PromptAssembler` **must** keep them green and add coverage for new behavior.

## Provenance

Adapted from ECC 2.2.3 (MIT © Affaan Mustafa): `android-clean-architecture`, `kotlin-patterns`, `kotlin-coroutines-flows`, `kotlin-testing`, `coding-standards`, `java-coding-standards`. Claude-Code frontmatter/commands/agents were dropped; ECC prose was re-verified against this repository; contradictions resolved in favor of the repo sources cited above.
