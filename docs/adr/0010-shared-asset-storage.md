# ADR-0010: Shared, persistent "Shosta AI" asset storage; verified auto-discovery

**Date**: 2026-12-03
**Status**: accepted
**Deciders**: product owner (persistent-asset-storage brief, this build round)
**Supersedes in part**: [ADR-0004](0004-app-managed-storage-one-click-setup.md) (app-specific storage as the *only* store; one-click semantics preserved)

## Context

0.2.1 stored every large asset (the Qwen brain, the 5 voice packs) in
app-specific directories, which Android deletes on uninstall. A reinstall
silently swept ~1.6 GB of verified files; the user re-downloaded everything
with no recourse. ADR-0004 rejected shared `Download/` storage because of the
permission story, but the cost is now proven to be real data loss + a broken
"offline forever" promise for exactly the user who reinstalls most often
(Bangladesh market; Android reinstalls are common). The owner asked for one
shared, persistent home for **all** large assets — brain, STT, TTS, vision
and future packs — with automatic discovery and no silent behavior changes.

## Decision

One clearly named folder on shared storage holds everything:

```
<shared>/Shosta AI/
  manifest.txt            <- line-based index (SHOSTA-ASSETS 1)
  model/ShostaAI.gguf     <- the brain (SHA-256 pinned, verified at discovery)
  voice/<pack>/...        <- STT/TTS packs (exact-size + engine load)
  vision/...              <- future vision asset slot
```

1. **Direct-path access is probe-gated, never faked.** On Android 11+ (SDK
   30+) the app uses the shared folder only when the user grants
   *All files access* (`MANAGE_EXTERNAL_STORAGE`, declared, never requested
   silently — Settings page opened only from the recovery UI on an explicit
   tap). On Android ≤ 9 the pre-existing `WRITE_EXTERNAL_STORAGE`
   (maxSdkVersion 28) covers direct paths. Android 10 (SDK 29) has no
   declared legacy flag, so there is **no direct path** — the app falls back
   to app-specific storage exactly as in 0.2.1 and says so honestly.
2. **SAF remains for import/recovery/export** (unchanged from ADR-0004). A
   user-registered `content://` brain registration is never silently
   replaced: `refreshOnStartup` auto-registers an app-managed/shared copy
   ONLY when no valid user registration exists; an unavailable registration
   surfaces a recovery chooser ("Use this copy" / "Find Existing AI Brain").
3. **Discovery on every launch, cheap.** Manifest reconcile (existence +
   size/layout) is O(manifest); the 1.3 GB SHA-256 runs at most once per
   candidate copy when no verified registration exists (fresh/reinstall).
   Verified assets are registered automatically — zero setup clicks.
4. **Manifest is an index, never a point of failure.** Line-based, corrupt
   lines dropped on parse, deduped newer-wins, tmp+rename writes, paths
   validated against traversal (`isSafeRelPath`).
5. **Integrity tiers**: brain = pinned size + SHA-256 (ModelConfig); voice
   packs = exact byte size + post-extract layout check (no upstream hashes
   exist; see ADR-0009); future assets pin per-pack specs in the manifest.
6. **No duplicate downloads**: a valid copy in the shared folder (or
   app-specific fallback) is reused; nothing is re-downloaded while a
   verified copy is present and consistent.
7. **Migration is verify-then-delete**: existing app-private brain/voice
   packs move into the shared folder on first launch after upgrade; any
   failure leaves the original untouched.

## Consequences

### Positive
- Reinstall/upgrade no longer destroys the brain or voice packs.
- One manifest gives the Settings storage UI, the downloader's "already
  present, skip download" path, and future vision assets a common index.
- Reinstall recovery is one tap (or zero taps when access was re-granted).

### Negative
- `MANAGE_EXTERNAL_STORAGE` is a sensitive permission. Google Play restricts
  it (file managers, backup, etc.). This build targets sideload/GitHub-APK
  distribution (release flow unchanged); a Play submission must either
  justify the permission or rely on the 0.2.1 fallback — called out in
  `docs/release-0.2.2.md` and here. The app works fully without the grant.
- Clearing app data no longer removes the shared copy (by design; Settings
  keeps an uninstall entry for the packs).

### Risks
- OEMs that no-op `isExternalStorageManager()` — mitigated by
  probe-before-use + `mkdirs`/writable checks + JSON-free manifest.
- Legacy-brain migration on very low storage — mitigated by size preflight
  and copy-then-verify-then-delete; failure keeps the private copy.
