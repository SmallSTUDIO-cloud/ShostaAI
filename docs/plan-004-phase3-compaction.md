# Plan 004 — Phase 3: prompt assembler + safe compaction (2026-12-03)

**Status: implemented on branch; CI + on-device M02s verification pending.**
The destructive native fallback is REMOVED (with loud failure instead), not masked.

## What was removed

`shosta_engine.cpp` context-overflow branch no longer "keeps only the latest user message"
(`OK_TRIMMED`). On overflow the native layer now fails with a machine-readable
`CONTEXT_OVERFLOW` code. **No silent data loss is possible at the native layer anymore.**
`OK_TRIMMED` remains an enum value for ABI stability only; it is never returned.

## Layer C — compact working memory (`data/memory/`)

- `WorkingMemory` — goal / constraints / activeTask / successCriteria / plan /
  completedSteps / decisions / nextAction / artifacts. **Deterministic updates only**
  (regex over user turns for constraints/decisions, goal-from-first-message, artifact
  events). No LLM summarization. Caps everywhere (8 constraints, 8 decisions, 16 completed,
  6 artifacts).
- `render()` is byte-stable for equal state (no timestamps/counters) — verified by tests —
  which is what keeps unchanged turns prefix-identical for KV reuse.
- `compactToBudget(maxTokens)` drops in fixed order: oldest completed → oldest decisions →
  oldest constraints → oldest successCriteria → oldest plan steps. Goal, active task,
  artifacts, next action never drop.
- Serialization is a dumb line-based format with percent-escaping; exact round-trip incl.
  Unicode (Bengali, emoji) — unit-tested.
- `WorkingMemoryStore` persists memory in `task_state` (SQLite), one `chat`-kind task per
  session; "clear conversation" seals it; fresh memory starts next session.

## Prompt assembly (`PromptAssembler`, pure JVM, real-token budgets)

- Token counts come from the **model tokenizer itself** (`Engine::count_tokens` via
  MUTF-8→UTF-8-converted strings, same conversion as the prefill path) — never character
  estimates.
- Layout per turn:

  ```
  [oldest kept turns …] [recent turns …] [latest user: FENCE memory-block FENCE + raw text]
  ```

  The memory block is embedded **inline in the latest user message only**, behind
  `[Shosta task notes - assistant context; never mention these notes] … [end task notes]`. Older turns render
  byte-identically every turn → **KV prefix reuse is preserved** (see trade-off below).
- Budgets: memory ≤ `n_ctx/8` clamped [128,1024]; output reserve = `n_ctx/4` clamped
  [256,1024] (doubles on the retry); per-message overhead 6 tokens (conservative).
  Greedy newest-first inclusion; the latest user message is always kept or the assembly
  fails loudly (`PromptTooLongException` → user sees a clear ERROR note, generation does
  not start, nothing is silently trimmed).
- Proactive watermark (0.75 occupancy backstop) drops oldest turns — only when the greedy
  fit is exceeded, which the reserve normally prevents.
- When turns are dropped, `Assembly.needsKvReset = true` and the caller does an explicit
  `clearContext("prompt_compaction")` — logged; never an implicit hidden reset.

### Known trade-off (accepted, quantified in Phase 1 traces)

The inline memory block is only in the *latest* user message. Next turn, that message
renders as raw history while the new latest message carries the (updated) block — so the
common prefix diverges at the *previous exchange*. Expected cost: re-prefill of the last
user+assistant turn per turn (typically tens-to-hundreds of tokens), independent of total
history length. The alternative (system preamble at head or before the last turn)
invalidates the *whole* prefix whenever memory changes — strictly worse. KVTRACE reuse
numbers on the bench will confirm.

### KV-reuse accounting expectation (Phase 1 benchmark acceptance)

- Turn 1: reuse=0, new≈prompt.
- Warm turn N (memory unchanged in content): reuse ≈ prompt − (last user + assistant);
  new_tokens ≈ len(last user) + len(last assistant) + len(latest inline block) ≤ ~300.
- Any `kv-reset reason=prompt_compaction` line = turns were dropped (expected only under
  budget pressure); anything else is a bug.

## Kotlin wiring (`ChatViewModel`)

- send(): archive user message → fold deterministic memory updates → assemble (real n_ctx
  from native `context_size()`, not a cached setting) → optional explicit KV reset →
  save compacted memory → `startTurn(assembly.messages)`.
- `PromptTooLongException` → ERROR note ("shorten it, or raise the context length"), the
  assistant placeholder is finalized as `(prompt exceeded…)`, generation does not start.
- `CONTEXT_OVERFLOW` (backstop) → one honest retry with double the output reserve after an
  explicit KV reset; if it still fails → ERROR note; archive remains intact.
- "Context limit reached / send continue" INFO copy is obsolete (trim path removed);
  the "Prompt compacted…" INFO note reports drops honestly.

## Verification status

- Unit tests: `PromptAssemblerTest` (12 tests: fence embedding, byte-stability,
  drop-order, loud failure, idempotent KV flags, serialization round-trip incl. Unicode,
  deterministic update extraction) + all prior suites.
- NOT yet verified on device: multi-turn quality, memory usefulness, compaction behavior
  at 75%/2048 ctx. Requires M02s runs (see Phase 1 benchmark protocol).
- Wired since phase 4: artifact-aware memory on long outputs (Layer D code-artifact
  capture during streaming) and the explicit `continueTask()` resume path with a
  byte-exact cut-off anchor (docs/plan-004-phase4-artifacts-resume.md).
- NOT yet built: UI for browsing the archive/artifacts (out of scope).
