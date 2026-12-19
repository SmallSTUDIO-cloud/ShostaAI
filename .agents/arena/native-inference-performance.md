# Native inference performance module

Scope: latency, KV cache reuse, prefill/decode, and how to measure — for the SD450-class M02s (4 GB) and the ~6 GB M21. Everything below distinguishes **device-measured facts** from **documented estimates**.

## Device-measured facts (this repo's own records)

From `docs/performance-optimization-001.md` / `002.md` / `performance-investigation-001.md` (M02s, Qwen3.5-2B Q4_K_M, CPU-only):

- Generation ≈ **1.58–1.66 tok/s**; prompt processing ≈ **2.1–2.9 tok/s**; first token (cold turn) **6.6–20.8 s**; model load 3.04–5.15 s; process RSS ≈ 1.3 GB; context reuse reported **0 tokens** at baseline (i.e. KV reuse was ineffective before the 0.2.x work).
- Decode is **memory-bandwidth/latency-bound**, not compute-bound: flat scaling over 1–4 A53 threads + unchanged temperature. Prefill **is** compute-bound (thread count matters there — `ModelManagerViewModel` applies all cores, max 8, to prefill; decode uses the tier's recommended count).
- M02s NEON path exists but kernel-level magnitude is **unmeasured** — it does not change bandwidth limits.
- Decode-vs-prefill asymmetry is why a 5k-token prompt reload is catastrophic while decode stays ~1.5 tok/s.

## What the engine actually does (verified in source)

- Prompt re-read cost is what KV reuse eliminates: `common_prefix_len` + turn-start suffix trim in `shosta_engine.cpp` keeps the KV cache aligned to the re-rendered prompt; `reuse=N kv_pos=M` in `KVTRACE kv-turn-start` shows it working.
- `PromptAssembler` can invalidate reuse: dropping oldest turns (`needsKvReset`) → `clearContext("prompt_compaction")` → full re-prefill next turn. Fixed as of 0.2.1 by raising `PROACTIVE_COMPACT_AT` 0.75→0.90 (verified, `PromptAssembler.kt:59`).
- Output reserve is subtracted from the transcript budget regardless; ~5k-token artifacts still brush the window ceiling on 4 GB devices — splitting long work or raising the allocation (6144→tier max) is the durable fix (`ContextBudget.kt`).
- Q8_0 KV setting exists but is **off by default and unmeasured for speed** — treat as experimental.
- Diagnostics export (`ModelManagerViewModel.kt`): `Prompt processing: N new tokens in M ms (tok/s)` · `Reused from context: N tokens` · `First token (incl. template+tokenize)` · `KV resets so far this session` · `KV reset reasons` · `Last KV reset` (also duplicated in `memoryText()`).
- CI **native proofs** verify build/ELF correctness only. They prove nothing about speed.

## Measurement protocol (Recommendation)

1. Same device, same build, same model file, same settings (threads, context, q8_0). One variable per experiment.
2. Cold-start vs warm turns; ≥3 runs; keep the slowest as a datapoint, don't average away pathologies.
3. Record from Diagnostics (or `KVTRACE` log): `new tokens`, `prefill ms`, `tok/s`, `reused tokens`, `kv_pos`, `kv_epoch`, reset reasons.
4. For prefill regressions compare `prefill tok/s`, not wall-clock alone; for decode compare steady-state tokens/s after the first 32 tokens.
5. Claim language: "measured on M02s, build <sha>, settings <x> — tok/s from N runs". Anything else is an estimate and must be labeled as such.

## Rules

- No native/KV retuning (threads, batch, q8_0, CMake flags) without steps 1-4. Reasons must be attributable: a new KV clear path requires a new/updated reason string.
- Never edit `shosta_engine.cpp` for "obvious" wins (e.g. bigger batches) without a bench — the tier logic and compaction bar are balanced (0.2.0/0.2.1 exist because of real regressions).
- A faster-looking change that increases re-prefill is a regression by definition here; `Reused from context` must not drop below the frozen-prefix guarantee without an explained reason.
- If measurements can't be taken, ship the conservative behavior and say so.

## Provenance

Adapted from ECC 2.2.3 (MIT © Affaan Mustafa): `common/performance.md` (rules). Benchmark-loop/methodology content (`benchmark-methodology`, `latency-critical-systems`) is **not installed** in this project's `developer` profile and was not imported; the protocol above is derived from this repository's own docs.
