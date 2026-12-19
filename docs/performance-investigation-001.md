# Shosta AI — Performance Investigation 001

**Device under test:** Samsung Galaxy M02s (SM-M025F) · Snapdragon 450 (MSM8940) ·
8× Cortex-A53 (4×1.8 GHz + 4×1.45 GHz) · 4 GB LPDDR3 · Adreno 506 · Android 12 (API 31)
**Model:** Qwen3.5-2B Q4_K_M (1,312,164,352 B, SHA-256 `9a3d0aa6…fd713d`) — unchanged
**Build:** `libshosta_ai.so` CPU-only (CMake: `GGML_NATIVE=OFF`, `GGML_OPENMP=OFF`,
`GGML_CPU_ALL_VARIANTS=OFF`, `n_gpu_layers=0`, mmap load from SAF fd)
**Status of this document:** code-evidence findings are final and reproducible; all
numbers marked *ESTIMATE* are engineering estimates and must be replaced by the
measurements from `scripts/perf/` before any conclusion is treated as proven.
No result in this document was fabricated on-device.

---

## 0. Observed data (user-measured, real device)

| Observation | Value |
|---|---|
| Peak application RAM | ≈ 1.3 GB |
| Generation speed | ≈ 1.5 tokens/s |
| Thread count 1 / 2 / 3 / 4 | similar generation speed |
| Device temperature | stays relatively cool |
| Message 1 latency | faster than later messages |

## 1. Executive summary

1. **Generation is memory-bandwidth/latency-bound, not compute-bound** (high
   confidence, code-backed; see §3 for the confirming experiment). The decode
   graph streams the whole Q4_K_M weight matrix (~1.31 GB) from LPDDR3 once per
   token. Snapdragon 450 LPDDR3 real-world bandwidth is ~5–10 GB/s *shared*
   across CPU+GPU+display; after dequantization overhead and the recurrent-state
   work, ~1.5 tok/s is the expected regime. "Cool device + flat thread scaling +
   1.5 tok/s" is the signature of a stalled-on-memory workload, not a busy CPU.
2. **Threads do not matter for generation** — the decode GEMV is bandwidth-bound,
   so 1..4 Cortex-A53 threads finish at the same rate. But threads DO matter for
   *prefill* (prompt processing), which is compute-bound. The app currently
   applies one thread count to both; §6 proposes splitting them.
3. **The "first message faster" observation is consistent with the code**, and
   has two candidate mechanisms, both measurable with the new tooling:
   (a) per-turn prefill grows with conversation length — message 1 prefills only
   the template + your short question, later messages prefill more tokens
   (estimated ~0.3–0.9 s extra per added turn at 50–150 tok/s prompt rate);
   (b) the chat template injects the current date (`common/chat.cpp` sets
   `inputs.now` from `system_clock::now()`), so the rendered prompt can diverge
   from the cached state and force the documented "full re-prefill" path.
   `ShostaEngine` logcat lines now distinguish these (§6).
4. **GPU acceleration is NOT claimed and NOT enabled.** The shipped APK contains
   no GPU backend at all. The pinned llama.cpp revision does contain Vulkan and
   OpenCL backends with Q4_K kernels and SSM ops, but (i) Adreno 506 support is
   unverified on this exact driver, and (ii) Qwen3.5 is a hybrid
   SSM/linear-attention model (`qwen35.cpp`, `full_attn_interval=4` → 18 of 24
   layers are recurrent), a class of model that GPU offload historically does
   not accelerate well. Enabling it would violate "do not enable unsupported
   acceleration". A *read-only* capability probe was added instead (§6, B).
5. **RAM ≈ 1.3 GB is expected and mostly healthy.** It is dominated by the
   page-cache-backed mmap of the 1.31 GB model file (counted in RSS as file
   pages, evictable under pressure), not by anonymous heap. The new
   `ShostaMemDump` log line decomposes RSS into RssAnon / RssFile / VmHWM so
   this can be proven on-device instead of assumed.

