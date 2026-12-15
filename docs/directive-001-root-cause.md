# Shosta AI — Directive 001: inference latency root-cause report

**Device under test:** Samsung Galaxy M02s (SM-M025F) · Snapdragon 450 (8× Cortex-A53,
in-order, NEON, no i8dot/i8mm) · 4 GB LPDDR3 (~3 GB reported) · Android 12 ·
armeabi-v7a on the 32-bit build path (arm64-v8a also shipped).
**Model:** Qwen3.5-2B Q4_K_M (unchanged) · llama.cpp pinned d4adfb478e8f217a971686ed37a8cedd7c9cc7dd.
**Observed (device, before this change):** gen ≈ 1.57 tok/s · prompt ≈ 2.8 tok/s ·
first token ≈ **77,220 ms** · reused context **0 tokens** · RSS ≈ 1.33 GB ·
model load ≈ 9.41 s · context used 243 tokens.
**Status discipline:** this document separates (A) findings confirmed in source,
(B) measurements still pending on the M02s. No claim of on-device speedup is
made here; every "pending" marker must be replaced by an export/benchmark capture
from the device before the phase is called done.

---

## 1. Executive summary

The ~77 s first token is **not** one bug. It is the sum of:

1. **Every turn pays a full re-prefill of the whole conversation**
   (confirmed in source). Two independent mechanisms force it:
   - (M1) The rendered prompt diverges from the cached KV state on EVERY turn
     because the previous turn's inline working-memory block — embedded in what
     was then the latest user message — is NOT part of the raw transcript the
     next prompt is built from. Any divergence, even by one token, invalidates
     the incremental prefix (`common_prefix_len`, `shosta_engine.cpp:89` /
     `:397`).
   - (M2) On this hybrid SSM/recurrent model, ANY suffix divergence needs a
     recurrent-state rollback, which is impossible in this build:
     `n_rs_seq` defaults to 0 (`llama-context.cpp:4454` in the pinned tree)
     and is architecturally available for QWEN35 (`llm_arch_supports_rs_rollback`
     → true, `llama-arch.cpp:1548`) but is never requested. With rollback
     support disabled, `llama_memory_seq_rm(0, k>0, -1)` returns false
     (`llama-memory-recurrent.cpp:202`, snapshot path requires
     `rollback <= cell.rs_max` which is always 0), so the engine falls back to
     `reset_kv_state("kv_trim_refused")` (`shosta_engine.cpp:414-421`) —
     **full clear, reuse = 0**. The fallback also exists for the hybrid memory,
     which refuses partial rollback before touching the attention KV
     (`llama-memory-hybrid.cpp:146-152`).
2. **Prompt processing itself is slow on A53-class cores** (~2.8 tok/s
   measured). The prefill path is chunked (`n_batch`) and uses NEON kernels
   when compiled with `-mfpu=neon` (set for armeabi-v7a in
   `app/src/main/cpp/CMakeLists.txt`); there is no i8dot/i8mm on the
   Cortex-A53. Prefill ≈ 243 tokens × ~360 ms/token ≈ matches the observed
   first token (~77 s) almost exactly. Decode (~1.6 tok/s) is
   memory-bandwidth-bound streaming ~1.31 GB of weights per token.
3. **Stats instrumentation silently erased its own numbers** (confirmed bug,
   fixed): `do_start_turn()` assigned `template_ms`/`tokenize_ms`/`kv_epoch`
   and then executed `stats_ = GenerationStats{}`, wiping them; the UI could
   never show template/tokenise timings or a nonzero KV epoch.

Fixes implemented in this change (all revertible):

- **KV-prefix freeze (ChatViewModel):** the exact assembled message list of
  every turn (+ the decoded assistant reply) is frozen verbatim and re-emitted
  as the prefix of the next turn's prompt. Because the chat template emits
  each message boundary as atomic special tokens, the frozen prefix re-
  tokenizes identically and the engine's `common_prefix_len` yields
  k = state size (no trim call at all) whenever the assistant reply
  re-encodes identically — which is the expected common case.
