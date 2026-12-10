# Device compatibility matrix — universal device support (non-negotiable)

Shosta AI is not an M02s-only application. The M02s is the *validation
baseline*; the app adapts to the user's device at runtime. This document is
the compatibility contract; `DeviceCapabilities` is the implementation.

## Detection (runtime, `app/src/main/java/ai/shosta/app/diagnostics/DeviceCapabilities.kt`)

Detected per install: ABI(s), 32/64-bitness, core count, total RAM, Android
SDK level, manufacturer/model. Pure decision logic is unit-tested
(`DeviceCapabilitiesTest`); no device is hard-coded anywhere.

| Tier | Rule | Default context | Default threads | Prefill batch | Example devices |
|---|---|---|---|---|---|
| LOW | 32-bit ABI **or** < 3.5 GB RAM | 1024 | min(cores, 4) | 128 | Galaxy M02s (32-bit ABI), Galaxy A03, Redmi 9A, Tecno Pop, Itel A-series |
| MID | 64-bit and ≥ 3.5 GB | 2048 | 4 | 256 | Galaxy A13/A14/A24, Redmi Note, Poco M-series, Moto G |
| HIGH | 64-bit and ≥ 6.5 GB and ≥ 8 cores | 4096 | 6 | 512 | Galaxy S/Note series, Pixel flagships, Poco F/X, iPhone-class equivalents |

User overrides always win (Settings: context 512–4096, threads 1–4,
context adaptive by default). The detection summary is shown in Settings →
Diagnostics so users can see *why* the defaults are what they are.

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
| HIGH tier 4096 ctx | CI + unit tests | pending |

The matrix rows above are the *design*; runtime behavior on real hardware
is proven per-device, never inferred.