---

## A. CPU profiling

### A1. What the code proves

- **ABI/NEON:** the app builds for `armeabi-v7a` and `arm64-v8a`; the shipping
  M02s build is whichever ABI Android selects (arm64 on M02s). `system_info()`
  reports the ABI and the `Features` line from `/proc/cpuinfo` (contains `neon`
  on every Cortex-A53). llama.cpp was compiled with `GGML_NATIVE=OFF`, so the
  generic ARM NEON paths are used; `GGML_CPU_ALL_VARIANTS=OFF` disables the
  runtime-dispatched variants (arm64-only upstream feature). **Consequence:** on
  the arm64 build the Q4_K GEMV kernels use baseline NEON dot-product paths,
  not the optionally-better arm64 variant kernels. This is a known, deliberate
  trade-off recorded in `app/src/main/cpp/CMakeLists.txt`; revisiting it for
  arm64 is a phase-7 optimization candidate (§6), not a correctness issue.
- **Thread handling:** `cp.n_threads = cp.n_threads_batch = settings.nThreads`
  (1–4, default `min(cores,4)`). `llama_set_n_threads()` exists in this revision
  (`include/llama.h:1118`) and is applied on every `graph_compute`
  (`llama-context.cpp:3163`), so thread counts can be changed at runtime without
  a model reload — the perf scripts exploit this.
- **SSM scan threading:** `ggml_compute_forward_ssm_scan` (ggml-cpu
  `ops.cpp:10149`) parallelizes across attention/SSM heads (`dh = (nh+nth-1)/nth`).
  With few heads per layer, >2 threads give little for the recurrent part.
- **Scheduling/affinity:** the app sets none; Android's scheduler places the
  ggml threadpool. On a big.LITTLE-free 450 (all A53) this is mostly benign,
  but the schedutil governor can leave cores parked at low frequency during
  short decode bursts — measurable with `scripts/perf/cpu-sampling.sh`.

### A2. CPU vs memory-bound — evidence and the deciding experiment

Evidence for memory-bound (all code-level, consistent):

- Each decoded token must read every weight byte once: ~1.31 GB / token.
  At 1.5 tok/s that implies ~2.0 GB/s of sustained weight streaming — plausibly
  at or below what this LPDDR3 subsystem delivers to 4 A53 cores while also
  serving the display, so extra threads have nothing to feed on.
- Device stays cool → cores are not saturated (compute-bound work heats SoCs).
- Flat 1→4 thread scaling → Amdahl limit is memory, not ALUs.

**Deciding experiment (in `scripts/perf/inference-probe.sh`, part 2):**
run the same generation at threads = 1 and threads = 4 and compare **prompt
(prefill) throughput** vs **generation throughput**:

- If prefill t/s scales with threads while generation t/s stays flat →
  decode = memory-bound, prefill = compute-bound (expected).
- If BOTH are flat → suspect clock throttling, page-fault storms from mmap, or
  a scheduling problem instead; the script's cpufreq/fault counters will show it.

### A3. Frequency / thermal check

`scripts/perf/cpu-sampling.sh` logs per-core cur/freq + `schedcontext` deltas +
major page faults during a 30 s window; run it while generating. If cur freq
sits at 1.8 GHz and `sched_context_switches` grows slowly, the CPU is idle-
waiting on memory (expected). If freq collapses below ~1.2 GHz, thermal or
governor limits are in play.

---

## B. GPU profiling (Adreno 506) — findings, no acceleration enabled

### B1. What the shipped build contains

`app/src/main/cpp/CMakeLists.txt` links only `llama` + `llama-common` with
`GGML_BACKEND_DL=OFF`; no Vulkan/OpenCL/Metal/CUDA backend is compiled in, and
`llama_model_params.n_gpu_layers = 0` (`shosta_engine.cpp`). **The APK runs
100% on CPU. No GPU acceleration is claimed anywhere in the app.**

