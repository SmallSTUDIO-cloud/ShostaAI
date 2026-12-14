# Plan 004 — Phase 0 baseline (2026-12-03)

Recorded before any Plan 004 code change. Everything here predates the plan work.

## Starting point

| Item | Value |
|---|---|
| Repository HEAD | `2e96a2e` — "proto10: restore normal product behavior after 002 root-cause fix" |
| Branch | `arena/ab771551-shostaai` (off `main` ancestry `50833af`) |
| Prior commit | `d371a08` — "proto9: fix the 002 startup crash - Kotlin declaration-order NPE (root cause)" |
| CI for 2e96a2e | run `49218712479` — **SUCCESS 6/6** (Native UTF-8 host tests, Kotlin compile, armv7 proof, APK+AAB build, model spec verification, aarch64 proof) |
| Known-good APK | CI artifact `shosta-ai-apks`, artifact id **`16720770832`** (~34.8 MB; use `app-release.apk`, versionCode 8, versionName `0.1.0-startupfix`) |
| Model (spec, verified vs HF) | `Qwen3.5-2B Q4_K_M` GGUF · file `qwen3.5-2b-Q4_K_M.gguf` · size `1,312,164,352` bytes (~1.31 GB) · SHA-256 `9a3d0aa6c920f096441139b6a254542da855223fdad06855ea00c6c087fd713d` · repo `gguf/Qwen3.5-2B-GGUF` |
| Target device | Samsung Galaxy **M02s** (SM-M025F), armeabi-v7a (32-bit), 4 GB RAM, Android 12, One UI 4.1 |
| Decode baseline | ≈ **1.5 tok/s** on M02s (in-chat observed) |
| llama.cpp submodule | pinned `d4adfb478e8f217a971686ed37a8cedd7c9cc7dd` + `0001-armv7a-neon-fp16-guard.patch` applied via `scripts/apply-patches.sh` (required after every submodule re-init) |
| GitHub auth | configured; artifact downloads from this sandbox fail (Azure blob host not reachable) — artifact must be fetched by the user/CI, not re-hashed here |

## Standing constraints carried into Plan 004

1. ARM32 (armeabi-v7a) + ARM64 both must keep building.
2. No runtime internet.
3. No dependency or llama.cpp upgrades unless a measured defect demands it.
4. Model quality, stability, offline operation never sacrificed for speed.
5. No "fixed" claims until on-device M02s verification; green CI is necessary, never sufficient.
6. r8 off; provisional signing key; `third_party/llama.cpp` stays a gitlink (the armv7 patch is applied, never committed into the submodule itself).

## The currently working startup fix (preserve, never reorder)

`ModelManagerViewModel.kt`: `deviceProfileLazy` is declared **before** `_settings` —
this is the proto9 root-cause fix for the 002 startup crash (Kotlin declaration-order NPE:
`currentSettings()` read a null `Lazy` delegate during `<init>`). `currentSettings()` falls back
to `nCtx = 2048`, `nThreads = 4` via `runCatching`. Phase 0 adds
`DeclarationOrderGuardTest` to pin this ordering in CI.

## Phase order (from SHOSTA_AI_MASTER_ENGINEERING_PLAN_004)

0. Baseline + regression test (this file)
1. TTFT + KV-cache instrumentation & diagnosis (no optimization yet)
2. Durable transcript archive (Layer A) + task/artifact state (Layer D)
3. Prompt assembler + safe compaction (Layer C) — remove destructive fallback
4. Resumable long output / Continue path
5. Math rendering (`$2$`, `\frac`, display math, …) — **implemented on this branch**
6. Copy buttons (reproduce first, fix, Compose UI tests with fake clipboard)
7. Performance optimization — only measured, honest M02s A/B
8. Release candidate + full evidence package

## CI status of this branch (updated 2026-12-14)

Phases 0–4: CI green at run `49271311473` (f21a18d, 6/6).
Phase 5 (math) and phase 6 (copy instrumentation) were pushed afterwards and carry their
own runs (see `gh run list`). Device-level M02s verification remains open for every
phase (no “fixed” claims without it).

## Known pre-existing defects confirmed at 2e96a2e (to be fixed in their phases)

- **§1.2 destructive trim** — `shosta_engine.cpp` `do_start_turn`: on context overflow the native layer clears the whole KV cache and keeps only the latest user message (`OK_TRIMMED`). Violates Layers A/B/C. → Phase 3/4.
- **§1.3 TTFT misreported** — `t_turn_start_us_` is set *after* chat-template application, tokenization and the first prefill slice, so native `first_token_ms` excludes template/tokenize time. Plan requires send→first-visible-char TTFT. → Phase 1.
- **§1.4 math `$2$`** — paired `$...$` only converted when the body matches `MATH_INDICATORS`; `$2$` renders literally. → Phase 5 (fixed on this branch: heuristic math-body detection + `\(...\)`, `\[...\]`, `$$...$$` display math; CI wired in the fast gate).
- **Copy buttons "later ones fail"** — root cause still NOT identified on device; Phase 6 landed instrumentation + fail-visible feedback + the M02s reproduction protocol (docs/plan-004-phase6-copy.md); no root-cause fix claimed. → Phase 6 (instrumented).
- **No KV-reuse proof** — `llama_memory_seq_rm` prefix path exists (`common_prefix_len`), but there are no token-count/prefix-invariant logs asserting reuse vs full re-prefill. → Phase 1.
- **State layers absent** — no Room/SQLite transcript archive; no working memory; no artifact state; DataStore unsuitable for growing messages. → Phases 2–4.
