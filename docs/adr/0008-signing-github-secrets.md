# ADR-0008: Production signing via GitHub Actions Secrets; committed prototype key retired

**Date**: 2026-12-23
**Status**: proposed (requires user action in Chunk 8)
**Deciders**: product owner + engineering

## Context

`signing/shosta-ci.p12` + plaintext password are committed (public by design,
sideload-only). Treat as compromised for production. The spec requires a fresh
identity, user-controlled, stored only in GitHub Actions Secrets.

## Decision

Chunk 8 delivers onboarding-grade instructions to create a one-time upload
keystore (any device the user has — including a phone), add four secrets
(`UPLOAD_KEY_B64`, `UPLOAD_KEYSTORE_PASSWORD`, `UPLOAD_KEY_ALIAS`,
`UPLOAD_KEY_PASSWORD`), and a dispatch-only CI job that builds+signs release
APK/AAB and uploads artifacts; decoded key material exists only on the ephemeral
runner and is destroyed. The committed key is never used for production and is
superseded; repository history note added to release notes (no rewrite).

## Alternatives Considered

### Alternative 1: Keep prototype key (sideload-forever)
- Why not: public "secret" cannot attest authenticity for any future Play/OTA channel.

### Alternative 2: Agent generates + commits a new key
- Why not: private key material must never enter the repo or agent output; fails §8.

## Consequences

### Positive
- Credible release identity; secrets never persisted in repo.
### Negative
- One-time user ceremony required; lost key = unrecoverable signing continuity.
### Risks
- User inability to run the steps; mitigations shipped with Chunk 8 as exact commands, or signing simply does not ship for this release and is reported as such.
