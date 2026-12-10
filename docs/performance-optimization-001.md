# Performance Optimization 001 — root cause, fixes, and how to measure

Device class targeted: Samsung Galaxy M02s (Snapdragon 450, ARMv7a, 4 GB),
Qwen3.5-2B-Instruct Q4_K_M GGUF. Baselines (last on-device session):

| Metric | Baseline |
|---|---|
| Generation | 1.58–1.66 tok/s |
| Prompt processing | 2.1–2.9 tok/s |
| First token (cold turn) | 6.6–20.8 s |
| Model load | 3.04–5.15 s |
| Process RSS | 1.34 GB |
| Context reuse reported | 0 tokens |

## 1. Root cause of the 512-token restriction

A hard application-imposed cap, enforced in exactly one place and plumbed
through three layers as "just a parameter":

1. `shosta_engine.h` — `EngineParams::max_new_tokens = 512` ("hard cap per
   assistant turn").
2. `shosta_jni.cpp` — passed verbatim as `p.max_new_tokens` at model load.
3. `LlamaEngine.kt` — `EngineParams.maxNewTokens: Int = 512`, which
   `ModelManagerViewModel.loadModel()` never overrode (it passes only
   `nCtx`, `nThreads`, `enableThinking`).
4. Enforced in `step_once()`: `if (stats_.tokens_generated >=
   params_.max_new_tokens) finish(...)`.

Nothing else capped output: the streaming loop in `ChatViewModel`, the
persistence path (in-memory `ChatMessage` list), the Compose renderer and
`StreamingMarkdown` impose no length limit, and no UI widget truncates text.
The 512 ceiling was therefore purely the native counter above.

**Fix (unlimited within real constraints).** `max_new_tokens <= 0` now means
unlimited in both engine and Kotlin layers; the default is 0. Generation
stops only when:

1. the model emits EOS (`llama_vocab_is_eog`),
2. the user taps Stop (`request_abort()` — checked between *every* token,
   and via the ggml abort callback inside `llama_process`),
3. an actual runtime error occurs (decode failure, empty sample),
4. the model's context window is exhausted (graceful stop, text retained).

No replacement ceiling was introduced. Positive `maxNewTokens` remains
legal for debugging/tests. This matches llama.cpp's `-1` semantics
("generate until EOS/context") with the engine's positive-int convention.

Two adjacent defects on the same path were fixed:

* **Context-exhaustion could discard the turn.** With unlimited generation,
  the final decode step (step 1, decoding the previously sampled token) had
  no KV-slot check: at a full context, `llama_decode` would fail hard, the
  JNI layer would throw, and the UI would replace the whole assistant
  bubble with the bare error message (see next item). Step 1 now checks
  `n_pos_ >= n_ctx` and ends the turn gracefully with the visible text
  intact.
* **Any mid-stream error discarded all generated text.** `generateBatch`
  throws on native errors → `ChatViewModel` caught the exception and did
  `updateLast { it.copy(text = message, role = Role.ERROR) }`, throwing the
  accumulated `builder` away. Generated text is now always kept: the bubble
  keeps the partial answer (assistant role, Markdown intact) and the failure
  is surfaced as a separate ERROR note — the same pattern as the existing
  "Generation stopped." info message. Applies to both
  `ShostaEngineException` and unexpected exceptions.

## 2. Why "context reuse" reported 0 tokens

In `do_start_turn()` the engine renders the full history through the model's
jinja template, tokenizes it, and compares it against `state_tokens_`
(prompt + generated tokens already in the KV/recurrent state) by common
prefix. When the rendered prefix differed by even **one token** — the
common case, because assistant text is re-tokenized from scratch and BPE
merges across the seam differ from generation-time pieces — the code threw
everything away (`llama_memory_clear`) and re-prefilled the ENTIRE prompt.
`reused_tokens` then stayed 0 on every divergence, no matter how large the
shared prefix actually was. A single-turn benchmark legitimately reports
0 reuse; multi-turn conversations hit the divergence path constantly.

**Fix.** On divergence, the engine now removes only the divergent SUFFIX
from memory — `llama_memory_seq_rm(mem_, 0, k, /*p1=*/-1)`, the one range
removal every llama_memory implementation supports (recurrent/hybrid
memories cannot drop interior ranges) — resizes `state_tokens_` to the
common prefix, sets `n_pos_ = k`, and re-prefills only tokens `[k, end)`.
If the memory refuses the partial trim, it falls back to the previous
full-clear behavior. Nothing else in the reuse path changed.

Expected effect on the exact baseline scenario (repeated turns in one
session): reused_tokens should jump from 0 to ~(prompt − a few tokens), and
`prompt ... tok/s` in logs should reflect prefilling only the new suffix.

## 3. What was deliberately NOT changed, and why

* **`n_ctx`**: default raised to **2048** in Master Optimization 002 (per-device
  adaptive: 1024 on 32-bit/low-RAM, 2048 on mid-range e.g. 4 GB, 4096 on
  6.5 GB+ 8-core 64-bit). The KV cache grows linearly (~56 KB/token for this
  model class): 2048/4096 cost ~59/118 MB extra RSS vs 1024 on a 4 GB device;
  4096 remains an explicit opt-in in Settings.
* **`n_batch` 256 / `n_ubatch` min(n_batch, 512)** stay: bounded transient
  RAM during prefill.
* **Per-token decode cost** (the dominant term in 1.66 tok/s) is a
  model/quantization/hardware property. No kernel changes were made without
  on-device measurements (see §5). The vendored ARMv7 fp16 NEON guard patch
  remains the only native perf-relevant patch.
* **ARMv7 + ARM64, offline operation, model SHA-256 gate, model mmap with
  dup()'ed fd, Stop responsiveness, batched streaming (24 tokens / 120 ms
  JNI batches, ~11 Hz UI publish)** — all unchanged.