### B2. What the pinned llama.cpp revision (d4adfb4) *could* do — verified by reading the tree

- `ggml/src/ggml-vulkan/` exists; Q4_K is explicitly supported: `GGML_TYPE_Q4_K`
  block sizing (`ggml-vulkan.cpp:1914`), Q4_K matmul pipelines
  (`ggml-vulkan.cpp:2859–2916`, `matmul_q4_k_f16*`, `matmul_id_subgroup_q4_k_*`),
  Q4_K in the quantized-type allowlist (`:2368`, `:2656`), `GGML_OP_GET_ROWS`,
  `GGML_OP_SSM_SCAN` (d_state 96/128/256 specializations) and `GGML_OP_SSM_CONV`
  pipelines exist (`:10536`, `:11000`, `:11572`). There is even an Adreno-specific
  workaround for `subgroupAdd()` (`:5131`).
- `ggml/src/ggml-opencl/` exists with **dedicated Adreno paths**:
  `GGML_OPENCL_USE_ADRENO_KERNELS`, binary-kernel fetch
  (`libadreno-opencl-kernels.so`), dp4a Q4_K GEMV/GEMM kernels
  (`gemv_noshuffle_q4_k_f32*.cl`, `gemm_noshuffle_q4_K_f32_tiled_dp4a.cl`),
  plus `ssm_conv.cl` and `get_rows.cl`.
- Both are **default-OFF** (`ggml/CMakeLists.txt:225` `option(GGML_VULKAN … OFF)`,
  `:269` `option(GGML_OPENCL … OFF)`).

### B3. Why it is still NOT enabled

1. **Unverified hardware support.** Adreno 506 (Android 12 driver stack,
   OpenCL 2.0 full / Vulkan 1.1) is outside the set of GPUs this backend
   revision is verified against *for this model class*. Enabling it would risk
   wrong-output or crashes — explicitly forbidden by the investigation rules.
2. **Model class mismatch.** Qwen3.5-2B is a hybrid SSM/linear-attention model
   (`third_party/llama.cpp/src/models/qwen35.cpp`: recurrent layers marked via
   `is_recr_impl`, `full_attn_interval = 4` → 3 of every 4 layers recurrent,
   GDN-style `ssm_conv`/`ssm_scan` state). llama.cpp's GPU offload is built
   around attention KV + matmul offload; hybrid recurrent models have limited
   or no GPU path in upstream practice. Even where ops exist (see B2), the
   recurrent state management (`llama-memory-recurrent`) is CPU-side.
3. **Bandwidth reality.** Adreno 506 shares the same LPDDR3. A GPU cannot beat
   the memory wall that is already the bottleneck; best case it offloads the
   compute-bound prefill, worst case it adds transfer stalls.

### B4. Read-only capability probe (added, safe)

`ShostaEngine` now logs, at load time, a single line enumerating GPU-related
files it can see (`/sys/class/kgsl/kgsl-3d0/gpubusy`, `ls /vendor/lib*/hw/*opencl*`,
Vulkan HAL presence) — **probing only, nothing is opened for compute**. This
gives the next investigation (if one is authorized) a factual basis for a
spike build with `GGML_OPENCL=ON` + `GGML_OPENCL_USE_ADRENO_KERNELS=ON` to be
tested behind an explicit flag. Until then: **GPU acceleration = not supported
by this build, and not claimed.**

---

## C. Inference profiling (prompt processing vs generation, measured separately)

### C1. What was already instrumented (pre-existing)

`GenerationStats` (native) already separates the two phases:

- `first_token_ms` — turn start → first sampled token (includes template render,
  tokenize, prefill of the new suffix).
- `seconds` / `tokens_per_second` — decode-only wall time and rate
  (`stats_` reset per turn; `t_prefill_end_us_` marks the boundary).
