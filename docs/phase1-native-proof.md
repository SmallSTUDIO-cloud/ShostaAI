# Phase 1 — Native inference compatibility proof (armeabi-v7a + arm64-v8a)

**Status: COMPLETE (compile + link proof, both ABIs).**
Date: 2026-12-03. This document is the record required by the product spec
*before* the full app: prove the chosen llama.cpp revision builds for
**armeabi-v7a** and **arm64-v8a**, with the exact model's architecture
(`qwen35`) supported, before investing in the app.

## What was proven

| Item | Result |
|---|---|
| llama.cpp revision | `d4adfb478e8f217a971686ed37a8cedd7c9cc7dd` (pinned submodule) |
| `qwen35` support | Yes — `src/models/qwen35.cpp` present at this revision |
| ARMv7 build (32-bit) | **PASS** — `ninja llama llama-common` → 148/148, exit 0 |
| ARM64 build | **PASS** — `ninja llama llama-common` → 148/148, exit 0 |
| ARMv7 ELF check | `libllama.so.1.1.0`, `libggml-cpu.so.1.1.1`, … → `e_machine 0x28` (EM_ARM), ELFCLASS32 |
| ARM64 ELF check | `libllama.so.1.1.0`, `libllama-common.so.1.1.0`, `libggml-cpu.so.1.1.1`, `libggml-base.so.1.1.1` → `e_machine 0xb7` (EM_AARCH64), ELFCLASS64 |
| Engine translation units | `shosta_engine.cpp`, `shosta_jni.cpp` compile clean (`-Wall -Wextra`) for **both** ABIs against the pinned headers |

Library sizes (proof builds):

| Library | armeabi-v7a | arm64-v8a |
|---|---|---|
| libllama.so | 46,278,204 B | 52,519,200 B |
| libllama-common.so | 71,639,860 B | 84,269,864 B |
| libggml-cpu.so | 6,393,636 B | 6,474,480 B |
| libggml-base.so | 7,820,176 B | 8,289,904 B |

## The ARMv7 blocker and its fix

Upstream llama.cpp contains **zero** `armv7` references in its build files; the
official Android example ships only `arm64-v8a`/`x86_64`. There is no
architectural barrier — one source file blocked 32-bit builds:

`ggml/src/ggml-cpu/llamafile/sgemm.cpp` used the fp16 *vector* intrinsics
`vld1q_f16` / `vld1_f16` guarded only by `__ARM_NEON`. Compiling for
`arm-linux-musleabihf` (proxy for ARMv7+NEON hardware such as the Cortex-A53)
yields `__ARM_ARCH 7`, `__ARM_NEON 1`, `__ARM_FP16_FORMAT_IEEE 1` — but **not**
`__ARM_FEATURE_FP16_VECTOR_ARITHMETIC` (that needs e.g. `-mfpu=neon-fp16`,
which is not standard across ARMv7 NEON devices). Result:

```
sgemm.cpp:311: error: 'vld1q_f16' was not declared in this scope
sgemm.cpp:314: error: 'vld1_f16' was not declared in this scope
```