- **Embed-on-change memory block (PromptAssembler):** the inline working-
  memory block is only re-embedded when the memory actually changed since the
  last embed (or on the first non-empty memory). An unchanged block rides in
  the frozen prefix; re-sending it would just extend the new-suffix work by
  ~80–150 tokens of pure overhead.
- **Stats wipe fix (native engine):** the per-turn reset moved to function
  entry; `template_ms`/`tokenize_ms`/`kv_epoch` now survive to the UI.
- **Diagnostics export (Settings → Diagnostics):** full readout through the
  standard Android share sheet — no PC/ADB needed.
- **In-app benchmark (Settings → Diagnostics, "Run in-app benchmark"):**
  fixed offline suite (A1 decode-heavy turn, A2 follow-up for KV reuse,
  B1 prefill-heavy) executed through the same engine/template/KV path as a
  chat turn; writes a shareable report next to the diagnostics.
- **continueTask()** applies the same freeze; clearing the conversation
  resets the frozen prefix.

---

## 2. Root-cause findings (audit items)

| # | Finding | Location | Class | Status |
|---|---------|----------|-------|--------|
| 1 | Per-turn stats wipe erases template/tokenise/epoch | `shosta_engine.cpp:463-466` (pre-fix) | Confirmed bug (source) | **Fixed** |
| 2 | Raw-transcript prompt rebuild diverges EVERY turn (memory block not part of raw history) | `ChatViewModel.send()` (pre-fix `modelHistory()`), `PromptAssembler` inline-block rule | Confirmed mechanism (source) | **Fixed** (frozen prefix) — device validation pending |
| 3 | Recurrent suffix rollback unavailable (`n_rs_seq=0`, per-token decode ubatch ⇒ `rs_max=0`), any divergence ⇒ FULL re-prefill, reuse=0 | `shosta_engine.cpp:405-421`; pinned `llama-memory-recurrent.cpp:202-303,725`; `llama-context.cpp:186-200,4454`; `llama-arch.cpp:1543-1567` | Confirmed mechanism (source) | Side-stepped by freeze (no trim needed when prefix matches); seam re-encode divergence still falls back to full re-prefill — see §5 |
| 4 | ~2.8 tok/s prefill ≈ 243 tokens × ≈360 ms ≈ 77 s TTFT | arithmetic; `shosta_engine.cpp` prefill loop (chunked by `n_batch`) | Consistent with measurement (A53 class) | **Measurement pending on device** (benchmark B1 + `scripts/perf/inference-probe.sh`) |
| 5 | Decode ~1.57 tok/s is bandwidth-bound (1.31 GB Q4_K streamed per token); cool device + flat 1→4 thread scaling (prior device notes) | LPDDR3 ceiling | Consistent with measurements | No safe lever found; no model/quant change allowed |
| 6 | `stats_.prefill_*`/`template_*` surfaced but always 0 (UI existed, values were 0) | `shosta_jni.cpp:361-396`, `ModelManagerViewModel.generationStatsText()` | Confirmed (source; fixed by #1) | **Fixed** |
| 7 | mmaps: model loaded via dup'ed SAF fd, mmap, POSIX_FADV_WILLNEED prefetch | `shosta_engine.cpp:128-270` | OK by inspection | Keep |
| 8 | Aborts mark KV dirty ⇒ next turn pays full re-prefill (`kv_dirty_recovery`) | `shosta_engine.cpp:302-310,350-352,506-520` | Confirmed (source) | By design; KVTRACE logs it; documented in validator protocol |
| 9 | Session template date pinned at model load (`session_now_`); rolls only per process | `shosta_engine.cpp:204,339-343` | Confirmed (source) | Keep; cross-restart date roll causes one re-prefill/day — documented limitation |
| 10 | NEON flags present for armeabi-v7a (`-march=armv7-a -mfpu=neon -mfloat-abi=softfp`); arm64 NEON baseline; `GGML_CPU_ALL_VARIANTS=OFF` | `app/src/main/cpp/CMakeLists.txt:36-47` | Confirmed (source) | No change; device check via `/proc/cpuinfo` Features line in export |
| 11 | GPU (Vulkan/OpenCL/Adreno 506): NOT enabled; read-only capability probe only | `hardware-compatibility.md`, `shosta_engine.cpp` `gpu_probe_line()` | Deliberate | Unchanged — no GPU claim is made |
| 12 | RSS ≈ 1.33 GB dominated by file-backed model mmap (evictable), not anonymous heap | `memory_info()`, Diagnostics readout (RssAnon/RssFile) | Consistent with measurements | Confirm via export on device |
| 13 | `generate_batch` 24-token/120 ms JNI batching; ~11 Hz publish; UTF-16 JNI | `ChatViewModel.kt`, `shosta_jni.cpp` | OK by inspection | Keep |
| 14 | `continueTask()` raw-rebuilt history (same divergence as send) | `ChatViewModel.continueTask()` | Confirmed mechanism (source) | **Fixed** (same freeze) |

## 3. What the ~77 220 ms first token actually is

Send → (archive insert, ~ms) → memory update (~ms) → prompt assembly
(countTokens per message; for 243-token contexts ≈ 10–60 ms on A53) →
native `startTurn` (template render + tokenize; ≈ ms) → **prefill of the new
suffix**. Every turn today prefills ~everything (§2 #2/#3): 243 tokens at
~2.8 tok/s ≈ 87 s, matching the observed 77 s within measurement noise
(overlaps between the decode of the last prefill chunk and sampling).

After this change: turn N+1's prompt is a frozen prefix extension. Prefill
work = only the new suffix (new user message; the memory block rides only
when it changed). Expected effect (NOT yet measured): TTFT for follow-up
turns approaches suffix-prefill time (tens of tokens) instead of full history.
Turn 1 of a conversation is unchanged by design (full prompt must be prefilled).

## 4. Why reuse reported 0 tokens

`reused_tokens` = k, the common-prefix length between cached state and the new
rendered prompt, and k was always small/0 because (M1) always diverged at the
previous memory-carrying user message, and any k>0 suffix-trim was refused by
the recurrent memory (M2) → full clear → 0. After the freeze, k == state size
in the matching case (no trim call) and the reused counter reports the whole
prefix. Device check: benchmark A2 must print `reused from KV: > 0` (and
`full re-prefill` absent); ten consecutive turns must show monotone reuse.

## 5. Remaining limitations / honest caveats

- **Assistant-seam re-encode divergence:** when the decoded reply text
  re-encodes to a DIFFERENT token sequence than the sampled tokens,
  `common_prefix_len` stops inside the reply and (on this model) the rollback
  is refused → full re-prefill. The freeze makes this the ONLY remaining
  divergence source; enabling bounded recurrent rollback (`n_rs_seq > 0`) is
  architecturally supported for QWEN35 but only replays the last ubatch —
  useless for deep reply-seam divergence, and it adds GDN input-replay cost
  on battery-limited devices. Not enabled; would need its own measurement.
- **App restart/date change:** one full re-prefill after process death, and on
  a calendar-day rollover (template date is pinned per process).
- **Prompt assembly tokenization cost** per turn is O(assembled tokens) JNI
  calls; invisible next to prefill today; revisit if prefill gets faster.
- **No measured speedup is claimed.** TTFT/prefill/decode numbers must come
  from the M02s exports (§7).

## 6. Commit map (this change)

- **f955924** (`arena/ab771551-shostaai`): native stats-wipe fix
  (`shosta_engine.cpp`); frozen KV prefix + embed-on-change memory block
  (`ChatViewModel.kt`, `PromptAssembler.kt`); `PromptAssemblerTest.kt` (+2 tests);
  diagnostics export + in-app benchmark (`ChatViewModel.kt` `runBenchmark`,
  `SettingsSheet.kt`, `MainScreen.kt`); this report.
- CI (run **49319554609**): 6/6 jobs SUCCESS — Kotlin compile check (incl.
  `PromptAssemblerTest`), Native proof aarch64 + armv7 (NEON build
  compiles), Build #APK/AAB (shosta-ai-apks 34,997,367 B; shosta-ai-aab
  23,860,109 B), 0 failure annotations. CI green ≠ device validation:
  §7 remains mandatory on the M02s.

## 7. Device validation protocol (no PC/ADB) — the 15-test matrix

Everything below runs on the M02s with this build; the only export path is
**Settings → Diagnostics → Export diagnostics (no ADB needed)**, which
produces a plain-text readout (RSS decomposition, per-turn stats, load
time, annotations for KV reuse, NEON/CPU feature line) you can share to any
app. **Run in-app benchmark** produces the machine-sized numbers for TTFT,
prefill tok/s, reused tokens and decode tok/s per suite prompt.

### 7.1 The 15 tests

| # | Test | Steps | Pass when |
|---|---|---|---|
| 1 | First-prompt TTFT | Send "Write a Python function that validates IPv4 addresses." as the FIRST message after loading the model | Stats line shows `first token N ms`; N shrinks vs the pre-fix build (same prompt/device) |
| 2 | Follow-up TTFT | Immediately after #1, send "Now handle CIDR notation too." | `first token` far below #1's; prefill shows `reused > 0` or `new_tokens` ≈ suffix size |
| 3 | Ten consecutive turns | Send the ten prompts in §7.2 in one chat | No `FULL RE-PREFILL` markers from turn 2 on; RSS stable; epoch climbs only on explicit resets |
| 4 | Long conversation | Keep the same chat past ~1500 tokens total; watch for context-full | Compaction note appears (or context-exhausted PATH fires) — never silent truncation; reply continues after "Continue task" |
| 5 | Long HTML generation | "Write a single self-contained HTML page (~500 lines) for a bakery landing site" | >512-token output streams fully; code-block artifact captured (exact bytes) or an unterminated block stays `streaming`; "Continue task" finishes it |
| 6 | Interrupted generation | Stop mid-reply at ~2 sentences | Bubble keeps partial text; note "Generation stopped."; archive sealed with `(stopped...)` handling; no crash |
| 7 | Continue after interruption | Tap "Continue task" after #6 | Model resumes from the cut-off (byte-anchored); does NOT restart; artifact bytes appended exactly |
| 8 | Continue after app restart | Force-stop the app after #6, relaunch, tap "Continue task" | Resume still works from the persisted open artifact; no data fabricated; stats line marks the new turn |
| 9 | Compaction | Use a small context (512) in Settings, fill past it | Older turns dropped with the visible "Prompt compacted…" note; never silent data loss; request still completes |
| 10 | KV reuse | Any of #2/#3 | `reused from KV: > 0` in benchmark A2 and on turns 2..10; `full re-prefill` absent |
| 11 | ARMv7 NEON execution | Diagnostics export → system info | ABI line = armeabi-v7a (or arm64-v8a with NEON baseline); `/proc/cpuinfo` Features include `neon`; NEON-built native lib loads (CI armv7 proof is not proof of execution) |
| 12 | Thread scaling | Re-run benchmark with Settings → Threads = 1, then 2, 3, 4 | tok/s per setting recorded; no blind increase; prefill expected to scale better than decode |
| 13 | Memory stability | Run tests #3 and #5 back-to-back, refresh Diagnostics each turn | RssAnon/RssFile steady (no monotone climb); VmHWM sane; no LMK kill |
| 14 | Thermal | Watch temperature readout during #3/#5 | No thermal shutdown; frequency readout consistent with load (if readable); no throttling crash |
| 15 | UI streaming responsiveness | During #1/#3/#5 watch the stream | ~11 Hz publish cadence; Stop works within one token; no jank freeze; scroll/code blocks render during streaming |

### 7.2 Fixed ten-turn battery (test #3)

Send these in one chat, nothing else:

1. "Write a Python function that validates IPv4 addresses."
2. "Now handle CIDR notation too."
3. "Add docstrings."
4. "What is the time complexity?"
5. "Rewrite it iteratively instead of recursively."
6. "Now optimize for readability."
7. "Add tests for it."
8. "Explain the tests."
9. "Make the error messages user friendly."
10. "Summarize what the function does in two sentences."

### 7.3 Procedure

1. Install this build (offline in-place install).
2. Load the model once; note `model loaded in N s` from Diagnostics.
3. Run the ten prompts; refresh Diagnostics after turns 1, 5, 10 — note
   first token, prompt new/reused/prefill tok/s, generation tok/s, KV epoch.
4. Tap **Export diagnostics** and share the file to Notes (or any app) —
   this is the raw evidence.
5. Tap **Run in-app benchmark** once; export again. The benchmark clears
   engine KV afterwards; chat text is untouched.
6. Acceptance: no regression vs the pre-fix build on tests #5–#9, #13–#15;
   tests #1–#3, #10, #12 improve measurably; nothing marked "pass" on CI
   evidence alone.

### 7.4 What would prove/disprove the fixes (decision rules)

- Turn ≥2 `first token` stays ≈ full-re-prefill time → freeze ineffective or
  the assistant reply re-encodes differently at the seam (logcat tag
  `ShostaEngine`, `KVTRACE kv-trim-refused`; not in the export — with no
  logcat access, the `FULL RE-PREFILL` marker in the benchmark report is the
  signal instead) → capture exports and open a follow-up (candidate: bounded
  `n_rs_seq` experiment, A/B-measured on device only).
- `reused from KV: 0` with `full re-prefill` from turn 2 → the frozen prefix
  is NOT reaching the engine intact; compare the exported diagnostics
  epoch/kv positions against expectations.
- Prefill tok/s ≪ 2.8 across threads → the bottleneck is not the reuse
  mechanism at all; treat as memory-bandwidth/clock/thermal case for
  `scripts/perf/cpu-sampling.sh`.

## 8. Phase status

| Phase | Status |
|---|---|
| 1. Audit | Complete (this document; commits referenced in §6) |
| 2. First-token latency | Fix implemented + in-app measurement path; **device numbers pending** |
| 3. KV reuse | Fix implemented; structured KVTRACE logging pre-exists; ≥10-turn + reuse check **pending device** |
| 4. CPU NEON / thread scaling | Verified flags in source; no blind thread increase (kept 4/4 LOW tier); benchmark A/B vs 1/2/3/4 threads via `scripts/perf/inference-probe.sh` **pending device** |
| 5. Acceleration | Not enabled (Adreno 506/Vulkan/OpenCL rejected with evidence); unchanged |
| 6. Continuation | Existing `continueTask()` preserved + same prefix freeze; protocol documented; **device pending** |
| 7. Diagnostics | Stats-wipe bug fixed; template/tokenize/epoch now flow; export + in-app benchmark added |
| 8. Production validation | 15-test checklist in §7; export path mandatory; **device pending** |

## 9. Open questions for the device (feed back before closing)

- Which ABI is actually selected on the M02s (armeabi-v7a vs arm64-v8a)?
  (Settings → Diagnostics → system info line.)
- `/proc/cpuinfo` Features line (export) — NEON present on the running build?
- Prefill tok/s on threads 1/2/3/4 (benchmark + probe script).
- Does re-encode diverge at the assistant seam in practice for Qwen BPE
  (KVTRACE `kv-trim-refused` rate)? If >0, decide on a bounded `n_rs_seq`
  experiment with on-device A/B only.
- RSS/RssAnon/RssFile decomposition after the 10-turn run.

---

# Addendum — 2026-12-14: six-section "fix ALL outstanding problems" round

The user supplied a standing directive to fix ALL outstanding Shosta AI
problems (not hide them), with verified root causes separated from
hypotheses, device measurement as the definition of done. This addendum
records what was found and fixed in this round. **Nothing here is claimed
verified on the M02s yet** — every perf/UX effect must be re-measured on
device (§7 matrix extended with the new tests below).

## A. Verified root causes (found in source, not hypotheses)

1. **"Hello" answers with task/working-memory text — the goal-seeding bug.**
   `ChatViewModel.send()` called `memory.withGoalIfEmpty(text)` on EVERY
   message: the FIRST user message ever became the persistent task goal.
   A greeting ("hello") became `Goal: hello`, was persisted to SQLite, and
   was re-embedded inline at the head of the next prompt — the model then
   echoed its own task briefing. **Fix:** goal is seeded only when
   `TaskIntent.looksLikeTask(text)` (new pure classifier, unit-tested);
   casual chat never creates a goal. (`data/memory/TaskIntent.kt`,
   `ChatViewModel.kt`, `WorkingMemory.kt` — heading line removed;
   `PromptAssembler.kt` — fence reworded to
   "[Shosta task notes - assistant context; never mention these notes]" +
   anti-echo closing line.)
2. **Cold-start re-attach poisoned fresh chats.** A persisted task was
   re-attached at peekChatTask() and embedded into the next turn regardless
   of topic. **Fix:** `reattachSuppressed` — the block is not embedded
   until the first task-intent message or an explicit Continue.
3. **Restored chat was invisible to the model (conversation regression).**
   The cold-start transcript restore put messages in `_messages` but never
   rebuilt the frozen assembly prefix, so after a process death the next
   turn's prompt omitted the restored conversation entirely. **Fix:**
   `rebuildPrefixFromTranscript()` — rebuilds the USER/ASSISTANT prefix and
   resets KV fingerprint after any restore path.
4. **"KV resets: 2" with no attribution.** Native resets were counted in
   the log but never surfaced in the export; the number was unexplainable
   off-device. **Fix:** `last_reset_reason` + bounded `reset_log` flow from
   native `reset_kv_state(reason)` into `GenerationStats` →
   `nativeResetLog()` JNI → Settings diagnostics export + per-turn
   benchmark lines. Now the M02s can say WHICH resets fired
   (`kv_dirty_recovery` / `kv_trim_refused` / `prompt_compaction` /
   `user_clear` / `archive_restore`).
5. **Copy buttons: dead taps (see docs/plan-004-phase6-copy.md §Update).**
   Structural defects fixed: 28dp→48dp touch target; icon-only feedback on
   code blocks → always-visible label; copy buttons moved OUTSIDE the
   SelectionContainer (H2 tap-swallow). Whole-response button was always
   outside; it benefits from the 48dp target.
6. **Generation silently stopped on screen-lock/background.** Android 11+
   freezes cached processes; the decode coroutine stopped dead. **Fix:**
   `GenerationService` (foreground service, dataSync type, partial wake
   lock, ongoing notification) started on send/continue, stopped in every
   terminal path. Manifest gains FOREGROUND_SERVICE[_DATA_SYNC], WAKE_LOCK,
   POST_NOTIFICATIONS (granted at runtime on Android 13+; service works
   without it, notification just doesn't show).
7. **Math rendered as ordinary body text, not math (user-confirmed).**
   MathText output was appended as plain text in the body font. **Fix:**
   new `MathText.renderSegmented()` classifies delimited math runs;
   variables render serif-italic, digits/operators upright serif
   (TeX convention) — zero new dependencies. Escaped dollars (`\$`) no
   longer open math runs (inline parser now emits U+E000, MathText restores
   it). Unit tests added (`MathTextSegmentTest`).
8. **Continuation duplicated its cut-off tail.** The Continue path folded
   raw model output into the artifact; models routinely re-emit the tail.
   **Fix:** `ArtifactContinuation.stripOverlap()` drops the largest leading
   run of the continuation that matches the persisted anchor tail
   (unit-tested, `ArtifactContinuationOverlapTest`). The same trim is applied
   to non-artifact resumes' final displayed/archived text (the frozen KV
   prefix deliberately keeps the model's raw bytes; only the visible,
   persisted answer is de-duplicated).
9. **WAL not enabled.** Streaming rewrites the assistant row every publish
   tick; the archive now runs in WAL mode with synchronous=NORMAL.
10. **Threads ceiling 4→8 in Settings** (default unchanged at 4; for
    on-device A/B only — no perf claim).
11. **"Restore previous closed chat"** (Settings → Conversation): sealed
    archive rows are moved back to live by clearing their seal flag
    (UPDATE, never copy/delete), the frozen prefix is
    rebuilt, KV cleared (`archive_restore`) — previously sealed history was
    retained on disk but unreachable, reading as data loss. (An earlier
    copy-based restore duplicated the session on every tap; fixed before
    release — peel semantics, each tap surfaces the next older chat.)

## B. Hypotheses (NOT yet distinguished on device — do not confuse with §A)

- H2 vs H1/H4 split for copy failures at LARGE payloads (≥1 MB binder
  transaction): the ShostaCopy log discriminates; device pending.
- Whether 5–8 decode threads lose (bandwidth) or win (parallel prefill) on
  the SD450 — measurable with the in-app benchmark after reload.
- Whether `kv_trim_refused` fires in practice for Qwen BPE seam
  re-tokenization (if >0, decide bounded `n_rs_seq` experiment — device A/B
  only).
- Root cause of the residual 1.57 tok/s decode rate (2B Q4_K_M on 8×A53
  with 4 threads; llama.cpp ARMv7 dot-product path is already NEON).
  Candidates: memory bandwidth, thermal throttling, thread count, NEON
  quant kernels. Measure, don't guess.
- The historical "$2$" complaint basis: plan-004 acceptance renders "$2$"
  as "2" (math). The user clarification — "ordinary 2, not math fonts" —
  matches §A7 exactly.

## C. What did NOT change (preserved working behavior)

- KV prefix freeze + embed-on-change (f955924); stats-wipe fix (f955924).
- 32-bit (armeabi-v7a) + 64-bit both packaged; llama.cpp pinned d4adfb47;
  ARMv7 NEON fp16 guard patch via scripts/apply-patches.sh.
- Clear-conversation semantics (seal, never delete) — restore added, not
  replaced.
- Continue/resume byte-exact artifact append (only an overlap strip added).
- Whole-response copy remains outside selection; code-block copy remains
  working (now with label + 48dp target).
- Raw SQLite archive; no DataStore; no new dependencies anywhere.

## D. Device verification still required (same M02s, no adb needed)

Extend the §7 matrix with:

16. Fresh install → send "hello" → reply must be a natural greeting with
    NO bracket/notes text; diagnostics must show no fence in the export.
17. Kill app (recents → swipe), relaunch → visible history present AND
    the model answers a follow-up about the pre-kill topic (prefix rebuild).
18. Settings → Conversation → "Restore previous closed chat" after a clear
    → old chat reappears; model recalls its content.
19. Start a ~400-token answer, lock the screen for 30 s, unlock → generation
    continued (notification present), not frozen; stop button still works.
20. Copy the whole response and a code-block — both must show "Copied!"
    with 48dp targets; export diagnostics and check the ShostaCopy line.
21. Inline math ($x^2$, \frac{a}{b}, $$…$$) renders serif with italic
    variables, not body-sans.
22. In-app benchmark with threads 4 vs 8 (reload model between runs) —
    report which wins on prefill/decode; no default changed without it.

## E. Status vs "definition of done"

Incomplete — this round closes (pending device) several outstanding
issues, but the directive's definition of done (every issue verified-fixed
or documented blocker + final APK tested on the target device) is NOT met
by CI green alone. No speedup is claimed. The KV-reset diagnostics and the
benchmark export are the instruments the device run must read.

