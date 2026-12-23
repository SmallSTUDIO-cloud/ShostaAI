# ADR-0001: Single Qwen3.5-2B Q4_K_M brain; no model selection UI

**Date**: 2026-12-23
**Status**: accepted
**Deciders**: product owner (build prompt §0.1)

## Context

Early sketches showed a "Pick your AI brain" screen (Lite/Max/recommended/
find-previously) and multiple brain proposals. The build prompt §0.1 forbids
any second conversational LLM, model picker/switcher, multi-model routing, or
alternate runtime. The verification trail (ModelConfig constants + CI
`scripts/verify-model-spec.sh` + ModelConfigTest) already pins one brain.

## Decision

Ship exactly one brain: Qwen3.5-2B Q4_K_M (`gguf/Qwen3.5-2B-GGUF`, file
`qwen3.5-2b-Q4_K_M.gguf`, 1,312,164,352 bytes, pinned SHA-256). No model
selection, comparison, or switching UI anywhere. Informational "AI Brain"
screen (status/integrity/storage/delete/reverify) is allowed.

## Alternatives Considered

### Alternative 1: Ship two brains (Lite + Max) as sketched
- Pros: better fit for sub-4 GB phones; product segmentation.
- Cons: doubles memory/packaging QA, dilutes quality bar, explicit §0.1 ban,
  4 GB min target is the committed floor.
- Why not: product directive, not a technical preference.

### Alternative 2: Device-driven brain recommendation
- Why not: still exposes multiple brains = model routing, equally banned.

## Consequences

### Positive
- One verified path; simpler UX, support, and CI spec check.
### Negative
- Sub-4 GB phones must be honestly refused by the device gate (not silently degraded).
### Risks
- Sketch-based expectations from early testers; mitigated by onboarding copy.
