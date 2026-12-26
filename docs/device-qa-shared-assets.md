# Device QA checklist: shared asset storage, reinstall recovery, SAF reuse

**Status: NOT YET RUN ON PHYSICAL DEVICES.** Everything here is implemented and
covered by JVM/Robolectric unit tests, but this checklist is the honest list of
what still requires a device. CI (51921510582 on 10c8b98's successor) validates
compile + unit tests only.

Legend: `PASS` = verified on device · `PENDING` = not yet run · `N/A` = cannot
be reached on this API level.

## Test personas

- **P1**: Google Play Services device, Android 11 (API 30) — primary target
- **P2**: Android 10 (API 29) — no direct path; SAF-only
- **P3**: Android 9 (API 28) — legacy WRITE_EXTERNAL_STORAGE route
- **P4**: Android 15/16 (API 35/36) — current supported versions

## Matrix A — reinstall recovery

| # | Scenario | Steps | Expected | P1 | P2 | P3 | P4 |
|---|----------|-------|----------|----|----|----|----|
| A1 | Reinstall, shared root, All files access granted | Install → setup → brain downloads → force-stop → uninstall → reinstall → launch | App discovers `Shosta AI/model/ShostaAI.gguf`, SHA-256 verifies once, auto-registers, chat ready with zero taps | PENDING | N/A | PENDING | PENDING |
| A2 | Reinstall, access NOT granted | Install → setup → download → uninstall → reinstall → launch | NotInstalled + calm copy explaining Android blocks shared access; **"Allow All files access"** button visible; NO download offered until user decides | PENDING | N/A | PENDING | PENDING |
| A3 | A2 + user grants in Settings → returns | After A2, tap "Allow All files access" → toggle on → back | On resume, app re-probes, rescans, finds brain, verifies, registers automatically; NO re-download | PENDING | N/A | PENDING | PENDING |
| A4 | Reinstall, SAF-registered brain (Advanced folder) | Install → setup via SAF folder → uninstall → reinstall → launch → "Find Existing AI Brain" → re-pick the file | Size+SHA verification passes → registered → chat ready. No re-download | PENDING | PENDING | PENDING | PENDING |
| A5 | Same, SAF folder re-picked via "Change storage folder" | After A4, Settings → Advanced → Change storage folder → pick the folder | App scans the tree: finds `ShostaAI.gguf` (or a hash-valid `.part`), verifies, registers — no download starts | PENDING | PENDING | PENDING | PENDING |
| A6 | Revoked MANAGE_EXTERNAL_STORAGE (granted, then revoked) | Setup → download → revoke in system settings → relaunch | Brain registration (file:// path) now unreadable → recovery screen: "Use this copy" is NOT offered blindly; grant button + Find Existing shown; nothing silently switched | PENDING | N/A | N/A | PENDING |
| A7 | Revoked → re-granted | After A6, re-grant → return | On resume the app rescans and reconnects the same registration (no hash re-download, at most one SHA pass) | PENDING | N/A | N/A | PENDING |
| A8 | Revoked SAF persisted permission (SAF file registration) | Setup via Find Existing → revoke persisted permission (Settings → Apps → Special → File access / or via adb) → relaunch | Recovery screen shown; Find Existing re-pick restores it | PENDING | PENDING | PENDING | PENDING |
| A9 | Android 10 (API 29), any state | Repeat A4/A5 | Direct path impossible; SAF re-pick still reuses the brain; "All files access" button is NOT shown (nothing to toggle); copy explains SAF | N/A | PENDING | N/A | N/A |
| A10 | Legacy `.part` interrupted by reinstall | kill download mid-flight → uninstall → delete nothing → reinstall → Change storage folder → pick folder | Complete `.part` is found, SHA-256 verified, promoted to `ShostaAI.gguf`, no re-download | PENDING | PENDING | PENDING | PENDING |

## Matrix B — voice packs

| # | Scenario | Steps | Expected | P1 | P2 | P4 |
|---|----------|-------|----------|----|----|----|
| B1 | Fresh download with shared access | Grant → Settings → Voice → Download | Packs land in `Shosta AI/voice/`; engines NOT loaded at startup (heap profile shows no sherpa session); first mic tap loads STT lazily; first speak loads TTS lazily | PENDING | N/A | PENDING |
| B2 | Reinstall recovery with shared access | Uninstall → reinstall (grant persisted) → launch | Packs detected at startup (`packsInstalled=true`) without engine RAM; speak/mic works on first tap | PENDING | N/A | PENDING |
| B3 | Reinstall without All files access | Uninstall → reinstall without grant → Settings → Voice → "Restore voice packs from folder" → pick `Shosta AI` folder | All five packs copied to private storage, verified, registered; no re-download; voice works | PENDING | PENDING | PENDING |
| B4 | B3 with a corrupted shared file | Flip bytes in one shared pack file → restore | That pack fails layout/SHA checks, goes to `failed` list; others restore; user told exactly which | PENDING | PENDING | PENDING |
| B5 | Engines not co-resident at startup | Fresh launch, entry to chat, no voice use | Heap/native dump shows neither ONNX recognizer nor VITS resident until first voice affordance | PENDING | N/A | PENDING |

## Matrix C — corrupt / missing assets

| # | Scenario | Steps | Expected |
|---|----------|-------|----------|
| C1 | Brain with 1 corrupted byte in shared folder | Flip a byte → relaunch | SHA-256 fails → NOT registered; honest error naming expected/actual hash; no silent fallback to a second copy unless user taps "Use this copy" |
| C2 | Brain deleted | Delete file → relaunch | Registration unreadable → recovery screen; nothing crashes |
| C3 | Manifest deleted | Remove `Shosta AI/manifest.txt` | App rescans from filesystem, rebuilds entries, no crash |
| C4 | Manifest corrupted | Append garbage lines → relaunch | Parse keeps valid lines, drops corrupt ones; app boots |
| C5 | Voice pack missing files | Delete `tokens.txt` from en STT → relaunch | Pack reported "not installed"; others intact; install offers resume/fix |
| C6 | Duplicate file in both private + shared | Complete copy in both | Shared (or per access rules) wins per BrainResolver matrix; no duplicate download |

## Known gaps / explicit non-goals of this build

1. **SAF cannot see shared storage across a reinstall by itself** — the grant
   must be re-made once per reinstall (folder pick or file pick). SAF offers
   no cross-uninstall persistence. The app makes this one tap, never zero.
2. **Voice packs need real file paths** for sherpa-onnx; SAF URIs cannot be
   loaded directly, hence the copy-based "Restore voice packs" flow (a local
   copy, not a re-download).
3. **Android 10 has no direct path at all** (no legacy flag declared); SAF is
   the only shared-storage route and it requires the one-time re-pick after
   reinstall. This is Android's restriction, not an app defect.
4. **Revoking MANAGE_EXTERNAL_STORAGE mid-verify** may abandon an in-flight
   verify; harmless — it is retried next launch.
5. `MANAGE_EXTERNAL_STORAGE` is declared for this build; Play Store policy
   treats it as restricted — a Play release would either need justification
   or rely on the app-private fallback (see ADR-0010).