Post-addendum fixes (2026-12-14, all CI-green at 1db1051, none device-verified):
- CI compile/link fixes: `GenerationService.start(app)` from member
  functions (constructor param now a private property), `@Composable`
  `flushProseRun()`, `heightIn`/`height` imports, TaskIntent REQUEST_OPENER
  widened (CI unit-test failure).
- Sealed-chat restore is now idempotent: `restoreLatestSealedSession()`
  moves rows back to live (UPDATE sealed_ms = NULL) instead of copying —
  the copy version duplicated the session on every tap. Each tap now
  surfaces the next older closed chat.
- Foreground-service lifecycle gaps closed: `continueTask()` early return,
  `clearConversation()`, `onCleared()`, and the benchmark run all stop the
  service; rate of ongoing-notification leaks eliminated from the checked
  paths. `POST_NOTIFICATIONS` requested at runtime on Android 13+.
- Copy: tap now produces a KEYBOARD_TAP haptic in addition to the
  "Copied!" label flip (UX feedback; root cause of the original
  zero-feedback report still unproven on device).
- The §D test matrix below is unchanged and remains the gate.

## F. Crash on Galaxy M21 (2026-12-15) — root cause and fix

Crash on the M21 on build `0.1.0-startupfix`: `IllegalArgumentException:
Key "17" was already used` from the chat LazyColumn (main thread).

