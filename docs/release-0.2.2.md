# Shosta AI 0.2.2 — crash-fix and robustness sweep

Date: 2026-12-26 · Version: 0.2.2 (vc 12)

## What changed

### Fixes

- **HistoryDrawer crash (`IllegalArgumentException: invalid weight`)** — the
  empty-state `Box` used `weight(0f)`, which is not legal in Compose. The row
  now weights the content with a real constraint. Reported on build
  `0.1.0-startupfix` (crash 2026-12-25 16:23:05). Fix:
  `ui/HistoryDrawer.kt`.
- **TranscriptDb: `switchToSealedSession` could sweep the live chat into the
  archive** — the live seal ran before the target batch was verified to
  exist; a stale/double-tapped/already-restored drawer entry silently moved
  the user's live conversation into the archive while the UI reported
  "That archived chat is empty." The switch is now pre-flighted (target
  existence check), runs seal+unseal in one transaction, and picks a fresh
  seal timestamp strictly ahead of the target's, avoiding collisions with
  any existing sealed batch. Regression test:
  `app/src/test/java/ai/shosta/app/data/archive/TranscriptDbHistoryTest.kt`.
- **Crash diagnostics reported a phantom version** — the crash report (and
  the dialog title) hardcoded `0.1.0-startupfix` while the app shipped
  0.2.1/vc 11. Both now read `BuildConfig.VERSION_NAME` / `VERSION_CODE`,
  and Gradle `buildConfig` generation is enabled.
- **`ModelManagerViewModel.dismissError()`** — dead conditional (both
  branches produced `NotInstalled`); simplified.
- **Stale "survives uninstall / shared storage you pick" copy** in the model
  setup dialog — contradicted the app-managed default download path
  (app-managed storage is removed on uninstall). Copy corrected; the SAF
  "Find Existing AI Brain" escape hatch is documented instead.

### Hardening (no behaviour change intended)

- `historySessions()` now suspends onto the IO dispatcher — the history
  drawer previously ran SQLite on the main thread from a composition
  effect.
- Streaming-hot-path regex/pattern objects are built once and reused
  (Markdown parser table-separator + list markers, MathText inline/body
  predicates, CodeHighlighter keyword matchers, CodeBlockTracker fence
  matcher), instead of per call.
- Markdown inline links: only `http(s)` URLs are launched; `file:`,
  `intent:`, `javascript:` etc. stay inert (model output is untrusted
  input).
- Markdown tables: column alignment hints (`:--`, `:-:`, `--:`) are now
  rendered.
- `WorkingMemory` decision extraction requires an explicit first-person/plural
  commitment marker instead of a bare `use` / `let's`, so casual chat no longer
  pollutes the decision list.
- `PromptAssembler` output-reserve can no longer go negative on small
  `n_ctx` configurations (a negative reserve would have *widened* the
  transcript budget).
- `ModelRepository` / `VoicePackManager`: `!!` force-unwraps removed.
- `GenerationService`: a failed foreground-service start is now logged
  (visible in logcat) instead of swallowed silently.
- `MainScreen`: the free-space readout in the model-setup overlay is
  refreshed per composition instead of frozen by `remember {}`.
- `ChatViewModel.runBenchmark`: an overflowing benchmark turn now stops
  with a clear, actionable `CONTEXT_OVERFLOW` line (and clears KV), instead
  of surfacing as a generic "benchmark failed" crash-looking message.

## Verification status

**CI-validated only.** Compile/unit tests (incl. new Robolectric
`TranscriptDbHistoryTest`) and the APK/AAB build run in GitHub CI on the
`arena/f34a87d0-shostaai` branch. The crash fixes and the benchmark path are
**not yet confirmed on a physical device**; the HistoryDrawer crash
reproduces only in the UI path and the native engine paths are untouched.

Docs drift note: `AGENTS.md` version line updated to 0.2.2 (vc 12).