**Fix:** upstream PR [ggml-org/llama.cpp#25119](https://github.com/ggml-org/llama.cpp/pull/25119)
(open, unmerged at the pinned revision; references issue #11636), vendored as
`patches/llama.cpp/0001-armv7a-neon-fp16-guard.patch`. It guards the fp16
vector loads behind `__ARM_FEATURE_FP16_VECTOR_ARITHMETIC` / `__aarch64__` and
adds a portable `GGML_CPU_FP16_TO_FP32` scalar fallback. Applied with plain
`git apply` (script: `scripts/apply-patches.sh`, idempotent). No other source
change was needed; **no model substitution, no backend substitution, no faked
32-bit compatibility**.

## Exact build invocation (reproducible)

The sandbox has no Android NDK, so the proof used the **zig** toolchain
(`ziglang` 0.17.1 from PyPI) with musl targets — an independent compiler
proving source-level ISA compatibility. The shipping app builds the same
sources with NDK r29 clang for both ABIs (`abiFilters += armeabi-v7a,
arm64-v8a`), which CI verifies end-to-end.

```bash
# one-time
python3 -m venv venv && venv/bin/pip install ziglang==0.17.1 cmake==4.5.1 ninja==1.13.2
git clone --depth 1 https://github.com/ggml-org/llama.cpp   # then checkout d4adfb4
bash scripts/apply-patches.sh                                # or: git apply patches/...

# ARMv7 (32-bit)
cmake -G Ninja -S . -B build-armv7 \
  -DCMAKE_TOOLCHAIN_FILE=<armv7-musl-toolchain.cmake> \
  -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=ON \
  -DGGML_NATIVE=OFF -DGGML_OPENMP=OFF -DGGML_CPU_ALL_VARIANTS=OFF \
  -DLLAMA_BUILD_TESTS=OFF -DLLAMA_BUILD_EXAMPLES=OFF -DLLAMA_BUILD_TOOLS=OFF \
  -DLLAMA_BUILD_COMMON=ON -DLLAMA_CURL=OFF
ninja -C build-armv7 -j2 llama llama-common        # 148/148, exit 0

# ARM64 — identical with the aarch64 toolchain file
ninja -C build-aarch64 -j2 llama llama-common      # 148/148, exit 0
```

Toolchain files (zig wrappers + CMake): `arm-linux-musleabihf` for ARMv7,
`aarch64-linux-musl` for ARM64. CI automates exactly this in
`scripts/native-proof/build-and-verify.sh` (job `native-proof`), including the
ELF `e_machine` verification (`scripts/native-proof/check_elf.py`).

## Engine/JNI layer compile proof

`app/src/main/cpp/shosta_engine.cpp` and `shosta_jni.cpp` were compiled
(`-std=c++17 -Wall -Wextra -Wno-unused-parameter`) against the pinned headers
for both `arm-linux-musleabihf` and `aarch64-linux-musl`: **exit 0** for all
four combinations (two benign jinja `utils.h` constant-conversion warnings).
The full static link into `libshosta_ai.so` happens in the Gradle/NDK build
(CI job `app`).

## What this proof does NOT cover (honest scope)

- **Runtime execution on ARM hardware.** The sandbox has no ARM device and no
  QEMU user-mode (no root to install it). Loading Qwen3.5-2B and generating on
  the Galaxy M02s (ARMv7 path) and an ARM64 device/emulator is **phase 7** and
  is tracked by the 14-point acceptance list in the README. Nothing here
  claims a runtime result that was not measured.
- The zig/musl proof builds are not Android binaries; the NDK build in CI
  produces the shipped `libshosta_ai.so` per ABI (verified via
  `scripts/verify-apk-ab.py`).

## Shipping build status (NDK, CI-verified 2026-12-03)

The zig proofs above establish source-level ISA compatibility. The **shipping**
build goes through the Android NDK and is verified by CI on every push
(`.github/workflows/android.yml`):

- `:app:buildCMakeDebug[armeabi-v7a]`, `[arm64-v8a]` and the Release variants
  compile the pinned llama.cpp **statically** (BUILD_SHARED_LIBS=OFF) and link
  it together with `shosta_engine.cpp` / `shosta_jni.cpp` into a single
  `libshosta_ai.so` per ABI (CMake 3.31.6, NDK 29.0.13113456).
- `scripts/verify-apk-ab.py` (CI step) opens the built universal APK and
  confirms `lib/armeabi-v7a/libshosta_ai.so` has ELF `e_machine 0x28` and
  `lib/arm64-v8a/libshosta_ai.so` has `e_machine 0xb7`.
- Unit tests (model-spec guard) pass.

One real-NDK gotcha recorded here for future JNI work: the NDK's C++
`JavaVM::AttachCurrentThread` takes `JNIEnv**` while `JavaVM::GetEnv` takes
`void**` — a hand-written `jni.h` stub that "normalizes" both to `void**`
compiles locally but fails against the real header.

## Follow-ups recorded from this phase

1. Upstream PR #25119 is still open — re-validate or drop the vendored patch
   after any submodule bump (`scripts/apply-patches.sh` fails loudly if the
   patch no longer applies).
2. Phase 7 levers if ARMv7 speed is insufficient: `-DGGML_LLAMAFILE=OFF`, or
   `-DGGML_CPU_ALL_VARIANTS=ON -DGGML_BACKEND_DL=ON` (arm64 runtime dispatch),
   thread-count tuning (settings already exposes 1–4).
3. On-device: record load time, peak RSS, first-token latency, tokens/s at
   n_ctx=1024 vs 2048, and sustained-generation thermals.