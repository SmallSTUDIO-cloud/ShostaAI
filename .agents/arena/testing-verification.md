# Testing & verification module

Scope: what "verified" means in this repository, and how to check it locally and in CI.

## Verified CI facts (`.github/workflows/android.yml`, jobs in run order)

Triggers: push to `main`, `arena/**`, `ci/**`; PRs; workflow_dispatch.

| Job | Steps worth knowing | Proves |
|---|---|---|
| `Kotlin compile check` (fast, no NDK) | `./gradlew :app:compileDebugKotlin :app:compileDebugUnitTestKotlin` (retry once for dep-fetch flakes) | compiles; not correct |
| fast JVM tests (same job) | `:app:testDebugUnitTest --tests "…MarkdownParserTest" … "PromptAssemblerTest"` etc. | markdown/archive/memory units |
| `Native UTF-8 layer tests (host)` | `bash scripts/run-native-tests.sh` | `utf8_stream` C++ correctness |
| `Model spec verification` | `bash scripts/verify-model-spec.sh` | shipped brain == pinned HF spec |
| `Native llama.cpp proof (armv7|aarch64)` | `bash scripts/apply-patches.sh` then `bash scripts/native-proof/build-and-verify.sh <arch> 3` | cross-build + ELF machine type |
| `Build Shosta AI (APK + AAB)` | unit tests + `assembleDebug assembleRelease bundleRelease` + embedded-ELF check | package is buildable & consistent |

Release distribution is a **separate** workflow, not part of the PR gate: `.github/workflows/publish-apk.yml` ("Publish APK (GitHub Release)"). Triggers (verified in the file, 2026-12): `workflow_dispatch` (the file's own header notes dispatch works only once the workflow is on the default branch), and `push` to `branches: [arena/**, ci/**]` with path filter `paths: [".github/workflows/publish-apk.yml"]` — i.e. the self-trigger fires **only** when a push on those branch patterns modifies the workflow file itself, not on ordinary code pushes. `permissions: contents: write`. Build/publish steps: assembles the release APK, checks both ABIs with `scripts/verify-apk-ab.py`, then deletes and recreates the `prototype-latest` prerelease with the APK attached (debug-signed per the workflow's own notes; not for Play Store). `concurrency: publish-apk` with `cancel-in-progress: true`.

CI failure causes seen in this repo: Maven Central intermittent resolution errors; Gradle daemon killed mid-build. Both are retried **inside** the workflow — a deterministic failure fails twice identically. Failing CI blocks merge; do not bypass.

## Local verification path (recommendation, cheapest first)

1. `bash scripts/run-native-tests.sh` — no Android SDK needed.
2. `./gradlew :app:testDebugUnitTest` — full JVM suite incl. `ContextBudgetTest.kt`, `PromptAssemblerTest.kt` (`app/src/test/java/ai/shosta/app/**`). Needs JDK 17 + Android SDK.
3. `bash scripts/verify-model-spec.sh` — needs network; validates spec only.
4. Device: Settings → Diagnostics (see `native-inference-performance.md` §measurement) — **the only** source of runtime/perf truth.
5. Static sanity on instruction-layer edits (paths exist, no absolute paths, secret scan) — cheap and catches most doc drift.

## What CI cannot prove (honesty list)

- Device tok/s, KV reuse effectiveness, compaction latency, thermal behavior, memory headroom, crash-freedom after a real 30-minute session.
- Anything about the CI artifact contents beyond ELF integrity and compile success.
- 0.2.1 is **CI-validated, not device-verified** — keep that distinction in all release/commit text.

## Device-verification checklist (when an M02s/M21 is available)

Run a fresh install; in Settings → Diagnostics after a real long session, record:
`Prompt processing … tok/s` · `Reused from context: N tokens` · `KV reset reasons` · `Last KV reset` · `First token (incl. template+tokenize)` · peak RSS.
A fix claiming latency improvement without these numbers is unverified — say so.

## Adding tests (recommendations)

- Unit-test any change to `PromptAssembler` budget/compaction logic and `ContextBudget` ladder steps — these have subtle constants (`0.90f`, 6144/12288/32768).
- Native changes must keep host UTF-8 tests green; cross-build proofs protect packaging, not runtime behavior.
- Prefer a failing test over a comment explaining why the bug is impossible.

## Provenance

Adapted from ECC 2.2.3 (MIT © Affaan Mustafa): `verification-loop`, `kotlin-testing`, `cpp-testing`, `ai-regression-testing`. ECC's scanner-specific guidance (gitleaks/trufflehog invocations, hook-enforced coverage gates) was parameterized to this repo's actual CI and scripts; nothing here requires installing new tools.
