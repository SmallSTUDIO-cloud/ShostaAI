# ADR-0006: Offline Bangla + English STT/TTS are first-release requirements

**Date**: 2026-12-23
**Status**: accepted
**Deciders**: product owner (build prompt §0.5, §2.5, §6 Chunk 6)

## Context

Voice is mandatory for first release; no cloud audio; Bangla and English each
need evaluation. Candidate identified in Stage A: Shruti Bengali (Apache-2.0,
29.7 MB, Cactus needle / sherpa-onnx packaging) for Bangla STT; English STT and
all TTS selections are Chunk-6 deliverables with their own comparisons.

## Decision

Chunk 6 MUST integrate offline STT (BN + EN, evaluated separately) and offline
TTS (BN + EN, evaluated separately) via locally bundled/downloaded assets bound
to native runtimes already proven on ARM. No network fallback; mic permission
requested only on user action; audio never leaves the device; training/
licensing/attribution recorded in `docs/third-party-attribution.md` once picked.
If either language/direction cannot be verified on target hardware, that path is
a **release blocker with an explicit scope decision** — never silent omission.

## Alternatives Considered

### Alternative 1: Android system SpeechRecognizer / TextToSpeech only
- Pros: zero size cost.
- Cons: system engines vary by OEM/locale availability; Bangla offline packs may
  be absent; behavior unverifiable across the fleet; not "our" verified path.
- Why not: fails §0.5's verifiability bar. (May be offered as a non-binding
  preference if verified per language — decide in Chunk 6 evidence.)

### Alternative 2: Defer voice to post-1.0
- Why not: explicitly banned by owner.

## Consequences

### Positive
- Completes the §0.5 promise; differentiator for Bangla users.
### Negative
- APK/asset size growth (tens of MB per language) and native QA surface.
### Risks
- 4 GB devices thermal/latency regressions; mitigated by release of speech
  resources when idle + measured freeze of decode threads during capture.
