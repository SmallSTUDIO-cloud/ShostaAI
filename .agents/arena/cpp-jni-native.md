# C++ / JNI / native inference module

Scope: `app/src/main/cpp/**` (`shosta_engine.cpp` 876 lines, `shosta_jni.cpp`, `shosta_engine.h`, `utf8_stream.h`, `CMakeLists.txt`) and the vendored submodule `third_party/llama.cpp` (pinned, patched via `scripts/apply-patches.sh` — includes the vendored ARMv7 fp16 guard patch `patches/llama.cpp/0001-armv7a-neon-fp16-guard.patch`).

## Verified facts

- llama.cpp is a **git submodule**; CI checks it out recursively and applies patches before building. Never commit changes under `third_party/llama.cpp` — patches live in `patches/`.
- NDK: `29.0.13113456` (`app/build.gradle.kts`); CMake: pinned in CI (`cmake;3.31.6`). Build type `GGML_NATIVE=OFF`, `GGML_OPENMP=OFF`, `n_gpu_layers=0` (CPU-only; `GGML_CPU_ALL_VARIANTS=OFF`) — see `docs/performance-investigation-001.md` header.
- ARMv7 NEON is forced via `-march=armv7-a -mfpu=neon -mfloat-abi=softfp` for the `armeabi-v7a` ABI only; arm64-v8a untouched (`docs/hardware-compatibility.md`).
- Native UTF-8 streaming layer: `utf8_stream.h` — host-tested by `tests/native/utf8_stream_test.cpp`; run via `bash scripts/run-native-tests.sh` (no Android toolchain needed; CI runs the same).
- Engine logs tagged `KVTRACE` carry the KV diagnostics:
  `kv-turn-start` (rendered_tokens, new_tokens, reuse, kv_pos, template_ms, tokenize_ms) ·
  `kv-diverge` / `kv-trim-suffix` / **`kv-trim-refused` (fallback=full-clear)** ·
  `kv-reset` (reason) · `turn-end` · `context-overflow` (no silent trim) ·
  `prefill done: new=… reuse=… kv_pos=…`
- `stats_` fields (`template_ms`, `tokenize_ms`, `kv_positions`, `reused_tokens`, `kv_epoch`) back the Settings → Diagnostics export (`ModelManagerViewModel.kt`).
- `common_prefix_len(a, b)` (line ~89) computes the token-exact shared prefix that the incremental KV path reuses; `llama_memory_seq_rm(mem_, 0, k, -1)` performs the turn-start suffix trim (~lines 425-460).

## Hard constraints

- **Do not modify the KV-reuse/trim path without measured device evidence** (see `native-inference-performance.md`). It is the mechanism that makes multi-turn fast; the 0.2.1 release notes explain why full-clears happen (`prompt_compaction`).
- CMake changes in `app/src/main/cpp/CMakeLists.txt` for the ARMv7 flag block only via a documented PR with CI native proofs green on **both** `armv7` and `aarch64`.
- No new native dependencies; no OpenCL/Vulkan/Hexagon experiments (none are usable on the SD450 target — `docs/hardware-compatibility.md` §2).
- Do not unload/reset KV outside the existing seams (`clearContext(reason)` in `LlamaEngine.kt`; native KV reset RPC in the engine). Any new reset reason must be attributable in `KVTRACE kv-reset`.

## JNI boundary rules (recommendations; adapted from ECC `cpp-coding-standards`)

- No C++ exceptions cross the JNI boundary; convert to `ShostaEngineException` via the existing error-translation seam in `shosta_jni.cpp`.
- Release JNI local references in loops; prefer smart pointers (`unique_ptr`/`move`) over manual `new/delete`.
- One `jclass`/`jmethodID` lookup pattern consistent with `shosta_jni.cpp`; never call back into Java while holding a lock the Java side needs (engine mutex ordering).
- Host objects: `GlobalRef` only for singletons (e.g. engine instance), cleared on `unload`.
- Thread discipline: all native calls under `LlamaEngine`'s mutex on `Dispatchers.IO`; never from Compose/main.
- Logging: `SHOSTA_LOG*` (mapped to Logcat); no `std::cout`, no file dumps of user text.

## Local verification

1. `bash scripts/run-native-tests.sh` — UTF-8 host tests (fast, mandatory for any `utf8_stream` edit).
2. Tagged log capture: look for `KVTRACE kv-turn-start … reuse=N kv_pos=M` after a multi-turn session; `reuse=0` + `rePrefill=1` after an explicit compaction is *expected*, not a bug.
3. Cross-build & ELF check: `bash scripts/native-proof/build-and-verify.sh <arch> 3` (arch ∈ armv7|aarch64) — CI runs this; local run optional but valuable before PRs touching native build files.
4. End-to-end proof requires the device — no host substitute exists.

## Provenance

Adapted from ECC 2.2.3 (MIT © Affaan Mustafa): `cpp-coding-standards`, `cpp-testing`. llama.cpp-version specifics and ABI constraints were taken from this repo's docs and CI rather than from ECC.
