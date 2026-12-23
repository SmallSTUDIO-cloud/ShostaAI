# ADR-0005: Three memory layers + styles/modes as prompt presets

**Date**: 2026-12-23
**Status**: accepted
**Deciders**: engineering (build prompt §0.4, §0.6)

## Context

The app already implements working/task/persistent memory (TranscriptDb,
WorkingMemory with fingerprinted inline embed behind a fence, archive of
sealed rows, artifact store). The spec mandates keeping these and adding
user-selectable response styles and task modes — without model routing.

## Decision

Keep the three-layer memory design unchanged in contract. Add Response Styles
(Professional/Friendly/Gen Z/General) and Task Modes (Teacher/Coder/General
Chat/Health Information/Plan/Writing) as **prompt/configuration presets** —
injected into the stable system-prefix, persisted locally, applied identically
on every turn, never erasing history/task state, invalidating only the suffix
cache when changed. General is the default; identity "Shosta AI" everywhere.

## Alternatives Considered

### Alternative 1: Route different prompts/params per mode through multiple models
- Why not: banned by §0.1; one brain only.

### Alternative 2: Separate fine-tunes per mode
- Why not: no training budget/data; adds release surface for no verified gain.

## Consequences

### Positive
- Personalization without extra models; prefix-stable prompt structure.
### Negative
- Preset quality depends on prompt authoring + device testing of small-model behavior.
### Risks
- Gen Z tone drifting into unprofessional outputs on small models; bounded by tone
  floor in the preset prompt; evaluated in Chunk 6/7 prompt-QA passes.
