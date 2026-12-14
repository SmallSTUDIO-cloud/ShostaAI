# Plan 004 — Phase 4: Artifacts from streaming output + "Continue task" (resume)

Status: implemented + CI GREEN on the branch (run 49271311473, f21a18d: Kotlin compile,
APK+AAB for both ABIs with embedded-ELF verification, native proofs armv7/aarch64,
model-spec, UTF-8 host tests — all 6 jobs). Device behavior on the M02s is NOT yet verified.
Commits: 541efe0 (phase 4), 11966d1 + f21a18d (unit-test compile fixes)

## What ships in this phase

1. **Streaming artifact capture (Layer D).** `CodeBlockTracker` parses the
   token stream incrementally and emits each fenced code block as soon as its
   closing fence arrives. Completed blocks ≥ 120 chars are persisted as
   exact-bytes artifacts (`ArtifactStore`) attached to the conversation's
   `chat` task (no per-artifact tasks are created). Interrupted blocks
   (user stop, context exhaustion) are persisted as `status=streaming`
   artifacts with the partial bytes — never discarded.

2. **"Continue task" button (explicit, per plan).** Visible in the input bar
   when there is something to resume (interrupted stream with a recorded
   next action, an open artifact, or a context-exhaustion turn) — survives
   process death because the open-artifact state is re-derived from SQLite
   at cold start. Tapping it archives a visible user turn
   ("Continue the task from where you left off."), never deletes or mutates
   archived bytes, and continues the work.

3. **Byte-exact resume anchor.** The resume prompt injects the persisted
   artifact's running SHA-256 and the exact last 600 bytes (`<<<CUTOFF_TAIL`),
   or — when the cut-off content is prose, not an artifact — the tail of the
   interrupted assistant message. The model is instructed to resume from the
   very next character.

4. **Continuation folded back into the same artifact.** Resume output is
   appended to the ORIGINAL artifact (`appendBytesToOpenArtifact` — seq,
   per-segment hashes and running byte total recomputed from SQLite, correct
   across cold starts). `ArtifactContinuation.strip` removes a repeated
   opening fence and everything from the first closing fence onward; only raw
   model bytes are ever appended (UI placeholders such as
   "(stopped before any output)" never reach the artifact). On `done` the
   artifact is marked complete and its overall SHA-256 is recomputed over the
   exact reassembled bytes. On abort the artifact stays open and the next
   Continue resumes from the new tail.

## Exactness invariants (testable, some unit-tested)

- Artifact bytes = concat of `artifact_segments.content` in seq order; UTF-8.
- Artifact SHA-256 = sha256(concat of segment bytes). `ArtifactLedger`
  (in-memory, used at capture time) and `TranscriptDb.artifactRunningSha256`
  (recomputed from SQLite, used at completion/verification time) implement the
  same digest construction. `verifyReassembled` round-trips capture→reassemble.
- Archive rows are append-only; nothing in this phase deletes or rewrites
  historical bytes. Memory artifacts list is a bounded (≤6) rolling descriptor
  set merged by artifact id.
- Resume never restates the plan or the completed prefix; the anchor is the
  exact tail, not a summary.

## Known limitations (documented, not hidden)

- A model that finishes the artifact but never emits the closing fence will
  have trailing prose appended as artifact bytes (strip has no fence to cut
  at). Exact-bytes invariant still holds — the bytes are real model output and
  the SHA matches the persisted content — but the artifact is not "clean".
- `CodeBlockTracker` treats a bare ```` ``` ```` line outside a block as an
  opening fence (CommonMark toggling). A stray fence can therefore open a
  `lang=text` artifact; it is only persisted when it closes with ≥120 bytes,
  and it is still exact bytes.
- Continuation fencing: if the model re-emits the opening fence, one leading
  fence line is dropped; an inner ` ``` ` line inside the continuation
  truncates the artifact append. Rare for HTML/CSS/MD artifacts; documented.
- Artifact names restart at `snippet-1` after a cold start (cosmetic only;
  artifacts are keyed by id, not name).
- The resume quality itself (does the 2B model actually continue correctly?)
  is a device-validation question (M02s), not something CI can prove.
- Recording is exact for COMPLETE blocks seen during streaming; a block that
  opens and closes within one batch is still captured because the tracker
  consumes raw text before publish-time downsampling.

## Tests added (JVM, no Android deps)

- `CodeBlockTrackerTest` — split fences, unterminated blocks, multiple blocks,
  longer/shorter closing fences, blank lines, indented fences, tildes, mid-line
  backticks.
- `ArtifactContinuationTest` — fence stripping rules for resume bytes.

## Not done / explicitly out of scope

- Artifact browsing/export UI (archive is a backend concern; no UI ships yet).
- LLM-written recaps injected into the archive (memory stays deterministic).
- Verifying the resumed artifact against an external spec — we verify BYTES
  and HASH, not semantics.
