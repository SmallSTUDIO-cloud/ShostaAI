package ai.shosta.app.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Exhaustive tests for the 0.2.0 context budget policy (auto token manager).
 */
class ContextBudgetTest {

    private val MB = 1024L * 1024

    // ---------------------------------------------------------------- ladder

    @Test
    fun ladderIsDescending() {
        assertEquals(ContextBudget.LADDER, ContextBudget.LADDER.sortedDescending())
    }

    @Test
    fun stepDownWalksLadderDown() {
        assertEquals(16384, ContextBudget.stepDown(20480))
        assertEquals(12288, ContextBudget.stepDown(16384))
        assertEquals(2048, ContextBudget.stepDown(4096))
        assertEquals(2048, ContextBudget.stepDown(2048))
    }

    @Test
    fun stepUpWalksLadderUpWithinCeiling() {
        assertEquals(20480, ContextBudget.stepUp(16384, 20480))
        assertEquals(12288, ContextBudget.stepUp(8192, 12288))
        assertEquals(12288, ContextBudget.stepUp(12288, 12288)) // never above ceiling
        // gentle growth: smallest rung above current, capped by ceiling
        assertEquals(24576, ContextBudget.stepUp(20480, 32768))
        assertEquals(32768, ContextBudget.stepUp(24576, 32768))
    }

    // ------------------------------------------------------------ tier caps

    @Test
    fun tierDefaultsMatchConfirmedMapping() {
        assertEquals(6144, ContextBudget.allocDefaultForTier(DeviceTier.LOW))
        assertEquals(12288, ContextBudget.allocDefaultForTier(DeviceTier.MID))
        assertEquals(20480, ContextBudget.allocDefaultForTier(DeviceTier.HIGH))
    }

    @Test
    fun pickRangesEnforceTierLimits() {
        assertEquals(512..6144, ContextBudget.pickRangeForTier(DeviceTier.LOW))
        assertEquals(1024..12288, ContextBudget.pickRangeForTier(DeviceTier.MID))
        assertEquals(4096..32768, ContextBudget.pickRangeForTier(DeviceTier.HIGH))
    }

    @Test
    fun clampPickForTierBounds() {
        assertEquals(6144, ContextBudget.clampPickForTier(DeviceTier.LOW, 32768))
        assertEquals(4096, ContextBudget.clampPickForTier(DeviceTier.HIGH, 128))
        assertEquals(8192, ContextBudget.clampPickForTier(DeviceTier.HIGH, 8192))
        assertEquals(1024, ContextBudget.clampPickForTier(DeviceTier.MID, 1))
    }

    // ------------------------------------------------------- load-time alloc

    @Test
    fun loadAllocAcceptsRequestWhenRamFits() {
        val gb = 1024L * MB
        val r = ContextBudget.loadAllocContext(DeviceTier.MID, null, availBytes = 4 * gb)
        assertEquals(12288, r.alloc)
        assertFalse(r.fallbackApplied)
    }

    @Test
    fun loadAllocFallsBackWhenRamIsTight() {
        // 6 GB-class with only ~650 MB free: 12288 B KV does not fit.
        val r = ContextBudget.loadAllocContext(DeviceTier.MID, null, availBytes = 650 * MB)
        assertEquals(8192, r.alloc)
        assertTrue(r.fallbackApplied)
    }

    @Test
    fun loadAllocFallsBackTo4096UnderPressure() {
        val r = ContextBudget.loadAllocContext(DeviceTier.LOW, null, availBytes = 400 * MB)
        assertEquals(4096, r.alloc)
        assertTrue(r.fallbackApplied)
    }

    @Test
    fun loadAllocHonorsUserPickBelowDefault() {
        val r = ContextBudget.loadAllocContext(DeviceTier.HIGH, userPick = 4096, availBytes = 8 * 1024 * MB)
        assertEquals(4096, r.alloc)
        assertFalse(r.fallbackApplied)
    }

    @Test
    fun loadAllocUnknownAvailabilityDoesNotShrink() {
        val r = ContextBudget.loadAllocContext(DeviceTier.HIGH, userPick = null, availBytes = -1L)
        assertEquals(20480, r.alloc)
        assertFalse(r.fallbackApplied)
    }

    @Test
    fun loadAllocHighFallbackChainRespectsCeiling() {
        // HIGH pick 20480 with limited free RAM steps down, never above pick.
        val avail = 2048L * MB // fits 20480*56KB(~1.1GB)+128MB? -> actually fits
        val r = ContextBudget.loadAllocContext(DeviceTier.HIGH, 20480, avail)
        assertTrue(r.alloc <= 20480)
    }

    @Test
    fun loadAllocLowPickNeverExceedsTierMax() {
        val r = ContextBudget.loadAllocContext(DeviceTier.LOW, userPick = 32768, availBytes = 64L * 1024 * MB)
        assertEquals(6144, r.alloc)
    }

    // ------------------------------------------------- runtime auto manager

    @Test
    fun runtimeBudgetDropsOnPressure() {
        val budget = ContextBudget.computeRuntimeBudget(
            currentEffective = 12288,
            ceiling = 12288,
            availBytes = 200 * MB, // below MID watermark (700 MB)
            tier = DeviceTier.MID,
        )
        assertEquals(8192, budget)
    }

    @Test
    fun runtimeBudgetRisesWithHeadroomButNotBeyondCeiling() {
        val budget = ContextBudget.computeRuntimeBudget(
            currentEffective = 8192,
            ceiling = 12288,
            availBytes = 2100 * MB, // >= MID headroom (1050 MB)
            tier = DeviceTier.MID,
        )
        assertEquals(12288, budget)
        // And never past ceiling even with huge free RAM:
        val capped = ContextBudget.computeRuntimeBudget(
            currentEffective = 12288,
            ceiling = 12288,
            availBytes = 64L * 1024 * MB,
            tier = DeviceTier.MID,
        )
        assertEquals(12288, capped)
    }

    @Test
    fun runtimeBudgetHoldsInTheGrayZone() {
        // Between watermark (700) and headroom (1050) -> hysteresis band: no change.
        val budget = ContextBudget.computeRuntimeBudget(8192, 12288, 900 * MB, DeviceTier.MID)
        assertEquals(8192, budget)
    }

    @Test
    fun runtimeBudgetNeverBelowFloor() {
        val budget = ContextBudget.computeRuntimeBudget(2048, 6144, 0, DeviceTier.LOW)
        assertEquals(ContextBudget.MIN_RUNTIME, budget)
    }

    @Test
    fun kvEstimateScalesLinearly() {
        assertEquals(0L, ContextBudget.kvEstimateBytes(0))
        assertEquals(ContextBudget.KV_BYTES_PER_TOKEN * 4096, ContextBudget.kvEstimateBytes(4096))
    }

    @Test
    fun watermarksAreOrdered() {
        assertTrue(ContextBudget.watermarkBytes(DeviceTier.LOW) < ContextBudget.watermarkBytes(DeviceTier.MID))
        assertTrue(ContextBudget.watermarkBytes(DeviceTier.MID) < ContextBudget.watermarkBytes(DeviceTier.HIGH))
    }
}
