# ADR-0002: AMOLED-first blue design system; official brand assets only

**Date**: 2026-12-23
**Status**: accepted
**Deciders**: product owner (build prompt §1; brand board asset)

## Context

The app shipped with a placeholder indigo/teal theme and a placeholder
launcher glyph (`ic_launcher_foreground.xml`, `colors.xml #312E81`) that do not
match the supplied Shosta brand board (folded-S tile, electric blue, spark).

## Decision

AMOLED black (`#050505`) + charcoal surfaces, electric blue (`#2563EB`-family)
accents, white/grey text; Blue is reserved for actions/progress/focus/
selection. Use only the supplied brand board crops for launcher/in-app marks —
never redrawn or regenerated geometry. Light theme (white surfaces, blue
accents) selectable in Settings; dark AMOLED is default. No purple anywhere.

## Alternatives Considered

### Alternative 1: Keep indigo/teal
- Why not: off-brand; fails "no purple" and the approved identity.

### Alternative 2: Redraw the mark cleanly from the board
- Why not: board is the source of truth; recreation risks drift (§1.1).
  Cropping the official tile is used instead.

## Consequences

### Positive
- Cohesive, recognizable brand; consistent with onboarding/drawer/voice screens.
### Negative
- Light-mode design QA effort for a secondary mode.
### Risks
- Low-contrast blue-on-black on dim panels; mitigated by 4.5:1+ audit (Chunk 7).
