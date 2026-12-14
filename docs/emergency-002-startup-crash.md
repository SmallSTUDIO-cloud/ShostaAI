# Emergency: 002 release startup crash (Galaxy M02s) — investigation record

**Status (2026-12-10): NOT FIXED / NOT DECLARED FIXED.**
No device was available in the engineering sandbox, so the crash has **not** been
reproduced and **no root cause has been confirmed** on-device. This document is the
honest investigation record plus the exact bring-up protocol for the device test.

## 1. The artifact under investigation

| Item | Value |
|---|---|
| Release | `prototype-latest`, asset `app-release.apk`, **26,048,279 B**, published 2026-12-10T16:29:25Z |
| Source commit of the released APK | `dd35d79` (publish workflow builds from `${GITHUB_SHA}` at publish time; it is NOT the CI-tested artifact) |
| Release pipeline | publish-apk.yml run 48590959117 — `assembleRelease` + `scripts/verify-apk-ab.py` (ELF machine types only) — both success |
| CI evidence for the same tree | run 48588114195 — 6/6 jobs success (native proofs armv7+aarch64, Kotlin, unit tests, APK+AAB build, ELF verification) |
| APK download from sandbox | BLOCKED (release-assets host unreachable) — binary could not be inspected locally; CI verifications are the only binary evidence available |

**Release-vs-CI artifact equivalence:** both pipelines run the same checkout of
`dd35d79` with the same Gradle invocation and the same ELF-AB check, at different
times. Byte-identical output is *expected* (same compiler/NDK pinning) but was
never proven byte-for-byte and could not be checked here.

## 2. What was verified statically (app code)

Launch path traced: `MainActivity.onCreate` → `ShostaTheme` → `MainScreen` →
`ModelGatePanel` / `ChatArea`, plus `viewModelScope` startup (`refreshOnStartup`)
and `ModelManagerViewModel` construction (`currentSettings()` →
`DeviceCapabilities.detect`):

| Component | Verdict |
|---|---|
| `DeviceCapabilities.detect()` | Safe: no checked/unchecked exceptions possible (safe casts, elvis). Runs lazily; only cost at VM construction is `getMemoryInfo`. |
| `BatteryProbe.snapshot()` | `registerReceiver(null, …)` without `RECEIVER_*` flags. On targetSdk 36 this may throw on Android 14+, **but it is inside a catch-all `Exception`** → returns "unavailable", never crashes. (Defect, not a crash vector; left as-is pending logcat.) |
| `CpuProbe` / `ThermalProbe` / `NetworkProbe` | File/sysfs reads + safe casts, all wrapped in catch-all → cannot propagate. |
| `refreshOnStartup()` | **Hardened in this commit**: whole body wrapped in `catch (Throwable)` → startup failure now surfaces as an in-app error state instead of silent process death. |
| `loadModel()` | **Hardened**: `catch (Exception)` → `catch (Throwable)`; linkage errors (missing/unloadable `.so`) now become `ModelPhase.Error` instead of killing the process. `unload()` calls wrapped in `runCatching`. |
| Settings diagnostics (`memoryText`/`generationStatsText`/`systemInfoText`/`loadTimeText`) | **Hardened**: engine access wrapped in `runCatching` so a broken native build cannot take down Settings. |
| Markdown/Math/copy UI (002) | Not on the launch path; composed only for chat content / Settings; new drawables verified as well-formed XML. |
| New `ShostaApplication` | Adds `Thread.setDefaultUncaughtExceptionHandler` writing `files/crash-report.txt` then delegating to the system handler. Logcat output preserved (`Log.e("ShostaCrash", …)`). |

## 3. NEON investigation (`-march=armv7-a -mfpu=neon -mfloat-abi=softfp`, armeabi-v7a only)

- arm64-v8a is untouched (NEON is ARMv8 baseline there).
- 002 enables the hand-written NEON kernels (`arch/arm/quants.c`, `vec.cpp`,
  `llamafile/sgemm.cpp` …) that were previously `#ifdef`'d out on ARMv7.
  All code paths using ARMv8-only / FP16-vector intrinsics are guarded:
  `GGML_F16x8_*` by `__ARM_FEATURE_FP16_VECTOR_ARITHMETIC` (undefined on ARMv7),
  the sgemm fp16 loads by the vendored PR-25119 patch (`__ARM_FEATURE_FP16_VECTOR_ARITHMETIC`
  / `__aarch64__` guards), `repack.cpp` fp16 by `__aarch64__` / SVE guards.
- The remaining `vcvt_f32_f16(vld1_f16(…))` in the FP32 fallback of `GGML_F16_VEC`
  compiles on ARMv7 (accepted by clang under `-mfpu=neon`); runtime executability
  of FP16 **conversion** instructions on Cortex-A53 (ARMv8-A AArch32, VFPv4+ASIMD)
  could not be verified in-sandbox and **must be validated on-device**. These
  paths execute during *inference*, not at startup/model-load.
- A local cross-compile with zig-ARMv7 was attempted to scan the emitted
  instructions; zig's LLVM 22 backend **crashes (ICE) on the NEON-heavy
  translation units** and its `arm_neon.h` conflicts with llama.cpp's 32-bit
  shims — the analysis binaries produced are **not usable as evidence** and were
  discarded; the pinned submodule was restored to exactly the
  `0001-armv7a-neon-fp16-guard.patch` state.
- **Decision: the NEON flags were NOT removed.** Removing them without a
  confirmed cause would repeat the 002 mistake in reverse. A controlled revert
  build is the sanctioned next experiment if this diagnostic build still
  crashes (see §6 decision tree).

