# Device compatibility matrix — universal device support (non-negotiable)

Shosta AI is not an M02s-only application. The M02s is the *validation
baseline*; the app adapts to the user's device at runtime. This document is
the compatibility contract; `DeviceCapabilities` is the implementation.

## Detection (runtime, `app/src/main/java/ai/shosta/app/diagnostics/DeviceCapabilities.kt`)

Detected per install: ABI(s), 32/64-bitness, core count, total RAM, Android
SDK level, manufacturer/model. Pure decision logic is unit-tested
(`DeviceCapabilitiesTest`); no device is hard-coded anywhere.

| Tier | Rule | KV allocation (native) | Pickable range | Default threads | Prefill batch | Example devices |
|---|---|---|---|---|---|---|
| LOW | 32-bit ABI **or** < 5.25 GB RAM | 6144 | 512–6144 | min(cores, 4) | 128 | Galaxy M02s (4 GB), Galaxy A03, Redmi 9A, Tecno Pop, Itel A-series |
| MID | 64-bit and ≥ 5.25 GB | 12288 | 1024–12288 | 4 | 256 | Galaxy A13/A14/A24, Redmi Note, Poco M-series, Moto G, Galaxy M21 (6 GB) |
| HIGH | 64-bit and ≥ 7.25 GB | 20480 (auto) | 4096–32768 | 6 | 512 | Galaxy S/Note series, Pixel flagships (8 GB+), iPhone-class equivalents |

KV allocation is native and fixed at model load; the **auto token manager**
(switch in Settings, default ON) scales the *working* context between a floor
of 2048 and the allocation every 20 s based on free RAM (watermarks: LOW
350 MB · MID 700 MB · HIGH 1.2 GB; two consecutive readings both directions;
never mid-generation). Growth beyond the allocation never happens at runtime.
If free RAM cannot back the requested allocation at load, the allocator walks
a fallback chain (largest ladder rung that fits: … 8192 → 6144 → 4096,
floor 2048) and records the reason in Diagnostics.

User overrides always win (Settings: context per-tier range, threads 1–8 —
5–8 exist for on-device A/B only, default 4 decode / all-cores prefill;
context adaptive by default). The detection summary is shown in Settings →
Diagnostics so users can see *why* the allocation is what it is.

## ABI & packaging

`armeabi-v7a` and `arm64-v8a` are both built and packaged (CI `app` job,
both ABIs; ELF machine type verified by `scripts/verify-apk-ab.py`).
32-bit support is a core requirement — it is never dropped.
x86/x86_64 are intentionally not shipped (no user benefit for the target
audience; emulation bloat removed).

## Android versions

minSdk 26 (Android 8.0, ~95% of the global Android install base), compileSdk 36.
- API 26–28: no `PowerManager.getCurrentThermalStatus` (API 29+); battery via
  sticky `ACTION_BATTERY_CHANGED` works everywhere; thermal zones read
  best-effort from sysfs.
- API 29+: same paths; thermals additionally available to a future
  `ThermalManager`-based probe.

## Screen sizes & density

Compose layouts are dp-based and width-adaptive:
- chat bubbles cap at 87% of width, tables/code/math scroll horizontally,
- navigation bars + IME padding applied, touch targets ≥ 40 dp,
- tested layout classes: 4.0–7.0″ phones (320–411 dp wide), large fonts
  (up to 1.3× via system font scale — the layout does not clip at 1.3×).

## Acceleration policy per device

GPU/DSP is **never** auto-enabled; see `docs/hardware-compatibility.md`.
Devices with compatible, driver-verified acceleration (future) will opt in
via the same `DeviceCapabilities` layer — never by ABI alone.

## Verification status (honest)

| Configuration | Build | Runtime-tested |
|---|---|---|
| ARMv7 + NEON, M02s | CI | **pending — physical device required** |
| ARMv8 + NEON (any) | CI | pending |
| MID tier defaults on 4 GB 64-bit | CI + unit tests | pending |
| LOW/MID/HIGH tier allocation and auto manager | CI + unit tests | pending — physical device required |

The matrix rows above are the *design*; runtime behavior on real hardware
is proven per-device, never inferred.

## Field measurements (user-reported, single runs — do not generalize)

2026-12-15, same APK for both (`0.1.0-startupfix`, tier MID, arm64 where stated):

| Device | SoC class | ABI / RAM | Threads | Decode |
|---|---|---|---|---|
| Samsung Galaxy M02s (SM-M025F) | SD450-class, 8× homogeneous A53 | armv7 / 4 GB | 8 | **2.5 tok/s** (vs 1.57 baseline at 4 threads) |
| Samsung Galaxy M21 | Exynos 9611-class big.LITTLE (4×A73 + 4×A53)* | arm64-v8a / ~5.5 GB | 4 | **4.0 tok/s** |
| Samsung Galaxy M21 | same | arm64-v8a / ~5.5 GB | 8 | **0.22 tok/s** |

*SoC inferred from the model line, not probed; treat as indicative only.

Reading: more threads help homogeneous little-core chips (SD450) and are
catastrophic on big.LITTLE when the LITTLE cluster is forced to keep pace
with the big cluster every decode step. This is hardware topology, not a
code defect — the default stays 4. Verify on each device with Settings →
Diagnostics and the in-app benchmark; the Settings hint now carries these
numbers.
