# ECC (Everything Claude Code) — project install

Date: 2026-12-19 · ECC version **2.2.3** · Commit **5c9d7b2f71b99dfc99c86f7a1cca25ac32156ff9** (main tip at install time)
Profile: **developer**, target **claude-project**, hooks **disabled** (`--no-hooks`)

Shosta AI carries the ECC harness config inside this repository so Claude Code
sessions opened at the repo root get the same rules, skills and agents. ECC is
MIT-licensed (github.com/affaan-m/ECC). It is project-scoped: it changes **how
an agent works on this codebase**, not the Android app, the native engine, or CI.

## Install method (as executed)

1. Reviewed `install.sh` (thin bash wrapper → `npm install --ignore-scripts` →
   `node scripts/install-apply.js --target … --profile …`) and the manifests
   under `manifests/` before running anything. Dry-run first confirmed the
   plan: **696 operations, zero deletions, writes confined to `./.claude/`**.
2. `npm install --ignore-scripts --no-audit --no-fund` in the ECC clone (only
   to supply ECC's own runtime dependency, `sql.js`; no scripts executed).
3. `node scripts/install-apply.js --target claude-project --profile developer --no-hooks`
   in this repository.
4. State: `.claude/ecc/install-state.json` records version, commit and the
   resolved modules.

Modules resolved: rules-core, agents-core, commands-core, platform-configs,
framework-language, database, skill-unified-memory, workflow-quality,
orchestration, shared-script-utils.
**Excluded deliberately: hooks-runtime** — automatic shell hooks were not opted
into. To enable later, review `hooks/` upstream and re-run the installer with
the upstream consent flag; do not edit the generated tree by hand.

## What you get (~698 files, ~6 MB)

- 139 skills, incl. `android-clean-architecture`, `kotlin-patterns`,
  `kotlin-testing`, `kotlin-coroutines-flows`, `compose-multiplatform-patterns`,
  `cpp-coding-standards`, `cpp-testing`, `java-coding-standards`,
  `verification-loop`, `tdd-workflow`, `security-review`, `architecture-decision-records`.
- 72 agents (architect, code-reviewer, cpp-reviewer, build-error-resolver …),
  99 commands, and repo rules under `.claude/rules/ecc/` (common, cpp, java,
  kotlin, …). `.claude/plugin.json` is the ECC plugin manifest (metadata only;
  `mcpServers` is empty).
- `.claude/mcp-configs/mcp-servers.json` is an **inert example** — no MCP
  server is started or wired up.

## What it is not

- ECC configures **Claude Code** sessions. APK/AAB build, NDK, unit tests and
  GitHub Actions are unaffected; `.claude/` is never packaged into the app.
- It is not a correctness guarantee — it is curated prompts/agents/skills;
  results still depend on the model running the session.
- No credentials are stored here; `.claude/settings.json` only sets
  `includeCoAuthoredBy: false`; hooks off; MCP off.

## Verify

```bash
find .claude -type f | wc -l        # 698
python3 -m json.tool .claude/ecc/install-state.json >/dev/null && echo state-ok
```

## Update / uninstall

- Update: fresh clone of upstream at the wanted tag, `npm install --ignore-scripts`,
  re-run the same `install-apply.js` line, commit the diff.
- Uninstall: `rm -rf .claude docs/ecc-install.md` (self-contained), or upstream
  `scripts/uninstall.js --target claude-project`.
