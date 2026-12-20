# Shosta AI 0.2.1 — first-token latency after context-full sessions

Date: 2026-12-15 · Version: 0.2.1 (vc 11)
Status: **built — unverified until run on device.**

## Why the first letter took so long after a 5k-token code answer

Evidence, from the code, not a guess:

1. Multi-turn KV reuse exists and is token-exact
   (`common_prefix_len` in `shosta_engine.cpp`); a turn only re-computes
   tokens AFTER the last divergent position.
2. Once the conversation plus inline memory passed the compaction bar,
   `PromptAssembler` dropped the OLDEST turns and flagged
   `needsKvReset` — the app then called `clearContext("prompt_compaction")`,
   wiping the KV state, so the *entire remaining conversation*
   (system + the ~5k tokens of HTML) was re-prefilled from token 0.
3. Result: with a full window, **every** subsequent turn re-prefilled the
   whole prompt. On Snapdragon 450-class CPUs, prefill is the slow part —
   the first visible token waits for the full re-read, every time.
   The user's read ("it reads everything again") was correct.
4. On builds ≤ 0.1.1 the device default was 2048 with a 4096 cap — a 5k-token
   session never fit, so compaction wiped KV on every turn.

## What changed

- `PROACTIVE_COMPACT_AT` 0.75 → **0.90** (`PromptAssembler.kt`). The output
  reserve is subtracted from the transcript budget regardless, so generation
  headroom is unchanged; this only stops the assembler from wiping KV while
  the conversation still fits. Fewer drops → far fewer `prompt_compaction`
  KV resets → KV prefix reuse survives realistic sessions.
- When compaction does drop turns, the in-app note now says plainly that the
  next reply is being re-prefilled and the first token can take a while
  (i.e. it is compute, not a freeze).
- Nothing on the native side was retuned blind; `prompt_compaction` still
  clears KV when a drop actually occurs (a suffix of the kept conversation
  can never match the KV prefix after the oldest turns are removed — partial
  reuse after a drop is 0 by construction).

## Not in this release / still open

- The real fix for permanent full-window sessions is avoiding the drop
  itself on long code turns (i.e. a strictly larger window than the workload).
  0.2.0 raised the ceiling to 6144 (4 GB) / 12288 (~6 GB) / up to 32768
  (8 GB+) — a 5k-token single-turn artifact still pushes the M02s to the
  edge; splitting long code work across turns/`Continue` remains the
  reliable pattern on this chip class.
- q8_0 KV speed neutrality on SD450 — unmeasured, off by default.
- All 0.2.x changes are CI-validated only; **nothing is device-verified.**
  Run Settings → Diagnostics after a session: `Prompt processing: … tok/s`,
  `Reused from context: …` and `Last KV reset:` tell the whole story.
