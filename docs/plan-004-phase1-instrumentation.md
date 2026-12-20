# Plan 004 — Phase 1 instrumentation & M02s benchmark protocol (2026-12-03)

**Status: instrumentation landed; benchmark data NOT YET COLLECTED (needs the Galaxy M02s).**
No performance claim may be made from this code alone. This document is the protocol + log guide.

## What changed (observation-only, zero inference-behavior change)

### Native (`shosta_engine.cpp` / `shosta_engine.h`)

1. **TTFT now starts at `do_start_turn()` entry** (`t_turn_start_us_`), i.e. it includes
   chat-template render + tokenization + prefill + sampling — the native half of
   send→first-token. Previously the clock started after the sampler chain was built,
   understating `first_token_ms`.
2. New per-turn stats: `template_ms`, `tokenize_ms`, `kv_epoch`.
3. **KV epoch counter**: every native KV/state reset (`llama_memory_clear` funnel
   `reset_kv_state(reason)`) increments `kv_epoch_` and logs it. Reasons logged:
   `kv_dirty_recovery`, `kv_trim_refused`, `context_overflow`, `user_clear`, `model_load`.
4. All KV tracing lines carry the `KVTRACE` prefix:

   ```
   KVTRACE turn-start: epoch=<e> history=<n> rendered_tokens=<t> new_tokens=<n> reuse=<k> kv_pos=<p> ctx=<c> template_ms=<ms> tokenize_ms=<ms>
   KVTRACE kv-diverge:    epoch=<e> diverge_at=<k> rendered=<t> state_before=<m> action=trim-suffix
   KVTRACE kv-trim-suffix: epoch=<e> kept_prefix=<k>
   KVTRACE kv-trim-refused: epoch=<e> fallback=full-clear
   KVTRACE kv-reset:      epoch=<e> reason=<r> state_tokens_before=<n>
   KVTRACE context-overflow: epoch=<e> rendered_tokens=<n> n_ctx=<c>
   KVTRACE turn-end:      epoch=<e> kv_pos=<p> generated=<g> full_reprefill=<0|1>
   ```

### JNI / Kotlin

5. `nativeStats` now exports 15 doubles (indices 12–14: `template_ms`, `tokenize_ms`, `kv_epoch`).
6. `LlamaEngine.GenStats` gains `templateMs`, `tokenizeMs`, `kvEpoch` (parse is size-defensive).
7. `ChatViewModel` logs `firstTokenObservedMs` — first moment any text exists (before the
   ~90 ms publish quantization) — alongside `firstTextMs` and `totalMs` in the `ShostaUI` tag.
   True send→first-visible-char TTFT on device ≈ `firstTextMs` (publish-quantized, upper bound)
   and `firstTokenObservedMs` (lower bound). The stats line now shows an honest
   "first token (incl. template+tokenize)" label in the support report.

## How to capture (on the M02s)

```bash
adb logcat -c                          # clear
# ... run the benchmark series in-app ...
adb logcat -d -s ShostaEngine:I ShostaUI:I | grep -E "KVTRACE|ShostaUI|turn finished" > /sdcard/bench004.txt
```

`generationStatsText()` in Settings → support report also shows per-turn template/tokenize/epoch.

## Benchmark protocol (M02s, in-place install, keep the SAF model handle)

1. Install the phase-1 build **in place** (never uninstall — model handle survives).
2. Fresh app start → wait **Ready**. Send the benchmark prompts **in one chat**, no clears:
   - Series A (long-output/coding): "Write a complete single-file HTML/CSS/JS website for a
     neighborhood bakery, with menu, hours, contact form, and styling." (run once)
   - Then the 1/5/10/20/30-turn series: send 30 short factual pings, e.g.
     turn N: "Reply with exactly: PING <N>" — but DO NOT cap output; we want real continuation.
3. Record per turn, from `KVTRACE turn-start` / `ShostaUI` / `turn finished`:

   | Turn | epoch | rendered_tokens | reuse | new_tokens | prefill_ms | prefill tok/s | firstTokenObservedMs | firstTextMs | publish first_token_ms | decode tok/s | full_reprefill |
   |---|---|---|---|---|---|---|---|---|---|---|---|
   | 1 | | | | | | | | | | | |
   | 5 | | | | | | | | | | | |
   | 10 | | | | | | | | | | | |
   | 20 | | | | | | | | | | | |
   | 30 | | | | | | | | | | | |

4. Pass criteria the plan demands before ANY optimization:
   - `reuse` should grow roughly with history length and `new_tokens` stay ≈ constant (within
     the seam-retokenization noise, typically a handful of tokens).
   - `epoch` must NOT change across normal turns. Any `kv-reset` line without an explicit
     user action is a bug to explain.
   - `full_reprefill=1` on any normal turn means the prefix re-tokenized across a seam and
     the suffix-trim path failed — record it, don't dismiss it.
5. Also record: peak RSS (`memdump[after load]` vs `memdump[after inference]`), battery/thermal
   state, and whether the model was cold (fresh process) or warm.
6. Repeat the whole series 3 times on a cool device; report p50/p95 of `firstTextMs` and
   decode tok/s; abort if thermal throttling is suspected (compare turn-1 across runs).

## KV-reuse diagnosis — hypotheses to confirm/refute with the trace

- **H1 (expected good case):** rendered suffix-only re-prefill; `reuse` ≈ prior `kv_pos`;
  epoch stable. → TTFT scales with *new* tokens only.
- **H2 (seam drift):** assistant tokens re-tokenize differently at the boundary → `diverge_at`
  is small (a few tokens before the seam); `kv-trim-suffix` keeps most of the prefix
  (`kept_prefix` large). Acceptable: still O(delta) prefill.
- **H3 (full divergence):** `diverge_at=0` or `kv-trim-refused` → full re-prefill every turn.
  Would confirm the prefix path is broken for this model/template (e.g. template inserts a
  turn-varying token). Evidence: epoch unchanged but `full_reprefill=1` every turn.
- **H4 (silent reset):** epoch bumps between ordinary turns without `kv-trim-refused`/
  `context_overflow` → some other path clears state; grep the trace for `kv-reset`.
- **H5 (template volatility):** `template_ms` large or prompt differs turn-to-turn for the
  same history → chat-template timestamp issue (already pinned via `session_now_`).

## Known non-goals for this phase

- No optimization. No prompt-assembly changes. No removal of the overflow fallback yet
  (that is Phase 3; removing it before the archive exists would destroy user data).
- No throughput claims until the M02s numbers exist.
