package ai.shosta.app.data.assets

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The storage-access policy, exhaustively on the JVM:
 *
 *   SDK 30+ (Android 11+): direct paths ONLY with "All files access" granted.
 *   SDK 29 (Android 10):   never — scoped storage and no legacy flag.
 *   SDK <= 28 (Android 9): direct paths with WRITE_EXTERNAL_STORAGE.
 *
 * The Android-facing [SharedAssets.canUseDirectSharedStorage] is a thin
 * wrapper around [SharedAssets.accessDecision]; this is where the policy is
 * actually specified and pinned.
 */
class AccessDecisionTest {

    @Test
    fun api28_andBelow_followLegacyWritePermission() {
        assertTrue(SharedAssets.accessDecision(28, manageAllFilesGranted = false, legacyWriteGranted = true))
        assertFalse(SharedAssets.accessDecision(28, manageAllFilesGranted = false, legacyWriteGranted = false))
        assertTrue(SharedAssets.accessDecision(26, manageAllFilesGranted = false, legacyWriteGranted = true))
        assertFalse(SharedAssets.accessDecision(26, manageAllFilesGranted = false, legacyWriteGranted = false))
        // manageAllFiles is not a thing below 30 — legacy grant is all that counts.
        assertFalse(SharedAssets.accessDecision(28, manageAllFilesGranted = true, legacyWriteGranted = false))
    }

    @Test
    fun api29_neverAllowsDirectPaths_evenWithBothGrants() {
        assertFalse(SharedAssets.accessDecision(29, manageAllFilesGranted = false, legacyWriteGranted = false))
        assertFalse(SharedAssets.accessDecision(29, manageAllFilesGranted = true, legacyWriteGranted = false))
        assertFalse(SharedAssets.accessDecision(29, manageAllFilesGranted = false, legacyWriteGranted = true))
        assertFalse(SharedAssets.accessDecision(29, manageAllFilesGranted = true, legacyWriteGranted = true))
    }

    @Test
    fun api30Plus_requiresAllFilesAccess_legacyWriteIsIgnored() {
        // 30 = Android 11, 33 = Android 13, 34 = Android 14, 35 = Android 15, 36 = Android 16
        for (sdk in intArrayOf(30, 31, 33, 34, 35, 36)) {
            assertFalse(
                "sdk $sdk must block without the grant",
                SharedAssets.accessDecision(sdk, manageAllFilesGranted = false, legacyWriteGranted = true),
            )
            assertTrue(
                "sdk $sdk must allow with the grant",
                SharedAssets.accessDecision(sdk, manageAllFilesGranted = true, legacyWriteGranted = false),
            )
        }
    }

    @Test
    fun manageGrantDoesNotHelpBelow30() {
        assertFalse(SharedAssets.accessDecision(28, manageAllFilesGranted = true, legacyWriteGranted = false))
        assertFalse(SharedAssets.accessDecision(29, manageAllFilesGranted = true, legacyWriteGranted = false))
    }

    @Test
    fun decisionIsTotalOverGrantCombinations() {
        for (sdk in intArrayOf(21, 26, 28, 29, 30, 34, 36)) {
            for (manage in listOf(false, true)) {
                for (legacy in listOf(false, true)) {
                    // Never throws, always defined.
                    accessDecisionSanity(sdk, manage, legacy)
                }
            }
        }
    }

    private fun accessDecisionSanity(sdk: Int, manage: Boolean, legacy: Boolean) {
        val result = SharedAssets.accessDecision(sdk, manage, legacy)
        val expected = when {
            sdk >= 30 -> manage
            sdk == 29 -> false
            else -> legacy
        }
        assertEquals("sdk=$sdk manage=$manage legacy=$legacy", expected, result)
    }
}
