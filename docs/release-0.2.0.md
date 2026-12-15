# Shosta AI 0.2.0 — context scaling + 20 s auto token manager

Date: 2026-12-15 · Branch: `arena/ab771551-shostaai` · Version: 0.2.0 (vc 10)
Status: **built — every claim below awaits on-device verification (M02s / M21).**

## What changed

1. **Context allocation by device RAM** (total memory, conservative step-down at load):
   | Tier | Rule | Allocation | Pickable |
   |---|---|---|---|
   | LOW | 32-bit ABI or < 5.25 GB (e.g. 4 GB M02s) | 6144 | 512–6144 |
   | MID | 64-bit ≥ 5.25 GB (e.g. 6 GB M21-class) | 12288 | 1024–12288 |
   | HIGH | 64-bit ≥ 7.25 GB (8/10/12 GB+) | 20480 default | **4096–32768** |

   The KV cache is allocated **once at model load**. If free RAM at load cannot
   back the requested allocation, the allocator walks the ladder
   (… 20480 → 16384 → 12288 → 8192 → 6144 → 4096 → 2048), picks the largest
   rung that fits (KV ≈ 56 KB/token + 128 MB OS slack), and records the
   decision (`n_ctx_alloc_reason`) in Diagnostics. A silently shrunk or wrong
   allocation is impossible; allocation failure surfaces as the normal load
   error.

2. **Auto-optimize context — ON by default** (Settings opt-out).
   The "auto token manager" polls free RAM (`ActivityManager.getMemoryInfo`)
   every **20 s** and rescales the **working context** used for prompt planning:
   - applied only at prompt-assembly time (turn start), never mid-generation;
   - steps DOWN when free RAM < tier watermark (LOW 350 MB · MID 700 MB ·
     HIGH 1.2 GB) — two consecutive readings required;
   - steps UP when free RAM ≥ 1.5× watermark — two consecutive readings;
   - never below 2048 tokens; never above min(allocation, user pick).
   - KV allocation itself never changes at runtime; growth is a *planning*
     change only. No reload, ever, from the manager.
   - "user pick" doubles as a **ceiling** in auto mode; with auto OFF the
     slider is an exact manual value (applies on next model load).
   - Watermarks/hysteresis policy is a pure function: `ContextBudget`
     (`app/src/main/java/ai/shosta/app/diagnostics/ContextBudget.kt`),
     exhaustively unit-tested (`ContextBudgetTest`).

3. **KV cache q8_0 (experimental, OFF by default)** — optional K+V quantization
   via `type_k/type_v = GGML_TYPE_Q8_0` (halves KV memory). If the runtime
   cannot create a q8_0 context, the engine **falls back to fp16 at load with a
   log line** — never a hard failure. Speed impact on SD450/MT6762-class
   devices is **unmeasured**; enable it and A/B it via the in-app readout.
   Not the default until a device measurement says it is speed-neutral.

4. **Prefill uses all reported cores** (capped at 8). Decode threads stay at
   the user's setting (decode is memory-bandwidth-bound). Unverified like
   everything else here: compare prefill tok/s before/after with the existing
   in-app diagnostics (`Prompt processing: … tok/s`).

5. **User-facing identity scrub.** The UI is branded "Shosta AI"
   (Settings, setup dialog, chat empty-state, model section, diagnostics
   exports). The downloaded brain file is saved, verified, registered and
   re-registered as **`ShostaAI.gguf`** (legacy `qwen…gguf` files are adopted
   and renamed on sight). Internal Hub constants (`HF_REPO`, `FILE_NAME`,
   `DOWNLOAD_URL`, `SIZE_BYTES`, `SHA256`) are **unchanged** and remain the CI
   verification source of truth.

6. **Diagnostics** now shows: free RAM + low-memory flag, KV tokens
   allocated (≈ MB), allocation decision reason, alloc vs effective context,
   the auto-manager's last action + streaks, and the last KV-reset reason.

## Verification status (honest)

| Item | CI | Device |
|---|---|---|
| Kotlin compile + unit tests (ContextBudgetTest, DeviceCapabilitiesTest, ModelConfigTest, all existing) | yes (CI) | n/a |
| Model-spec verify (unchanged Hub constants) | yes (CI) | n/a |
| ARMv7/ARM64 native build incl. q8_0 KV + prefill threads changes | yes (CI) | pending M02s |
| Runtime behavior of the auto manager / allocation correctness | no | **pending — run on M02s (4 GB) and M21 (6 GB)** |
| q8_0 KV speed neutrality | no | **pending — off by default until measured** |
| 20–32k context on 8 GB+ devices | no | **pending — no HIGH-tier hardware measured; shipped behind allocation fallback + auto clamp** |

## Retest instructions (M02s / M21)

1. Fresh install → setup dialog says "Shosta AI brain" → download → file in
   the folder is **ShostaAI.gguf** → Ready "Shosta AI".
2. Settings → Diagnostics: confirm `KV cache allocated: 6144 (~344 MB)` on
   M02s / `12288 (~688 MB)` on M21, `Free RAM right now: …`, and an
   `Auto context: ON (20 s poll) · …` line; not "pending (first poll)"
   forever.
3. Open a long code task; watch `Auto context` lines while scrolling/gaming
   RAM away. Under pressure the effective budget should step down (two polls),
   then back up when RAM recovers — without reloads.
4. Flip "Auto-optimize context" OFF: window is fixed at the slider value.
5. Optional: enable "KV cache q8_0" → reload → compare tok/s with the
   benchmark; keep or discard per your measurement; report either way.
