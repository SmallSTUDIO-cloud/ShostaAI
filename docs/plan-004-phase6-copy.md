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

---

## Update (2026-12-14, directive round): H2 root cause + structural fix shipped

The user confirmed on device: **tapping copy produced NO feedback at all** —
no "Copied!" label, no check-mark swap, no "Copy failed". That pattern rules
out H1 (an exception would have shown the failure label the phase-6 build
already renders) and fits H2/tap-miss:

Verified defects found in source (not hypotheses):

1. **28dp touch target.** `CopyIconButton` used `.height(28.dp)` — half the
   48dp platform minimum. Misses were routine on a dense list, and a miss
   looks exactly like a dead button. Fixed: `.heightIn(min = 48.dp)`.
2. **Icon-only feedback on code blocks.** The code-block button passed
   `showLabel = false`, so the "Copied!" text never appeared; the only signal
   was an 18dp icon swap. Fixed: label always shown.
3. **Copy buttons lived INSIDE the SelectionContainer.** The code-block
   header button sat inside the assistant bubble's one selection container.
   While a text selection is active, single taps landing on the container
   are consumed to dismiss the selection — the button never fires. Structural
   fix (deterministic, not a workaround): the code-block header (with its
   copy button) is now OUTSIDE any selection container; the code text alone
   is selectable. Prose blocks share one SelectionContainer per contiguous
   run; the ChatScreen-level SelectionContainer wrapper was removed.
4. The whole-response copy button was and remains outside selection.

Still open (needs device): H1 vs H4 split at large byte sizes — the
`ShostaCopy` log lines now discriminate them (`I/copied N bytes` vs
`W/clipboard.setText failed; bytes=N`). The 15-test Phase-8 matrix
(docs/directive-001-root-cause.md §7) covers this. No device measurement has
been run yet; the fix above is structural and its effects must be re-measured
on the M02s.
