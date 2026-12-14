# Plan 004 — Phase 6: Copy buttons — reproduction protocol + hardening

Status: **reproduction NOT yet obtained on device (M02s)**. The plan forbids
claiming this fixed from code reading or CI. What landed here is (a) the
reproduction instrumentation, (b) failing-safe behavior with user-visible
feedback, (c) testability hooks — none of which change the success path.

## Symptom (as reported)

"Copy buttons work the first time; later ones fail." Exact meaning of
"later" unknown (later taps? buttons further down the list? larger texts?).

## Code audit (exhaustive — every copy path in the app)

- `ui/CopyIconButton.kt` — the only copy primitive. Two call sites:
  - whole assistant response (`ChatScreen.kt`, outside `SelectionContainer`),
  - per-code-block header (`MarkdownContent.kt`, INSIDE the assistant
    bubble's `SelectionContainer`).
- `LocalClipboardManager.current` (legacy Compose clipboard API) →
  `setText(AnnotatedString(rawString))`. No transforms, no truncation,
  exact UTF-16 bytes of `msg.text` / `block.code` (cursor stripped for
  code blocks only).
- Whole-response copy never includes the streaming cursor (cursor is a
  render-time construct only).

## Leading hypotheses (ranked) with falsification tests

- **H1 — oversized payload.** Android binder transactions are capped at
  1 MB shared; very large clipboard strings can throw
  `TransactionTooLargeException` at `setText` time. Later answers in a
  session are longer, so "later ones" would fail. The OLD code crashed or
  threw INSIDE the click lambda with no feedback and no log — indistinguishable
  from a dead button. *Falsifies/confirms:* `adb logcat -s ShostaCopy` —
  a `W/ShostaCopy ... clipboard.setText failed; bytes=…` line appears exactly
  when a long answer is copied. (Note: if it crashed the app, the plan would
  have described a crash, not a silent failure — so H1 may be wrong; H1 is
  also the only one the instrumentation can prove or refute remotely.)
- **H2 — tap interception inside `SelectionContainer`.** The per-code-block
  button sits inside the selection container; the whole-response button does
  not. *Test:* does the failure reproduce for the whole-response button too?
  If ONLY code-block buttons fail, H2 is confirmed; if both fail, H2 is
  rejected.
- **H3 — LazyColumn composition reuse.** `items()` without keys rebinds slots
  positionally; `remember { copied }` state can go stale (shows
  "Copied!" prematurely). The click lambda still fires and `setText` still
  runs, so H3 cannot block copying — cosmetic at worst.
- **H4 — clipboard permission/focus on One UI.** Stock Android blocks
  clipboard READS for background apps and shows toasts; WRITES from a
  visible, focused app are allowed on Android 12. *Test:* paste result in
  the archive after each tap — if the log shows `I/ShostaCopy copied N
  bytes` but the archive gets nothing, H4 is confirmed.

## What changed in this phase (all non-behavioral on the success path)

- Click handler now: logs `I/ShostaCopy copied <bytes>` on success,
  `W/ShostaCopy clipboard.setText failed; bytes=…` on failure; shows
  "Copy failed" (error tint) instead of silently doing nothing; never throws
  out of the click handler.
- Button carries `Role.Button` semantics and `testTag("copy:<desc>")`
  for a future Compose UI test with a fake clipboard (deps deliberately NOT
  added yet — minimal-dependency policy; add when device repro lands).
  (`onClickLabel` was tried and dropped — not available under the current
  Compose BOM.)
- `LaunchedEffect(state)` reset logic simplified (same 1.6 s semantics).

## On-device reproduction protocol (M02s, SM-M025F)

1. `adb logcat -c && adb logcat -s ShostaCopy`
2. In chat: "Write me a ~1500 word essay about the monsoon." Wait for stream.
   Tap Copy → watch log line + paste result in the archive.
3. Tap Copy on the code-block copy icon of any generated code block → same.
4. Tap Copy on the OLDEST assistant message in the list.
5. Record for each tap: bytes logged, paste result, label shown.
6. Report: which call site fails, at what byte size, with which label/log
   line. That single measurement selects the root cause (H1 size vs H2
   interception vs H4 platform) — no guessing shipped as a fix.

## Not done (blocked on device repro — by design)

- Root-cause fix (unknown until protocol runs; see H1–H4).
- Compose UI test in `androidTest` (needs ui-test-junit4 + a runner; the
  project has neither; adding unverified UI-test infra is out of scope for
  minimal-dependency policy until the repro exists to pin).
