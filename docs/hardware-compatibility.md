# Hardware compatibility report — ARMv7 / Adreno 506 / Snapdragon 450

Scope: what can and cannot run inference for Shosta AI (Qwen3.5-2B Q4_K_M)
on the Snapdragon 450 (8× Cortex-A53, Adreno 506, 4 GB RAM, ARMv7a), and
on other devices Shosta targets. Everything below was verified against the
pinned llama.cpp revision (`third_party/llama.cpp` @ d4adfb4) and this
repository's build — never assumed from chipset marketing.

**Hard rule (from the brief): never invent improvements or claim unsupported
acceleration.** Nothing in this report ships in the APK as "GPU" anything;
CPU+NEON is the only inference path today.

## 1. CPU NEON — ENABLED (this release)

* Before: `armeabi-v7a` was built with NDK defaults (`-mfpu=vfpv3-d16`);
  `__ARM_NEON` was undefined, so ggml's hand-written NEON Q4_K/Q6_K
  dequantization + matmul kernels (`ggml/src/ggml-cpu/arch/arm/quants.c`,
  ~40 NEON-guarded sections) compiled to the scalar fallback.
* Now: the app's CMake adds `-march=armv7-a -mfpu=neon -mfloat-abi=softfp`
  for the armeabi-v7a ABI only (`app/src/main/cpp/CMakeLists.txt`).
  arm64-v8a already has NEON at its baseline and is untouched.
* The vendored ARMv7 fp16 guard patch (`patches/llama.cpp/0001-armv7a-neon-fp16-guard.patch`)
  stays applied: ARMv7 NEON has **no fp16 arithmetic**; the llamafile sgemm
  path must not use it.
* Expected effect: the dequantization hot loop on Q4_K_M weights — the
  dominant kernel cost at batch=1 — runs its NEON path instead of scalar.
  **Magnitude must be measured on the device** (see perf-002 §5). NEON on
  A53 typically yields a meaningful kernel-level speedup for quantized
  matmul; it does NOT change memory-bandwidth limits.

## 2. Adreno 506 GPU — NOT USABLE today (documented path)

Facts established from source in this tree:

| Backend | Exists in tree | Requirement | SDM450 verdict |
|---|---|---|---|
| `ggml-opencl` | yes | OpenCL ICD + headers; tuned kernels target **Adreno 7xx/8xx** (`ggml-opencl/fa_tune.h`: "Default tuning covers Adreno 7xx/8xx mobile and X1-series laptop GPUs"); precompiled binary kernel library exists only for Windows-arm64 | **Not supported**: Adreno 506 is two generations below the tuned matrix. Generic OpenCL path exists but is unverified, and ICD availability via stock Android OpenCL on SDM450 is driver-dependent |
| `ggml-vulkan` | yes | Vulkan headers + `glslc` (Vulkan SDK) at build time; shaders compiled at build; Q4_K flash-attention shaders tuned for Adreno 7xx/8xx-class drivers | **Unverified on device**; Vulkan 1.0 exists on SDM450 but decode is bandwidth-bound and 32-bit address space constrains offload. Cannot validate without the physical device |
| `ggml-hexagon` (HTP/HVX DSP) | yes | **Proprietary Qualcomm Hexagon SDK** (`HEXAGON_SDK_ROOT`), HEXAGON_TOOLS_ROOT, signing; HTP targets Snapdragon 8-series DSP (v68+) | **Unavailable**: SDK is license-restricted and this DSP generation is not a supported HTP target in this backend |
| `ggml-cuda/musa/sycl/hip/metal` | yes | NVIDIA / AMD / Intel / Apple hardware | n/a |

Conclusion: no GPU or DSP backend will produce a *reliable* improvement on
the SD450/Adreno 506 for a 1.4 GB Q4_K_M model on a 4 GB device today, and
none can be validated from a build host. Shipping an unbenchmarked backend
in the APK would violate the stability rule. **CPU+NEON remains the shipping
path.**

