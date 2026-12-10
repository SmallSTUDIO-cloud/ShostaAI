package ai.shosta.app.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-logic tests for the adaptive device configuration (Master
 * Optimization 002 - universal device support).
 */
class DeviceCapabilitiesTest {

    @Test
    fun lowRamOr32BitIsLowTier() {
        assertEquals(DeviceTier.LOW, DeviceCapabilities.classify(totalRamMb = 2048, cores = 8, is64Bit = true))
        assertEquals(DeviceTier.LOW, DeviceCapabilities.classify(totalRamMb = 4096, cores = 8, is64Bit = false))
        assertEquals(DeviceTier.LOW, DeviceCapabilities.classify(totalRamMb = 3072, cores = 4, is64Bit = true))
    }

    @Test
    fun midRangeIsMidTier() {
        // Samsung Galaxy M02s profile: 4 GB, 8× A53 (32-bit ABI build runs LOW)
        assertEquals(DeviceTier.MID, DeviceCapabilities.classify(totalRamMb = 4096, cores = 8, is64Bit = true))
        assertEquals(DeviceTier.MID, DeviceCapabilities.classify(totalRamMb = 6144, cores = 6, is64Bit = true))
    }

    @Test
    fun highEndIsHighTier() {
        assertEquals(DeviceTier.HIGH, DeviceCapabilities.classify(totalRamMb = 8192, cores = 8, is64Bit = true))
    }

    @Test
    fun recommendationsFollowTier() {
        assertEquals(1024, DeviceCapabilities.recommendedNCtx(DeviceTier.LOW))
        assertEquals(2048, DeviceCapabilities.recommendedNCtx(DeviceTier.MID))
        assertEquals(4096, DeviceCapabilities.recommendedNCtx(DeviceTier.HIGH))
        assertEquals(4, DeviceCapabilities.recommendedThreads(DeviceTier.LOW, 8))
        assertEquals(1, DeviceCapabilities.recommendedThreads(DeviceTier.LOW, 1))
        assertEquals(6, DeviceCapabilities.recommendedThreads(DeviceTier.HIGH, 8))
        assertEquals(4, DeviceCapabilities.recommendedThreads(DeviceTier.HIGH, 4))
        assertTrue(DeviceCapabilities.recommendedNBatch(DeviceTier.LOW) < DeviceCapabilities.recommendedNBatch(DeviceTier.HIGH))
    }

    @Test
    fun threadsNeverExceedCores() {
        for (tier in DeviceTier.entries) {
            for (cores in 1..16) {
                assertTrue(DeviceCapabilities.recommendedThreads(tier, cores) <= cores)
            }
        }
    }
}
