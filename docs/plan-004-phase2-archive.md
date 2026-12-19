# Plan 004 — Phase 2: Layer A transcript archive + Layer D task/artifact state (2026-12-03)

**Status: implemented on branch; DB code compiles only under CI; needs M02s verification.**
Nothing in this phase touches inference behavior.

## Architecture decision: raw SQLite, not Room, not DataStore

- DataStore is unsuitable for growing per-message text (plan says so; agreed: it is a
  key-value/small-blob API with no ordered query, no transactions across messages).
- Room would add KSP/compiler plugin complexity to a proven, minimal build and ~200 KB of
  runtime for zero user-visible benefit at this schema size. Raw
  `android.database.sqlite.SQLiteOpenHelper` gives the same durability with **zero new
  dependencies**, which keeps the ARM32/ARM64 CI story and the offline guarantee untouched.
- File: `shosta_archive.db` (app-private), schema v1, 6 tables.

## Layer A — transcript archive (`TranscriptDb`, `transcript_messages`)

- `insertMessage(role, text, finalized)` — **user message is written the moment send is
  accepted** (before any inference); assistant placeholder (`finalized=0`) is created at the
  same time, so a crash mid-stream leaves a recoverable partial.
- Streaming text is rewritten on every UI publish tick (`updateMessageText`), and the final
  text is stored at turn end / error / abort (`finalizeMessage`). What the user saw is what
  is stored — byte-for-byte UTF-16.
- **Nothing is ever deleted.** "Clear conversation" seals the live rows (`sealed_ms`) and
  opens a fresh live view; sealed bytes persist in the file.
- **Restore after restart**: `ChatViewModel.init` seals interrupted streams
  (`sealInterruptedStreams`), loads live rows in id order, merges (not replaces) with anything
  sent while restore was in flight, and seeds the UI. Restored partials are shown with an INFO
  note ("Restored N interrupted response(s)").
- Persisting model "Continue" prompts is out of scope by design: INFO notes such
  "Context limit reached..." ARE archived (they are part of the transcript record); the
  internal assembler payload is not a user-visible message and belongs to Phase 3.

## Layer D — task/artifact state (`ArtifactLedger` pure JVM + `ArtifactStore` + 5 tables)

- `tasks(goal, kind, status, ...)` — one task per long-running job (e.g. "bakery website").
- `artifacts(task_id, name, kind, bytes_total, sha256_hex, status)` — exact cumulative bytes
  and overall SHA-256; **a summary is never a substitute for the bytes**.
- `artifact_segments(artifact_id, seq, content, byte_count, sha256_hex)` — the bytes
  themselves, one row per streamed segment, plus per-segment hash. Reassembly
  (`loadArtifactContent`) is exact.
- `task_checkpoints(task_id, label, byte_offset, after_segment_seq, sha256_hex)` —
  structural checkpoints (`</head>`, `</body>`, …) recorded with the **exact byte offset**
  and a SHA-256 of the exact prefix (the running digest is cloned at the marker, never
  recomputed fuzzily). Markers straddling segment boundaries are detected via a 31-char
  carry window. Checkpoints are navigation for Phase-4 resume ("restart from the last
  complete construct"), never a replacement for content.
- `task_state(task_id, json)` — slot for the compact working memory (Phase 3); the table
  exists now so schema v1 doesn't migrate.
- `ArtifactStore.begin/appendSegment/checkpoint/finish/loadArtifactContent` is the API the
  Phase-4 `continueTask()` path consumes. `verifyReassembled()` recomputes bytes + SHA-256
  from persisted segments and compares against the stored summary — real verification,
  not a heuristic.
- `ArtifactLedger` is pure JVM and unit-tested (`ArtifactLedgerTest`, 12 tests): multipart =
  concatenated hash, UTF-8 byte exactness (Bengali/emoji), straddling checkpoints,
  prefix-exact checkpoint digests, idempotent finish, segment ordering.

## What the user sees

- Generation behaves exactly as before; an INFO note appears only when restore recovers an
  interrupted response.
- Settings → diagnostics now includes: `Archive (shosta_archive.db): N live + M sealed messages …`.

## Deliberate non-goals for this phase

- No resume/"Continue" UX yet (Phase 4). No working-memory assembly yet (Phase 3).
- Native context-overflow fallback STILL in place — it is removed only when the transcript
  archive + working memory can actually take over (Phase 3), never before.
- The DB is app-private; no export UI yet. Sealed rows accumulate until "clear" — this is
  the mandated "never deleted" archive; a bounded prune policy needs a product decision.

## Risks / notes

- Every DB write is wrapped in `runCatching` + `Log.e("ShostaArchive", …)`: an archive
  failure NEVER takes down chat generation (stability > bookkeeping), and the support
  diagnostics surface the error text instead of hiding it.
- Restored assistant messages participate in model history exactly as live ones.
- Model KV after restore is empty by definition — the first turn after a restart re-prefills
  once; KVTRACE lines (Phase 1) make that visible instead of mysterious.
