# ADR-0004: App-managed storage; one-click brain download

**Date**: 2026-12-23
**Status**: accepted (superseded in part by [ADR-0010](0010-shared-asset-storage.md) — shared "Shosta AI" folder for assets; one-click semantics unchanged)
**Deciders**: product owner (build prompt §2.1)

## Context

Current first-run requires a SAF folder pick before any download — friction the
spec explicitly removes ("A normal user should not need to choose a folder").

## Decision

Default to app-managed internal/external storage (app-specific external files
dir) with documented semantics; single primary action "Download Shosta AI".
Storage/deletion behavior explained accurately. SAF picker remains only as an
explicit "Import existing brain" recovery path and for exports.

## Alternatives Considered

### Alternative 1: Keep SAF folder for everything
- Why not: violates §2.1; harms one-click setup and retention claims.

### Alternative 2: Shared public Download/ folder by default
- Why not: weaker permission story (manage-external-storage), scoped-storage
  churn; app-managed is safer and still user-visible via Files app.

## Consequences

### Positive
- True one-click setup; no permission prompts before first chat.
### Negative
- Model files deleted on uninstall (must be documented honestly; user can re-download).
### Risks
- 1.31 GB growth of app-managed storage on low-storage devices; preflight storage check gates this (§2.1).