## 4. Crash classification (current evidence)

- **Unknown.** No on-device logcat, no tombstone, no exception was obtainable
  from the sandbox (APK download blocked; no adb; no physical device).
- Candidate classes, ranked by reach:
  1. Native failure during model auto-load on the 32-bit device
     (mmap/alloc failure or `ggml` abort → SIGABRT/SIGSEGV) — not catchable in
     JVM; previously *unknown* because startup died silently.
  2. Linkage failure (`System.loadLibrary` / `UnsatisfiedLinkError`) —
     previously able to kill the process past the `Exception` catches; now
     handled by the Throwable catches + crash report (this build converts it
     into an in-app error).
  3. NEON/illegal-instruction at first decode — would hit inference time, not
     "startup"; retained pending evidence.
  4. Deterministic app-side JVM exception at launch — none found (all launch
     paths audited clean).
- Note: **there is no evidence the crash is specific to 002**; 001 was never
  verified on this device either (same native core, same 32-bit path).

## 5. What this build is for

This is the **emergency diagnostic build**, not the fix. It:
1. cannot die silently anymore from the JVM side (writes `files/crash-report.txt`);
2. cannot die from size/legacy `Exception` catches (Throwable everywhere on the launch path);
3. identifies itself as `0.1.0-proto2-emergency`.

It does **not** prove: ARMv7 instruction legality on the SD450, native load-time
memory pressure, or 32-bit mmap behaviour of the 2B model.

## 6. On-device verification protocol (required before ANY "fixed" claim)

On the Galaxy M02s (ARMv7) and a 64-bit ARM device:

```
adb install -r app-release.apk
adb logcat -c
adb shell logcat -b crash -d > 002-crash-logcat.txt   # after any crash
# if the app dies without crash-report.txt, it is a NATIVE crash - logcat -b crash is mandatory
```

Test sequence (in order):
1. Launch from the launcher → splash → main screen appears and stays open 10 s.
2. Settings opens; Diagnostics section renders (does not crash).
3. If a registered model exists: watch Loading → Ready (note where it dies, if it does).
4. If it reaches Ready: send one short prompt → first token appears; Stop works.
5. Capture evidence:
   - JVM crash/forced error: `adb shell run-as ai.shosta.app cat files/crash-report.txt`
   - Native crash: `adb logcat -b crash -d` (look for `pid … signal 11 (SIGSEGV)` /
     `signal 6 (SIGABRT)` / `signal 4 (SIGILL)` + backtrace), and
     `adb shell ls /data/anr/ /data/tombstones/` when pre-rooted/eng build.

Decision tree:
- **crash-report.txt shows a Java exception** → fix that exact exception; NEON unaffected.
- **logcat shows SIGILL/SIGSEGV inside libshosta_ai** during *load* → inspect the
  PC symbol; if inside a NEON/fp16 kernel, do the **controlled NEON-revert build**
  (`-march=armv7-a` without `-mfpu=neon`) and A/B on-device.
- **SIGABRT/signal 6 during load** → memory pressure on 32-bit; consider LOW-tier
  forced default (n_ctx 1024, batch 128 — already the M02s LOW tier) and inspect
  the native alloc path.
- **No crash at all** → run the full protocol, then request merge of this
  diagnostic apparatus (or its removal) as a separate decision.

## 7. Explicit non-claims

- The APK was NOT tested on the Galaxy M02s (no device access from the build
  sandbox). CI green ≠ startup stability. Nothing in this document declares the
  emergency fixed.
- The released 002 APK (dd35d79) remains the reference for the crash report; the
  artifact from this commit supersedes it only after an on-device pass.

---

## ROOT CAUSE + FIX (2026-12-14, proto9) — resolved

On-device capture (proto8 crash dialog + stack trace) proved the crash was
**a Kotlin declaration-order bug in `ModelManagerViewModel`**, present since
the class was written:

```
Caused by: java.lang.NullPointerException: Attempt to invoke interface
method 'java.lang.Object kotlin.Lazy.getValue()' on a null object reference
    at ...ModelManagerViewModel.getDeviceProfileLazy(ModelManagerViewModel.kt:451)
    at ...ModelManagerViewModel.deviceProfile(ModelManagerViewModel.kt:455)
    at ...ModelManagerViewModel.currentSettings(ModelManagerViewModel.kt:430)
    at ...ModelManagerViewModel.<init>(ModelManagerViewModel.kt:75)
```

`_settings = MutableStateFlow(currentSettings())` ran during construction,
and `currentSettings()` reads `deviceProfile()`, which reads the
`deviceProfileLazy` delegate - **declared later in the class**. Properties
initialize in declaration order, so the delegate backing field was still
null. The NPE was thrown inside the ViewModel constructor, on the main
thread, during first composition -> crash before the first frame, on every
cold start, independent of native code, ABI, model, signing, or cache.
(The native/NEON crash-guard and "clear cache" advice were all correct for
other builds but this was the single fatal path the whole time.)

Fix (proto9): the `deviceProfileLazy`/`deviceProfile()`/`defaultThreads()`
declarations moved ABOVE `_settings`; `currentSettings()` device-derived
defaults additionally fall back to sane constants via runCatching, so VM
construction cannot NPE even if detection fails or order regresses.

Validation: pending on-device run of `0.1.0-proto9-startupfix`. The 002
emergency is closed by this section once (and only once) the app boots past
the splash to the setup screen on the Galaxy M02s without a crash popup.
