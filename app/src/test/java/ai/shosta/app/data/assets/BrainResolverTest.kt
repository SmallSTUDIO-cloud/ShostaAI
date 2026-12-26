package ai.shosta.app.data.assets

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Precedence matrix for "which brain wins at startup" — the rule that was
 * violated in 0.2.1 (an app-managed complete file silently replaced the
 * user's SAF registration at every launch).
 */
class BrainResolverTest {

    @Test
    fun userRegistrationWinsEvenOverACompleteSharedAndAppManagedCopy() {
        assertEquals(
            BrainDecision.UseUserRegistration,
            BrainResolver.resolve(RegistrationState.Valid, sharedValid = true, appManagedValid = true),
        )
        assertEquals(
            BrainDecision.UseUserRegistration,
            BrainResolver.resolve(RegistrationState.Valid, sharedValid = false, appManagedValid = false),
        )
    }

    @Test
    fun unavailableUserRegistrationShowsRecoveryAndNeverSilentlySwitches() {
        // This is the regression this change fixes: previously a missing SAF
        // file was silently replaced by an app-managed copy.
        assertEquals(
            BrainDecision.ShowRecovery,
            BrainResolver.resolve(RegistrationState.Unavailable, sharedValid = true, appManagedValid = true),
        )
        assertEquals(
            BrainDecision.ShowRecovery,
            BrainResolver.resolve(RegistrationState.Unavailable, sharedValid = false, appManagedValid = true),
        )
        assertEquals(
            BrainDecision.ShowRecovery,
            BrainResolver.resolve(RegistrationState.Unavailable, sharedValid = true, appManagedValid = false),
        )
    }

    @Test
    fun noRegistrationAutoRegistersSharedCopyFirst() {
        assertEquals(
            BrainDecision.AutoRegisterShared,
            BrainResolver.resolve(RegistrationState.None, sharedValid = true, appManagedValid = true),
        )
        assertEquals(
            BrainDecision.AutoRegisterShared,
            BrainResolver.resolve(RegistrationState.None, sharedValid = true, appManagedValid = false),
        )
    }

    @Test
    fun noRegistrationFallsBackToAppManagedWhenSharedMissingOrCorrupt() {
        // sharedValid=false models "a candidate exists but failed verification"
        assertEquals(
            BrainDecision.AutoRegisterAppManaged,
            BrainResolver.resolve(RegistrationState.None, sharedValid = false, appManagedValid = true),
        )
    }

    @Test
    fun noRegistrationNowhereMeansNotInstalled() {
        assertEquals(
            BrainDecision.NotInstalled,
            BrainResolver.resolve(RegistrationState.None, sharedValid = false, appManagedValid = false),
        )
    }
}
