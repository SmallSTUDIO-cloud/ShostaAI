# ADR-0007: Vision stays disabled until verified on the single brain

**Date**: 2026-12-23
**Status**: accepted
**Deciders**: product owner (build prompt §0.5, §2.3)

## Context

Qwen3.5-2B GGUF in this stack has no verified end-to-end offline image path
(no vision projector proven/integrated). Sketches include camera/photo rows;
spec forbids claiming vision without proof.

## Decision

No image understanding in this release. Attachment affordance supports
text/markdown/code documents only (chunk 4/7). Camera/Photos entry points are
omitted (not greyed placeholders). Vision can be re-proposed only after an
offline, on-device, single-brain verification with measurements.

## Alternatives Considered

### Alternative 1: Add an ONNX vision model for images
- Why not: second model class; §0 scope bans.

## Consequences

### Positive
- Honest product; no fake vision claims; smaller audit surface.
### Negative
- Users expecting camera attach are told no, not maybe.
### Risks
- Pressure to relax in marketing; §8 guardrails + this ADR are the answer.