- `prompt_tokens`, `kv_positions` — context bookkeeping.
- Load time: `load_seconds()` + `SHOSTA_LOGI("model loaded in %.2fs …")`.
- Memory: `MemoryInfo` = RssVm / VmHWM / VmSize + model file size.

These surface in the UI: per-message stats line ("N tokens · X tok/s · first
token Y ms") and Settings → Diagnostics.

### C2. What was added to make phase C measurable (this change)

Native (`shosta_engine.cpp/.h`, `shosta_jni.cpp`):

1. **Per-turn structured log lines**, tag `ShostaEngine`, so `logcat -s
   ShostaEngine` is a machine-readable bench trail:
   - `turn start: history=… rendered_tokens=… new_tokens=… reuse=… kv_pos=… ctx=…`
     — `new_tokens` is the exact prompt-processing workload; `reuse` proves the
     incremental path was taken (or `full re-prefill` logged when it wasn't).
   - `prefill done: … new=… tokens in …ms (… tok/s)` — prompt-processing speed,
     separated from decode.
   - `turn finished: …` (existing) — decode tokens + tok/s.
2. **Runtime thread switching**: `setThreads(n)` → `llama_set_n_threads()`
   applied at the start of the next turn, no reload (verified to exist at
   `llama-context.cpp:4686` + `:3163`). Exposed to Kotlin as `LlamaEngine
   .setThreads()` and used by the probe script to sweep 1/2/3/4 live.
3. **Memory decomposition**: `ShostaMemDump` log line with RssAnon/RssFile/
   VmHWM/VmSize + model bytes, printed after load and on demand, to settle the
   "is 1.3 GB heap or mmap?" question with data.

Kotlin: `LlamaEngine.setThreads()` (mutex-serialized), `nativeSetThreads` JNI.

### C3. KV cache / context

- Context is **1024 tokens** (settings 512–4096). The memory module is
  `llama-memory-recurrent` (state tensors of shape `(1 + n_rs_seq)` groups,
  deferred-commit replay of the last ubatch — `src/llama-memory-recurrent.h`):
  recurrent layers carry O(1) state per sequence; only the 6 full-attention
  layers carry a KV cache. At ctx=1024 the KV cache is small (tens of MB);
  **context size is not a material RAM factor at these settings** — the model
  file mmap is.
- Auto-trim: when `n_pos + to_prefill + 8 > n_ctx`, everything except the
  newest user message is dropped and the state is cleared (logged:
  `context window full - trimming…`, surfaced in UI as an INFO message). In a
  1024-token window this typically triggers after a few long turns — it
  *reduces* later-message prefill cost but loses conversation memory. The
  probe script records when it fires.

### C4. Expected numbers (ESTIMATES — replace with `inference-probe.sh` output)

| Quantity | Estimate | Basis |
|---|---|---|
| Model load (mmap) | 3–15 s | 1.31 GB mmap + graph alloc on eMMC/UFS-class storage |
| Prefill (prompt) | 50–150 tok/s at 2–4 threads | compute-bound GEMM at 2B params, A53 NEON |
| Generation | ~1.5 tok/s (measured) | 1.31 GB/token streaming ÷ effective ~2 GB/s |
| First-token latency, msg 1 | prefill(~40–80 tok) + 1 decode ≈ 1–3 s | template+question tokens |
| First-token latency, msg N | grows with history; +0.3–1 s per added turn | linear re-prefill of the delta |

---

## D. Conversation profiling (msg 1 vs msg 2 vs msg 5 vs after Clear)

### D1. Code facts (verified)

- History is **not** blindly re-processed: `do_start_turn` computes
  `k = common_prefix_len(state_tokens_, toks)` and prefills only the suffix
  (`shosta_engine.cpp:~300`). The KV/recurrent state is reused across turns.
- It **is** fully re-prefilled when the rendered tokens diverge from the cached
  state — logged as `KV state diverges from rendered history - full re-prefill`.
  Known divergence sources: assistant text re-tokenized across streamed-piece
  boundaries, and any template variable that changes between turns — notably
  the **current date**, because `inputs.now = system_clock::now()` on every
  turn (`shosta_engine.cpp:~279`) and templates may interpolate it.
- Clear conversation → `llama_memory_clear` + state reset → next turn is a
  fresh msg-1-shaped prefill.

### D2. Why "message 1 faster than message 5" is expected even when working correctly

Per-turn prompt-processing cost ≈ (tokens in the new suffix). Message 1:
template + question only. Message 5: question + assistant reply + … (suffix
still grows each turn until auto-trim fires). At an estimated 50–150 tok/s
prefill, each extra ~50–150 tokens of suffix adds ~0.3–1+ s to first-token
latency. Decode speed itself is context-length-insensitive for the recurrent
layers (O(1) state) — so the *perceived* slowdown is first-token latency,
which the stats line now reports per message.

### D3. Measurement protocol (scripts/perf/inference-probe.sh)

1. Fresh launch → send 5 short messages, one at a time, noting each message's
   stats line; `logcat -s ShostaEngine` captures `new_tokens`, `reuse`, prefill
   and decode rates per turn.
2. Clear conversation → send the same first message again → compare against
   step-1 msg 1 (should match; if not, something stateful leaked).
3. Repeat with threads 1 vs 4 mid-session (probe sets threads live).
4. Optional: `cpu-sampling.sh` + `dumpsys meminfo` running concurrently.

The probe script automates 1–3 over adb and writes a CSV + log bundle.

---

## E. Conclusions and safe optimizations

### E1. Actual bottleneck (confidence: high, pending §A2 confirmation)

**Decode is bound by memory bandwidth/latency of the LPDDR3 subsystem** while
streaming ~1.31 GB of Q4_K weights per token across 8 Cortex-A53 cores, with
additional serial recurrent-state work (18/24 layers) that does not parallelize
well. The GPU is irrelevant to this bottleneck (same memory). The CPU is not
compute-saturated (cool device, flat thread scaling). Prefill is compute-bound
and *is* thread-sensitive.

### E2. Hard limits (cannot be optimized away without changing the model — forbidden)

- 1.31 GB of weights must be read per generated token → floor ≈
  1.31 GB ÷ achievable bandwidth. At a realistic 3–6 GB/s sustained to the
  CPU cluster, the ceiling is ~2.3–4.6 tok/s *best case*; 1.5 tok/s suggests
  effective bandwidth closer to ~2 GB/s, i.e. there is headroom worth chasing
  (page-fault/TLB efficiency, kernel efficiency), but not 10× headroom.
- Adreno 506 shares the same LPDDR3 → no GPU escape from this wall.
- Cortex-A53 is in-order with a 64-bit-width load pipeline; Q4_K dequant +
  dot-product at 1.5 tok/s is roughly the expected class for this core.

### E3. Safe optimizations (no model/quant change, no unsupported acceleration)

| # | Change | Expected effect | Label | Risk |
|---|---|---|---|---|
| 1 | **Page-cache readahead on the model fd during load** (implemented as `posix_fadvise(POSIX_FADV_WILLNEED)` - the portable form of MADV_WILLNEED readahead, issued in `load_model()` right after the mmap is set up; best-effort, ignored on FUSE providers) | fewer major faults during decode | ESTIMATE: 5–15% decode | very low |
| 2 | **Split prefill vs decode threads** (`n_threads_batch` > `n_threads`; implemented: normalized at load time, live-tunable via `nativeSetThreads` + the perf probe script) | prefill up to ~2× faster on 4 cores; decode unchanged | ESTIMATE: msg-1 latency −0.5–1.5 s | low (API exists, verified) |
| 3 | **Keep template date stable within a session** (implemented: `inputs.now` pinned to a `session_now_` captured at model-load time, so a date rollover mid-conversation can no longer trigger a spurious full re-prefill) | avoids spurious full re-prefills | ESTIMATE: removes 1 turn in ~N of random | low; changes nothing semantically for same-day chats |
| 4 | **arm64 variant kernels** (`GGML_CPU_ALL_VARIANTS=ON` for the arm64 ABI only) | better Q4_K GEMV on arm64 | ESTIMATE: 10–30% decode on arm64 | medium (new code path; needs on-device validation; ARMv7 build untouched) |
| 5 | **n_ubatch/n_batch tuning for prefill** (256→512) | fewer prefill chunks, better GEMM utilization | ESTIMATE: small prefill gain | low |
| 6 | **Do not** enable Vulkan/OpenCL | — | — | forbidden by rules until a verified spike proves Qwen3.5-class GPU execution on Adreno 506 |
| 7 | **Do not** raise context beyond need | RAM/trim behaviour unchanged at 1024 | — | — |

Items 1–3 are implemented in this branch (Prototype 002 work). Item 5 stays
at 256 by design for now - `n_batch` bounds transient prefill RAM on 32-bit
devices, so raising it needs an on-device measurement first. Item 4 is
recommended as the next experiment *behind an explicit build flag* with
on-device A/B measurement.

### E4. What would change the conclusion

- Probe shows prefill t/s **also** flat across 1→4 threads → revisit
  scheduling/affinity and page-fault behaviour (§A2).
- `ShostaMemDump` shows RssAnon ≈ 1.3 GB (not RssFile) → investigate an
  allocation leak path instead of dismissing RAM.
- Log shows `full re-prefill` on most turns → item 3 (date pinning) becomes the
  single highest-value fix.

---

## Deliverables in this change set

- `docs/performance-investigation-001.md` (this document)
- `scripts/perf/inference-probe.sh` — automated msg-1…msg-5 / clear bench over
  adb; captures the `ShostaEngine` logcat trail, memory + cpufreq snapshots and
  writes `turns.csv` via the shared parser.
- `scripts/perf/cpu-sampling.sh` — per-core freq + context-switch + page-fault
  sampler to run alongside generation (throttle / fault-storm detection).
- `scripts/perf/parse-trail.py` — standalone parser: logcat trail → per-turn CSV
  with prompt-processing and generation measurements separated.
- Native (`shosta_engine.*`, `shosta_jni.cpp`): per-turn structured logs
  (`turn start` / `prefill done` / extended `turn finished`), `memdump` RSS
  decomposition, read-only GPU capability probe, runtime `set_threads()` via
  `llama_set_n_threads`, prefill wall-time accounting.
- Kotlin (`LlamaEngine.kt`, `ModelManagerViewModel.kt`): `GenStats` extended
  with `newTokens/reusedTokens/prefillMs/prefillTokensPerSecond/fullReprefill`;
  `MemorySnapshot` extended with RssAnon/RssFile/RssShmem; `setThreads()`;
  Diagnostics now shows prompt-processing vs generation speed separately.

## Reproduction

```bash
# on a workstation with the phone attached (USB debugging on):
bash scripts/perf/inference-probe.sh            # full protocol, writes perf-out/
bash scripts/perf/cpu-sampling.sh 30 &          # optional: run during generation
adb logcat -s ShostaEngine llama.cpp            # live view of the bench trail

# parse any captured trail afterwards:
python3 scripts/perf/parse-trail.py trail.txt turns.csv
```

Interpreting `turns.csv`:

- `new_tokens` — prompt tokens actually processed this turn. Msg 1 should be
  small (template + question); later msgs grow by the previous reply's size.
- `prefill_tok_s` vs `gen_tok_s` — the two speeds, measured separately.
- `reuse` — tokens taken from the existing KV/recurrent state (incremental
  path working = good; `reuse=0` on msg ≥ 2 with `full_reprefill=1` means the
  rendered history diverged every turn → see E4).
- `reprefill=1` — full re-prefill happened (divergence or trim).
- `memdump` events — `anon` vs `file` split of the ~1.3 GB RSS.