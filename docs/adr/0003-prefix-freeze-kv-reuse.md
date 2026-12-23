# ADR-0003: Hybrid recurrent model — prefix-freeze + full-clear fallback for KV reuse

**Date**: 2026-12-23
**Status**: accepted
**Deciders**: engineering (evidence in `docs/directive-001-root-cause.md`)

## Context

Qwen3.5-2B is a hybrid SSM/recurrent model. Recurrent state rollback after a
divergent suffix is NOT available in the pinned llama.cpp build (`n_rs_seq=0`);
any divergence requires full clear + full re-prefill.

## Decision

Preserve the frozen assembled-prefix mechanism (byte-stable re-render, inline
working memory in latest user message only behind a fence, memory fingerprint
gating re-embed, `needsKvReset` → explicit reset with reason `prompt_compaction`).
No suffix-trim surgery beyond what the backend guarantees; otherwise full-clear
fallback with an logged reset reason. Prefix reuse is observable via Diagnostics
(reused tokens / prefix length / reset reasons).

## Alternatives Considered

### Alternative 1: Enable bounded recurrent rollback (`n_rs_seq > 0`)
- Why not: not supported without changing the pinned build & validating semantics;
  correctness risk on task state (Exact artifacts). Revisit only with device evidence.

### Alternative 2: Always full re-prefill (no reuse)
- Why not: first-token latency becomes unbounded; conflicts with §4 performance goals.

## Consequences

### Positive
- Predictable, debuggable prefix behavior; task-neutral full-clear safety net.
### Negative
- Reuse gains shrink with edits/compaction events (documented, expected).
### Risks
- Subtle prefix divergence via template/time variables; Chunk 2 audits every render variable.
