package ai.shosta.app.storage

import android.app.Application
import android.content.Context
import android.net.Uri
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.Shadows.shadowOf
import ai.shosta.app.data.assets.BrainDecision
import ai.shosta.app.data.assets.BrainResolver
import ai.shosta.app.data.assets.RegistrationState
import ai.shosta.app.data.assets.SharedAssets

/**
 * Reinstall / revoked-permission recovery, on the Robolectric runtime.
 *
 * The invariants that matter:
 *
 *  1. After an uninstall+reinstall the app-private prefs are gone, so no
 *     registration exists; the app must NOT assume a shared copy exists —
 *     discovery has to run and verify first.
 *  2. A persisted verified registration whose file vanished (uninstall wiped
 *     nothing but the sandbox cannot see the shared folder, or the user
 *     deleted it) must resolve to ShowRecovery — never a silent fallback.
 *  3. Direct shared-storage access is denied by default and on Android 10
 *     unconditionally, so the shared probe must fail safe (false) — never
 *     crash, never pretend access.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReinstallRecoveryTest {

    private fun app(): Application = RuntimeEnvironment.getApplication()

    private fun clearPrefs() {
        app().getSharedPreferences("shosta_model", Context.MODE_PRIVATE).edit().clear().commit()
        app().getSharedPreferences("shosta_settings", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Before
    fun setUp() = clearPrefs()

    @After
    fun tearDown() = clearPrefs()

    @Test
    fun freshInstallHasNoRegistrationAndNoAssumedAccess() {
        val repo = ModelRepository(app())
        assertNull("prefs were cleared — nothing may be registered", repo.registeredModel())
        assertNull(repo.savedTreeUri())
        // No grant in the Robolectric runtime → the probe must fail safe.
        assertFalse(SharedAssets.canUseDirectSharedStorage(app()))
        // And with nothing found anywhere, the honest state is NotInstalled.
        assertEquals(
            BrainDecision.NotInstalled,
            BrainResolver.resolve(RegistrationState.None, sharedValid = false, appManagedValid = false),
        )
    }

    @Test
    fun verifiedRegistrationToMissingFileIsRecoveryNeverSilentFallback() {
        val repo = ModelRepository(app())
        // Registration "survived" in app-private prefs but the file is gone
        // (e.g. user deleted it, or the sandbox lost the grant after a reset).
        repo.registerModel(
            Uri.parse("file:///storage/emulated/0/Shosta%20AI/model/ShostaAI.gguf"),
            verified = true,
        )
        val reg = repo.registeredModel()
        assertNotNull(reg)
        assertTrue(reg!!.verified)
        assertFalse(
            "the file does not exist — the registration must NOT count as valid",
            repo.modelUriStillAccessible(reg.uri),
        )
        // Whatever else is present on disk, an unavailable explicit pick wins:
        assertEquals(
            BrainDecision.ShowRecovery,
            BrainResolver.resolve(RegistrationState.Unavailable, sharedValid = false, appManagedValid = false),
        )
        assertEquals(
            BrainDecision.ShowRecovery,
            BrainResolver.resolve(RegistrationState.Unavailable, sharedValid = true, appManagedValid = true),
        )
    }

    @Test
    fun uninstallingClearsRegistrationSoDiscoveryMustReVerify() {
        val repo = ModelRepository(app())
        repo.registerModel(Uri.parse("file:///does/not/matter.gguf"), verified = true)
        assertNotNull(repo.registeredModel())
        clearPrefs() // the uninstall
        val fresh = ModelRepository(app())
        assertNull(fresh.registeredModel())
        // After reinstall there is NOTHING to fall back on before discovery runs.
        assertEquals(
            BrainDecision.AutoRegisterAppManaged,
            BrainResolver.resolve(RegistrationState.None, sharedValid = false, appManagedValid = true),
        )
        assertEquals(
            BrainDecision.AutoRegisterShared,
            BrainResolver.resolve(RegistrationState.None, sharedValid = true, appManagedValid = false),
        )
    }
}

/**
 * Android 10 (API 29): scoped storage with no declared legacy flag, so
 * direct shared-storage paths are unavailable no matter what — the probe
 * must say so. This class pins the behaviour os-level; SAF is the only
 * route there, which the UI communicates honestly.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class SharedAccessApi29Test {

    @Test
    fun api29HasNoDirectPath() {
        val app = RuntimeEnvironment.getApplication()
        assertFalse(SharedAssets.canUseDirectSharedStorage(app))
        assertNull(SharedAssets.findDirectRoot(app))
    }
}

/**
 * Android 9 (API 28): direct paths need WRITE_EXTERNAL_STORAGE. Robolectric
 * defaults permissions to denied; granting it flips the probe — no other
 * side effects.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SharedAccessApi28Test {

    @Test
    fun api28FollowsWriteExternalStorageGrant() {
        val app = RuntimeEnvironment.getApplication()
        assertFalse(
            "permission denied by default",
            SharedAssets.canUseDirectSharedStorage(app),
        )
        shadowOf(app).grantPermissions(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
        assertTrue(
            "granted → direct path probe allows shared storage",
            SharedAssets.canUseDirectSharedStorage(app),
        )
    }
}