## 4. Automated tests

* `EngineParamsTest` (new) — pins the unlimited default (`maxNewTokens <= 0`),
  the availability of a positive debug cap, the device-safe 1024-token
  default context, and prefill chunk bounds. Fails if someone re-introduces
  an application ceiling.
* `MarkdownParserTest.streamingLongGenerationEquivalence` (new) — a >6 KB,
  >512-token-like document (12 sections incl. Bengali/Arabic/emoji/math +
  an 80-line code block) streamed in 7-char chunks must parse identically
  to a one-shot parse; the code block and final paragraph must survive
  intact. Guards "no text lost during streaming" for long generations.
* `MarkdownParserTest.streamingAppendOnlyMatchesFullParse` — pre-existing
  char-by-char equivalence, still green.
* `utf8_stream_test.cpp` — 81 host checks, 0 failures (CI job
  `native-utf8-tests`).
* All model-spec and packaging guards unchanged and green.

## 5. How to measure before/after on the device (acceptance 6–8)

`scripts/perf/inference-probe.sh` (720×1520 coords) + `adb logcat | grep
ShostaEngine` reports, per turn: tokens generated, wall time, tok/s,
first-token ms, `new`/`reuse` prefill tokens, prefill ms and prefill tok/s,
plus `rePrefill`. Thread scaling: `nativeSetThreads(1..4, 1..4)` from a
debug menu or the existing Settings thread picker; benchmark the same
prompt at 1/2/3/4 threads. Suggested identical prompts:

* "Write a Python function that validates IPv4 addresses" (generation-heavy)
* a ~200-token quoted passage + "Summarize in two sentences." (prefill-heavy)
* two consecutive follow-up questions (KV-reuse check — expect
  `reuse > 0` after this change vs `reuse = 0` before)

**Honest status: this environment has no attached device and no adb, so
before/after wall-clock numbers cannot be produced here. CI proves compile /
unit / native-proof / packaging; device tok/s must be captured by running
the steps above on the M02s. What this change guarantees by construction: no
application-imposed token ceiling exists anymore, context exhaustion keeps
the text, mid-stream errors keep the text, and KV prefix reuse is no longer
thrown away on a 1-token divergence.**

## 6. Deliverables vs. brief

| # | Deliverable | Status |
|---|---|---|
| 1 | Root-cause analysis of 512 restriction | §1 |
| 2 | Modified source | this commit |
| 3 | Before/after benchmarks | harness ready; **device numbers pending §5** |
| 4 | Automated long-generation tests | §4 (CI-enforced) |
| 5 | Successful GitHub Actions build | see CI run for this commit |
| 6 | New APK | published to `prototype-latest` after green CI |

Acceptance tests 1, 3, 4 (exceed 512, no text loss, EOS/Stop) are covered by
code + tests above; 2 (long code files) is now uncapped by construction and
covered by the long-generation streaming test; 5 is the new graceful
context-exhaustion path; 6–8 require the physical device per §5.

Note on "persistent chat history": this app has no on-disk chat persistence
today (history is in-memory per process, re-rendered through the chat
template each turn); there is no serialization format to truncate. The
multi-turn KV-reuse path that keeps history cheap within a session is
directly covered by §2. Adding disk persistence is a feature, not a fix, and
is intentionally out of scope.