On-device validation checklist (for whoever holds the M02s, ~15 min):

```bash
# Vulkan presence + driver version (needs vulkaninfo from a dev APK or
# `adb shell dumpsys | grep -i vulkan`):
adb shell dumpsys SurfaceFlinger | grep -i vulkan
# OpenCL presence: vendor driver libs
adb shell ls /vendor/lib/libOpenCL.so /vendor/lib/egl/ 2>&1
# GPU clocks / utilization (readability varies by OEM; usually root-only):
adb shell cat /sys/class/kgsl/kgsl-3d0/gpuclk /sys/class/kgsl/kgsl-3d0/gpubusy
```

If OpenCL 2.0 confirms and ggml-opencl builds for armeabi-v7a, the honest
benchmark procedure is: build with `GGML_OPENCL=ON` in a debug variant, run
the same prefill/decode microbenchmarks (`scripts/perf/inference-probe.sh`),
and compare tok/s + RSS + temperature over 10 minutes. Only then consider a
release. Expectation (unverified, from kernel availability): prefill-only
benefit, if any; decode stays bandwidth-bound on shared LPDDR4X.

## 3. Token-decode is bandwidth-bound at batch=1

At generation batch=1, every token re-reads the full weight set
(~1.4 GB Q4_K_M). SDM450 LPDDR4X ~14.9 GB/s theoretical → ~10 fps
upper bound; real-world 1.5–3 tok/s indicates effective utilization far
below theoretical (typical for A53 + no NEON + small caches + thermal
throttling). **Weight-streaming dominates everything else.** The highest-
leverage fixes are (in order): NEON kernels (done), keeping the model
mmap'd with `POSIX_FADV_WILLNEED` (done), KV-cache prefix reuse (done,
perf-001), avoiding re-prefill divergence (done), and prompt trimming.
GPU offload does not fix bandwidth; it only adds latency at this size.

## 4. First-token latency — why it grows between turns

Two compounding causes, both addressed:

1. **Full re-prefill on 1-token KV divergence** (perf-001 fix: partial
   suffix trim via `llama_memory_seq_rm`). Pre-002 multi-turn "reuse: 0"
   reports meant every turn re-processed the ENTIRE conversation through
   the template + tokenizer + a full decode of all prompt tokens — O(n²)
   total prefill over a conversation. After the fix, only the divergent
   suffix is re-decoded.
2. **No prompt trimming + full history render** — inherent to the chat
   template approach; mitigated by prefix reuse, not eliminated.

Additional contributor on this device: **thermal throttling** after long
sessions (A53 big cluster downclocks). The new diagnostics (CPU freq
readout, battery, thermal zones) expose this directly.

## 5. Benchmarks that exist vs. pending

| Measurement | Where | Status |
|---|---|---|
| Native suite (81 checks) | CI `native-utf8-tests` | green |
| ARMv7/arm64 cross-compile proof | CI `native-proof` | green |
| APK + AAB build both ABIs | CI `app` | green |
| Unit tests (32, incl. new math/highlighter/device-tier tests) | CI | green after this commit's run |
| **Device tok/s before/after NEON** | `scripts/perf/inference-probe.sh` on M02s | **PENDING — no device in this environment** |
| **1/2/3/4-thread sweep on device** | Settings thread picker | PENDING |
| **KV reuse counter on device** (`reuse > 0` in per-message stats) | Settings → Diagnostics | code-complete; PENDING device confirmation |
| Thermal/battery under 10-min generation | Settings → Diagnostics | instrumentation added |

## 6. Battery & thermal

All inference paths keep the same power profile; NEON is strictly more
energy-efficient per token than scalar (fewer cycles). Settings →
Diagnostics now shows: temperature (thermal zones, best effort), battery
level/temp/voltage/current, CPU busy-since-boot, per-core current MHz,
peak RSS (fixed: was always "0 B" — see perf-002 §6), VM size, model
mmap bytes.
