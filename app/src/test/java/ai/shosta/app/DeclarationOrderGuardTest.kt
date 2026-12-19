package ai.shosta.app

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Regression guard for the 002 startup crash (fixed in proto9, commit d371a08,
 * refined in proto10, commit 2e96a2e).
 *
 * Root cause then: `ModelManagerViewModel._settings` is eagerly initialized and
 * its default calls `currentSettings()`, which read `deviceProfileLazy` - a
 * `by lazy` delegate declared AFTER it. Kotlin initializes properties in
 * declaration order, so `<init>` dereferenced a null `Lazy` delegate ->
 * NullPointerException -> process death before any UI existed.
 *
 * The fix is purely declarative order, which makes it fragile: anyone moving
 * properties around for tidiness reintroduces a crash that only shows at cold
 * start on device. This test reads the source file and pins the order.
 *
 * Working directory of testDebugUnitTest is the `app/` module dir; fall back to
 * repo-root-relative candidates so the guard also passes from other layouts.
 */
class DeclarationOrderGuardTest {

    private fun findModelManagerSource(): File? {
        val rel = "src/main/java/ai/shosta/app/viewmodel/ModelManagerViewModel.kt"
        val candidates = listOf(
            File(rel),
            File("app/$rel"),
            File("../app/$rel"),
        )
        return candidates.firstOrNull { it.isFile }
    }

    /** java.nio-based read: no kotlin.io stdlib extensions (unit-test compile surface). */
    private fun readSource(file: File): String =
        String(Files.readAllBytes(file.toPath()), Charsets.UTF_8)

    @Test
    fun deviceProfileLazyIsDeclaredBeforeSettings() {
        val file = findModelManagerSource()
            ?: throw AssertionError("ModelManagerViewModel.kt not found from ${File(".").absolutePath} - cannot pin declaration order")
        val src = readSource(file)

        val deviceProfile = src.indexOf("private val deviceProfileLazy")
        val settings = src.indexOf("private val _settings")
        val currentSettingsCall = src.indexOf("_settings = MutableStateFlow(currentSettings())")

        assertTrue("deviceProfileLazy declaration not found", deviceProfile >= 0)
        assertTrue("_settings declaration not found", settings >= 0)
        assertTrue(
            "deviceProfileLazy (index $deviceProfile) must be declared BEFORE _settings (index $settings) - " +
                "reordering reintroduces the 002 startup crash",
            deviceProfile < settings,
        )
        assertTrue(
            "_settings must still derive its default from currentSettings() (index $currentSettingsCall)",
            currentSettingsCall >= 0,
        )
    }

    @Test
    fun currentSettingsHasDefensiveFallbacks() {
        val file = findModelManagerSource()
            ?: throw AssertionError("ModelManagerViewModel.kt not found")
        val src = readSource(file)

        // The defensive defaults (2048 ctx / 4 threads) keep <init> safe even if
        // device detection throws; removing them is how the crash class returns.
        assertTrue("expected runCatching fallback around device profile reads",
            src.contains("runCatching { deviceProfile().recommendedNCtx }.getOrDefault(2048)"))
        assertTrue("expected runCatching fallback around thread default",
            src.contains("runCatching { defaultThreads() }.getOrDefault(4)"))
    }
}
