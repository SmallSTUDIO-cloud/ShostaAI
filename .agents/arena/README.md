# `.agents/arena/` — Arena-compatible engineering instruction layer

This directory adapts the installed ECC 2.2.3 knowledge (MIT License, © Affaan Mustafa — see `docs/ecc-install.md`) into a small set of self-contained Markdown modules that work in any agent harness, including **Arena Agent Mode**, which has no documented native skill/discovery mechanism and loads nothing automatically.

- `.claude/` (upstream ECC) stays untouched and is **provenance only**.
- This layer is deliberately tiny on purpose: read only what the task needs.
- Facts below are marked verified/assumed; anything not verified here is a recommendation, not a rule.

## If you are starting a task, do this

1. Read root `AGENTS.md` (entry point; universal rules, CI gate, hard boundaries).
2. Open the module(s) matching your task:

| Task touches… | Read |
|---|---|
| Ordinary Android bug fix (crash, wrong logic, behavior fix; nothing perf- or native-specific) | `android-kotlin.md` — plus `compose.md` when the fix is in UI (`ui/`) — and validate with `testing-verification.md` |
| Kotlin app logic, prompt assembly, memory, ViewModels | `android-kotlin.md` |
| Compose UI (`ui/`) | `compose.md` |
| C++ engine, JNI, native build, llama.cpp submodule | `cpp-jni-native.md` |
| Latency, KV cache, prefill, tok/s, benchmarks, device perf | `native-inference-performance.md` |
| Secrets, signing, permissions, dependency & supply-chain risk, untrusted content | `security.md` |
| Tests, CI, local verification, "is this really done?" | `testing-verification.md` |

3. Follow the module's provenance note at the bottom: rules cite repo files; ECC-derived content is marked.

## Maintenance rules

- Editing `.claude/` contents is forbidden; improvements belong here.
- Every adapted module keeps a **Provenance** section listing the ECC skills it was derived from.
- Keep modules ≤200 lines; if a rule grows past that, split it — do not bloat.
- Reference repo-relative paths only. No absolute sandbox paths, no network calls, no generated code, no hooks, no new dependencies.
- When the repo changes (e.g. a constant is renamed), update the module — a stale pointer is worse than none.
- Activation prompt for an Arena session: *"Read `AGENTS.md` and `.agents/arena/README.md`, then follow the module relevant to the task. Work on the session branch only."*

## What this layer is NOT

- Not an enforcement mechanism. There are no hooks; skipping the layer is possible and invisible to the tooling. The gate is human diff review + CI green.
- Not a copy of ECC. Only the workflows relevant to this repo (Android/Kotlin, Compose, C++/JNI, native inference, performance, security, testing) were adapted; the other 139-ECC skills were intentionally not included.
- Not a performance guarantee. On-device numbers must come from measurements (Settings → Diagnostics), never from this document.
