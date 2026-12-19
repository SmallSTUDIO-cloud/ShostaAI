# Arena Agent Mode integration — how this works and what it can't do

## The mechanism (verified against Arena's published docs, 2026-12)

- Arena Agent Mode connects a GitHub repo, clones it into a sandbox at session start, edits files, and delivers changes as a branch/PR. See the help-center article "Coding in Agent Mode" (help.arena.ai) and the blog "Coding in Agent Mode: From Idea to Shipping with GitHub" (arena.ai/blog).
- **No instruction-file or skill auto-discovery is documented.** Arena publishes no contract like `.claude/` plugins, `.cursor/rules`, or skill folders; nothing is loaded automatically. A real-world Arena-only project (github.com/anthracite-labs/Project-Template- issue #6) reached the same conclusion and adopted a single explicit bootstrap file the user tells the agent to read.
- Therefore the Arena layer here is **explicit progressive disclosure**: a small root `AGENTS.md` (cross-vendor "README for agents"; also honored natively by several other harnesses) that points to `.agents/arena/README.md`, which routes to one small module per task. When in doubt, the human's session prompt decides what gets read.

## Activation prompt (recommended first line of an Arena session)

> Read `AGENTS.md` and `.agents/arena/README.md`, then follow the module relevant to the task. Work on the session branch only; don't print keystores; don't claim device verification without measured Diagnostics output.

Without that line, nothing reads these files — Arena will not "find" them.

## Why a separate layer instead of ECC's `.claude/`

- `.claude/` holds ECC 2.2.3 as committed (see `docs/ecc-install.md`). Its skills target Claude Code runtime affordances (frontmatter, hooks, commands/agents semantics) that Arena does not execute; its ~6 MB of Markdown is far too large to hold in context anyway.
- The layer copies **no** ECC files. Each adapted module re-expresses the relevant ECC content (MIT) against verified facts from this repository, and labels what is verified vs. assumed vs. recommended.
- `.claude/` remains read-only provenance; this layer is the editable instruction surface for Arena.

## Honesty limits (read before trusting)

- Instruction files are **context, not enforcement** (this is true for every harness): a capable model may still deviate; the diff panel, PR review and CI are the enforcement.
- These modules reduce, not eliminate, hallucination about this repo: any path or constant can drift as the code evolves. Maintenance rules are in `.agents/arena/README.md`.
- This layer carries **no** performance or release guarantees; see `docs/release-0.2.1.md` for verified status.

## Maintenance & portability

- Keep modules ≤200 lines, repo-relative paths only, MIT attribution intact.
- If you maintain this repo with another harness later (Codex/Cursor/Claude Code), `AGENTS.md` and `.agents/arena/` remain valid context; do not fork a second copy — extend the same files.
- Re-validating this layer after big changes: run the static checks documented below and the smoke probes (see "Verification").

## Verification (performed 2026-12-19, this branch)

Static checks (all run; pass/fail results are recorded in the review report for this layer — nothing is committed yet, so no commit message carries them):

1. Every referenced repository path exists (scripted `test -f` over path-looking tokens).
2. Line caps: `AGENTS.md` ≤150, each module ≤200.
3. No absolute sandbox paths (`/tmp`, `/home/user`) and no secrets (`sk-…`, `ghp_…`, `AKIA…`, private-key blocks).
4. `.claude/` untouched; new files only: `AGENTS.md`, `.agents/arena/{README,android-kotlin,compose,cpp-jni-native,native-inference-performance,security,testing-verification}.md`, `docs/arena-agent-layer.md`.

Self-test probes (six, answered from the layer alone) and their pass/fail status are recorded in the session report; a **fresh-session smoke test** on this branch remains required and is pending user review.
