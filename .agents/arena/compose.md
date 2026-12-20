# Jetpack Compose module

Scope: `app/src/main/java/ai/shosta/app/ui/**` — ChatScreen, SettingsSheet, MainScreen, markdown rendering. This repo is **Jetpack Compose with Material 3** (Compose BOM), not Compose Multiplatform.

## Verified conventions

- Compose BOM + `androidx.compose.material3` + `activity-compose` (`app/build.gradle.kts`). Do not add `material-icons-extended` or other Compose artifacts without checking the version catalog first.
- `ui/ComposeHelpers.kt` defines `StateFlow<T>.asComposeState()` — the project's state bridge. Use it for StateFlows from ViewModels instead of adding `lifecycle-runtime-compose` just for `collectAsStateWithLifecycle`.
- Manual lifecycle-safe collection is acceptable elsewhere only if it mirrors that bridge's semantics (seed from current value, then collect).
- Theme under `ui/theme/`; screens under `ui/` (`ChatScreen.kt`, `MainScreen.kt`, `SettingsSheet.kt`, `markdown/`).

## Recommendations (adapted from ECC `compose-multiplatform-patterns`, narrowed to Jetpack + this repo)

- Keep composables **stateless and parameterized**; hoist state to the ViewModel/StateFlow, pass callbacks down. Mutable local `remember {}` only for transient UI (expanded/collapsed, text field focus).
- Avoid work in composition: no I/O, no native calls, no heavy parsing in composable bodies. Heavy Markdown parsing belongs in `ui/markdown/` helpers, off the composition path (as the current `markdown/` package does).
- Use `remember` for expensive pure computations and `rememberSaveable` only for UI state that must survive process death; don't use `remember` as a data cache.
- Keys in `LazyColumn`: always pass a stable `key = { ... }` (message id), and `contentType` when list items differ (user/assistant/note/artifact).
- Recompositions are frequent: read the design for "read state as late as possible" (lambda reads), derive UI lists with `derivedStateOf` when they depend on fast-changing state, and keep lambdas stable.
- Diagnostics/settings numbers (tok/s, context ladder, KV reasons) come from the ViewModels — never read `LlamaEngine` directly from a composable.
- Accessibility: keep `contentDescription` on icon buttons (see `CopyIconButton.kt`); interactive touch targets ≥48dp.
- Previews are fine, but never let preview code reference real engine state — use fakes.

## Anti-patterns seen in the wild (do not introduce)

- Launching coroutines that call native JNI from inside composition.
- `LaunchedEffect` with an unstable key causing restart loops.
- Copying `MutableStateFlow` instances across recompositions (identity equality breaks stability).
- Hardcoding colors/dimensions outside `ui/theme/`.

## Verification

- Cannot build the APK locally without the Android toolchain; rely on CI `Kotlin compile check` + `Build Shosta AI (APK + AAB)`.
- For behavior claims (e.g. frame drops), measure on device — see `native-inference-performance.md` measurement rules. Do not claim "smooth" without numbers.

## Provenance

Adapted from ECC 2.2.3 (MIT © Affaan Mustafa): `compose-multiplatform-patterns`. Multiplatform targets, KMP idioms and toolchains were removed (not applicable); remaining guidance was checked against this repo's UI code and Gradle setup.