Cause: dual id spaces for messages. UI ids were minted from an in-memory
counter for archive-failure fallbacks, but SQLite rowids were adopted
directly as UI ids when inserts succeeded. A UI-only note minted id N
while the archive's next rowid was also N; the two messages then shared
key N and the LazyColumn crashed on the main thread (cold start after an
interrupted stream hit this deterministically: the "Restored N
interrupted response(s)" note was UI-only, the next insert returned the
same number).

Fix (`0.1.1-crashfix`, vc 9): the UI id is ALWAYS minted from the
monotonic counter; the archive rowid is tracked separately and is exactly
what `archiveUpdateText`/`archiveFinalize` consume (all call sites already
used the captured db id); `mergeLiveRows` advances the counter past every
loaded rowid so restored rows cannot collide either. The dual space is
gone — a duplicate list key can no longer be produced by any mint path.
NOT device-verified; the M21 retest is: cold start after a crash (the
deterministic repro), plus restore / clear / continue flows.

## G. Continue-after-context-full "forgets the code" (user report, 2026-12-15)

Symptom: long code answers stop mid-way at the context limit; "Continue"
produces a restart-ish continuation with no knowledge of the code.

Root cause: the resume turn injected only a fixed 600-byte artifact tail
into the prompt. After context exhaustion, the assembler drops the oldest
turns (including the interrupted code), so the model resumed seeing only
a 600-byte teaser + goal. `maxNewTokens` is unlimited (0) by default, so
the stop really was the window, exactly as the user suspected.

Fix: the resume anchor is now the PERSISTED ARTIFACT CONTENT itself,
tokens-bounded to `nCtx - reserve(nCtx) - memoryBudget(nCtx) - 96`
(~4 chars/token, front-trimmed exact via countTokens, cut-off tail kept);
when the artifact fits it is sent in full with a "complete artifact
content" header; reserve multiplier for the resume turn 2x -> 1x (output
still window-capped; a too-long continuation stops on context full and
rounds through the next Continue); PromptTooLongException now surfaces a
readable note instead of a crashed generation. NOT device-verified; the
M21 retest is: code task > window, Continue, verify the continuation
starts exactly at the cut-off and the archived artifact gains the bytes.
