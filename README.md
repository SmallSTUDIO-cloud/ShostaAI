# Shosta AI — Experimental Prototype 001

A native Android app that runs a real GGUF large language model **fully
on-device, offline**. No cloud, no accounts, no mock responses: every token
is produced by llama.cpp/GGML on the phone's CPU.

> **Status:** Phase 1 (native inference compatibility proof) **complete** for
> both required ABIs — see [docs/phase1-native-proof.md](docs/phase1-native-proof.md).
> App phases 2–6 (skeleton, storage, downloader, loading, chat UI) are
> implemented and **CI-green** (2026-12-03, run
> [#47157758759](https://github.com/SmallSTUDIO-cloud/ShostaAI/actions/runs/47157758759)):
> model-spec verification, ARMv7+ARM64 cross-build proofs, Kotlin compile
> check, unit tests, and the universal APK/AAB build with embedded-ELF ABI
> verification all pass. Phase 7 (runtime device testing on the Galaxy M02s
> and an ARM64 device) is the remaining validation step.

## Verified toolchain matrix (CI-proven)

| Component | Version | Why |
|---|---|---|
| Gradle | 8.14.3 | proven with AGP 8.13.2 (upstream llama.cpp example) |
| AGP | 8.13.2 | last 8.x line; tested to compileSdk 36 |
| Kotlin | 2.3.0 | ≥ 2.1.20 floor of Compose 1.11+ |
| compileSdk / targetSdk | 36 | AGP 8.x maximum; API 37 needs AGP 9 |
| minSdk | 26 | Android 8.0 — covers the Galaxy M02s (API 31) with margin |
| NDK | 29.0.13113456 | builds **both** armeabi-v7a and arm64-v8a |
| CMake | 3.31.6 | version proven with AGP 8.13.2 upstream |
| Compose BOM | 2026.06.01 | Compose 1.11.4 / Material3 1.4.0 — newest BOM whose AAR metadata (minCompileSdk 35, minAGP 8.6.0) builds on AGP 8.x. Compose 1.12 (BOM 2026.08.00+) declares minCompileSdk 37 + minAGP 9.1.0 and fails `checkDebugAarMetadata` here. |
| llama.cpp | `d4adfb4` (submodule) | + vendored ARMv7 fp16 patch |

## The model (exact, non-negotiable)

| Property | Value |
|---|---|
| Model | Shosta AI brain (text-only, on-device) |
| Quantization | **Q4_K_M** (GGUF) |
| Source | downloaded once from Hugging Face, SHA-256-verified before use |
| Size | 1,312,164,352 bytes (~1.31 GB) |
| SHA-256 | `9a3d0aa6c920f096441139b6a254542da855223fdad06855ea00c6c087fd713d` |
| Display name | `Shosta AI` |
| On-disk name | `ShostaAI.gguf` (renamed from the downloaded file) |

Technical provenance for the brain (verification-only, not user-visible): the
weights are the `gguf/Qwen3.5-2B-GGUF` Q4_K_M GGUF on Hugging Face, file
`qwen3.5-2b-Q4_K_M.gguf` (license: Apache-2.0). Users never see this name; the
file is saved, shown and re-registered as `ShostaAI.gguf`.

The constants live in exactly one place —
[`app/src/main/java/ai/shosta/app/ModelConfig.kt`](app/src/main/java/ai/shosta/app/ModelConfig.kt) —
and are guarded three ways:

1. `scripts/verify-model-spec.sh` cross-checks them against the live HF API (CI job `model-spec`).
2. `app/src/test/java/ai/shosta/app/ModelConfigTest.kt` fails the build on any drift (unit tests).
3. The downloader only registers the model **after** the SHA-256 of the downloaded
   file matches; a mismatch is a hard error, never a silent fallback.

The separate vision projector file (`mmproj-qwen3.5-2b-F16.gguf`, ~668 MB) is
**never** downloaded — Shosta AI is text-only.

## Target hardware

Primary test device: **Samsung Galaxy M02s (SM-M025F)** — Snapdragon 450,
8× Cortex-A53, 4 GB RAM (~1.7 GB available when measured), Android 12 / API 31,
ABIs `armeabi-v7a` + `arm64-v8a`. No RAM values are hardcoded anywhere; the
default context is an adaptive allocation (6144 on 4 GB devices, 12288 on ~6 GB,
up to 32768 on 8 GB+) chosen at model load to be
validated by measurement on-device (phase 7), and the settings screen exposes
live native-memory readouts.

## Architecture

```
┌─────────────────────────────── Kotlin / Jetpack Compose ───────────────────────────────┐
│  MainActivity (SAF folder + file pickers)                                              │
│    └─ MainScreen ── StatusStrip · ChatArea(bubbles) · InputBar · DownloadSheet          │
│         SettingsSheet · ModelSetupDialog · LoadingOverlay · ErrorDialog                 │
│                                                                                        │
│  ModelManagerViewModel            ChatViewModel                                        │
│    discovery / download /           conversation state, streaming UI,                  │
│    SHA-256 verify / register /      stop, clear                                        │
│    load lifecycle                                                             │         │
│         │                            │                                             │    │
│         └──────────┬─────────────────┘                                             │    │
│                    ▼                                                               │    │
│              LlamaEngine (Kotlin facade, mutex-serialized, IO dispatcher)           │    │
│                    │ JNI                                                            │    │
│  ModelRepository (SAF tree URIs, persisted permissions, registration prefs)         │    │
│  ModelDownloader (resumable HTTP Range, .part file, retry/backoff, pause/cancel)    │    │
└────────────────────┼────────────────────────────────────────────────────────────────┘    │
                     ▼  nativeCreate/LoadModel(fd)/StartTurn/GenerateNext/Abort/...
┌────────────────────────────── native (C++, CMake, NDK) ────────────────────────────────┐
│  libshosta_ai.so  =  shosta_jni.cpp + shosta_engine.cpp                               │
│                       statically linked with:                                         │
│                       libllama.a · libllama-common.a · libggml*.a                    │
│                       (pinned llama.cpp @ d4adfb4 + ARMv7 fp16 patch)                │
│                                                                                        │
│  Model load:  SAF document → ParcelFileDescriptor → dup() in native → mmap            │
│               (fd kept alive for the whole mapped lifetime; no private copy)          │
│  Inference:   llama_process() ENCODE/DECODE with llama_batch_ext, sampler chain       │
│               (top-k/top-p/temp), ggml abort callback for Stop, common chat templates │
└────────────────────────────────────────────────────────────────────────────────────────┘
```

Key design decisions:

- **One native library per ABI.** llama.cpp and GGML are built *static*
  (`BUILD_SHARED_LIBS=OFF`) and linked into `libshosta_ai.so`, so the APK ships
  exactly one `.so` per ABI and there are no `dlopen`/SONAME issues on Android 12.
- **Both ABIs always packaged** (`abiFilters += armeabi-v7a, arm64-v8a`). Android
  picks the right library automatically; there is no manual architecture choice,
  and no assumption that the CPU ISA equals the installed Android ABI.
  `app/src/main/cpp/CMakeLists.txt` hard-fails on any other ABI.
- **fd-based loading, no duplication.** The model is opened through SAF, the
  file descriptor is `dup()`ed inside the engine and memory-mapped from it; the
  descriptor stays alive during inference. Nothing is ever copied into
  app-private storage. (The native engine verifies GGUF magic/alignment and
  reports precise errors otherwise.)
- **Storage Access Framework** for everything user-visible: the user picks a
  folder (e.g. `Download/ShostaAI/Models`), the app persists the tree URI +
  permissions, and the model file survives uninstall. A fresh install offers
  "Find Existing AI Brain" to re-register a surviving file instead of
  re-downloading.
- **Downloads are resumable and honest.** Partial data goes to
  `ShostaAI.gguf.part`; HTTP `Range` resumes; transient network errors
  retry with exponential backoff (5 attempts); pause keeps the partial file,
  cancel deletes it; free-space is checked before starting; the file is only
  renamed to its final name and registered **after** SHA-256 verification
  passes. A failed re-download never deletes a valid registered model.
- **Stop generation is real**: `abort()` sets a native atomic; the ggml abort
  callback interrupts an in-flight `llama_process()` call; the partial answer
  is kept and labeled.
- **Privacy:** `INTERNET` is used solely to download the model file (and to
  detect Wi-Fi for the setup-dialog recommendation). After installation, chat
  works in airplane mode. No analytics, no tracking SDKs, no accounts.

## Repository layout

```
app/src/main/cpp/            JNI bridge + native engine (shosta_jni.cpp, shosta_engine.cpp, CMakeLists.txt)
app/src/main/java/ai/shosta/app/
    ModelConfig.kt           the pinned model spec (single source of truth)
    MainActivity.kt          SAF pickers + Compose entry point
    engine/LlamaEngine.kt    Kotlin facade over JNI (mutex, IO dispatcher)
    storage/ModelRepository.kt  SAF tree/model registration, SHA-256, free space
    download/ModelDownloader.kt resumable downloader + state machine
    chat/                    ChatMessage/Role + ChatViewModel (streaming turns)
    viewmodel/               ModelManagerViewModel (6 model states) + AppState
    ui/                      MainScreen, ChatScreen, DownloadSheet, SettingsSheet, Dialogs, theme
app/src/test/                ModelConfigTest (spec guard)
patches/llama.cpp/           vendored upstream patches (see below)
scripts/
    apply-patches.sh         idempotent patch application to the submodule
    verify-model-spec.sh     ModelConfig vs live HF API (+ optional local file hash)
    native-proof/            CI-automated phase-1 cross-build proof (zig toolchain)
    verify-apk-ab.py         checks a built APK contains both ABIs' correct ELFs
third_party/llama.cpp        pinned submodule @ d4adfb478e8f217a971686ed37a8cedd7c9cc7dd
docs/                        phase-1 proof record
.github/workflows/android.yml  CI: spec check → native proof → APK/AAB build
```

## The ARMv7 patch (why it exists)

Upstream llama.cpp has **zero** `armv7` references in its build files, and its
official Android example ships `arm64-v8a`/`x86_64` only. The blocker for
32-bit ARM was not architectural support but one file:
`ggml/src/ggml-cpu/llamafile/sgemm.cpp` used fp16 *vector* intrinsics
(`vld1q_f16`, `vld1_f16`) under a plain `__ARM_NEON` guard. ARMv7 hardware with
NEON (e.g. Cortex-A53) does not necessarily have fp16 *arithmetic*
(`__ARM_FEATURE_FP16_VECTOR_ARITHMETIC`), so the compile fails with
`'vld1q_f16' undeclared`.

`patches/llama.cpp/0001-armv7a-neon-fp16-guard.patch` (upstream PR
[ggml-org/llama.cpp#25119](https://github.com/ggml-org/llama.cpp/pull/25119),
open/unmerged at the pinned revision) guards those intrinsics and adds a
portable scalar-conversion fallback. Apply with `bash scripts/apply-patches.sh`
(idempotent; CI does this automatically). **Re-check this patch after any
submodule bump and ideally upstream it.**

## Building

### Prerequisites

- JDK 17
- Android SDK (platform 36) + NDK **29.0.13113456** (AGP downloads it
  automatically when `ANDROID_HOME` is set and licenses are accepted)
- Git submodule checkout: `git submodule update --init --recursive`
- `bash scripts/apply-patches.sh`

### Build

```bash
./gradlew assembleDebug          # universal debug APK (both ABIs)
./gradlew assembleRelease        # release APK (debug-signed for sideloading)
./gradlew bundleRelease          # AAB for future Play distribution
./gradlew test                   # unit tests (model-spec guard)
bash scripts/verify-model-spec.sh   # cross-check spec vs live HF API
```

Artifacts: `app/build/outputs/apk/...` and `app/build/outputs/bundle/...`.
CI (`.github/workflows/android.yml`) produces the same artifacts plus the
native cross-build proof and uploads everything; `scripts/verify-apk-ab.py`
asserts the APK contains `lib/armeabi-v7a/libshosta_ai.so` (ELF `e_machine
0x28`) **and** `lib/arm64-v8a/libshosta_ai.so` (ELF `e_machine 0xb7`).

### Install on the test device

```bash
adb install -r app/build/outputs/apk/release/app-release.apk
```

## First launch & model acquisition

1. Status strip shows **Brain not installed**; the setup dialog opens
   automatically: *"Your AI brain is not installed yet."* with model name,
   quantization, ~1.31 GB size, available storage, and a Wi-Fi recommendation.
   Buttons: **Download AI Brain** / **Not Now** (+ *Find Existing AI Brain*).
2. **Download AI Brain** → system folder picker (SAF). Recommended target:
   `Download/ShostaAI/Models`. The tree URI + permissions are persisted.
3. Progress sheet: percent, MB down/total, speed, ETA, **Pause / Resume /
   Cancel / Retry**. Partial file `.part`; resumes after interruption; never
   presented as usable while incomplete.
4. **Verifying model** → SHA-256 over ~1.3 GB (up to a minute on budget
   hardware). Mismatch ⇒ hard error, file rejected, nothing registered.
5. File renamed to `ShostaAI.gguf`, registered, then **Loading brain**
   → native load via the persisted fd + mmap. Only then **Ready ·
   Shosta AI**. A load failure shows **Model error** and *never*
   claims Ready.
6. Reinstall/uninstall: the model stays in shared storage. Fresh install
   detects the lost permission and offers **Find Existing AI Brain** (system
   document picker) to validate + reuse the surviving file — no re-download.

## Memory strategy (measured, not promised)

- Default context is **adaptive**: 6144 tokens on 4 GB devices, 12288 on ~6 GB,
  up to 32768 (your pick) on 8 GB+. The allocation happens once at model load
  with a free-RAM fallback chain — the app never claims a context it cannot
  back with memory. Settings shows live RSS/peak/KV figures and the current
  free-RAM headroom, so choices are made against measurements on the actual
  device, not promises.
- **Auto-optimize context is ON by default** (opt out in Settings): every
  20 s Shosta AI checks free RAM and stretches or tightens the *working*
  context — KV allocation itself never changes at runtime. Growth is capped by
  the allocation and by your ceiling slider; nothing shrinks mid-generation and
  the effective window never drops below 2048 tokens.
- The experimental **KV cache q8_0** switch (OFF by default) roughly halves KV
  memory; speed is unmeasured on this device class — A/B it yourself with the
  in-app readout before deciding.
- mmap-based loading keeps the resident set driven by the OS page cache; the
  engine reports RSS, VmHWM (peak), virtual size, mapped model size, free RAM,
  and the allocated context with its estimated KV size.
- Decode threads default to 4 (Cortex-A53 sweet spot); prefill (prompt
  processing) uses all cores the OS reports (capped at 8). Both are adjustable
  / measurable in settings.
- No fixed RAM requirement is asserted anywhere before phase-7 device testing.

## Testing

Automated in CI: model-spec verification, ARMv7+ARM64 cross-build ELF proof,
unit tests, universal-APK ABI verification, APK/AAB build.

Device acceptance tests (phase 7, on the Galaxy M02s and an ARM64 device or
emulator) — to be executed and recorded in `docs/`:

1. Installs on armeabi-v7a **and** arm64-v8a
2. Correct native library auto-loaded per ABI (no manual selection)
3. First-launch setup dialog appears with correct copy
4. Download completes with progress/speed/ETA; pause/resume works
5. SHA-256 success path registers the model
6. Real model load from shared storage (fd + mmap) succeeds
7. Real generation: streamed tokens, coherent multi-turn chat
8. Multiple messages maintain context; Stop aborts mid-generation
9. Airplane-mode inference works after install
10. Model survives uninstall
11. Fresh install reuses the existing model via "Find Existing AI Brain"
12. Failed download / insufficient storage handled gracefully (partial kept,
    valid model never deleted)
13. Load failure shows Model error — never falsely "Ready"
14. Metrics recorded: load time, peak RAM, first-token latency, tokens/s,
    sustained-generation temperature, crash logs

## Known limitations (prototype)

- CPU inference only (no Adreno/GPU assumptions, no OpenCL/Vulkan backends).
- Single model, single conversation; no vision/personalization/accounts
  (out of scope for prototype 001). Voice input/output (Bangla + English,
  on-device) landed in build 2.0 (Chunk 6) but is unverified on hardware —
  see `docs/adr/0009-offline-voice-implementation.md`.
- Release build is debug-signed for sideloading; use a real upload key before
  any store distribution.
- Model licensing: the underlying GGUF weights are downloaded by the user
  directly from Hugging Face; review the model's license terms before any
  redistribution.
- The development sandbox for this workspace has no JDK/Android SDK, so the
  app module was never compiled locally; CI is the compiler of record. As of
  run #47157758759 everything compiles, unit tests pass, and the packaged
  universal APK is verified to contain both ABIs' `libshosta_ai.so` with the
  correct ELF machine types. What has *not* happened yet: running the model on
  real ARM hardware (phase 7).

## License notes

llama.cpp/GGML: MIT (pinned submodule). App code: see repository. The model
weights are **not** part of this repository.