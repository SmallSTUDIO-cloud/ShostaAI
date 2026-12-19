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
        // 6 GB class devices
        assertEquals(DeviceTier.MID, DeviceCapabilities.classify(totalRamMb = 6144, cores = 6, is64Bit = true))
        assertEquals(DeviceTier.MID, DeviceCapabilities.classify(totalRamMb = 5376, cores = 8, is64Bit = true))
    }

    @Test
    fun fourGbDeviceIsLowTier() {
        // Samsung Galaxy M02s profile: 4 GB -> LOW -> 6k context allocation
        assertEquals(DeviceTier.LOW, DeviceCapabilities.classify(totalRamMb = 4096, cores = 8, is64Bit = true))
        assertEquals(DeviceTier.LOW, DeviceCapabilities.classify(totalRamMb = 4096, cores = 8, is64Bit = false))
    }

    @Test
    fun highEndIsHighTier() {
        assertEquals(DeviceTier.HIGH, DeviceCapabilities.classify(totalRamMb = 8192, cores = 8, is64Bit = true))
        assertEquals(DeviceTier.HIGH, DeviceCapabilities.classify(totalRamMb = 7424, cores = 6, is64Bit = true))
        assertEquals(DeviceTier.HIGH, DeviceCapabilities.classify(totalRamMb = 12288, cores = 8, is64Bit = true))
        assertEquals(DeviceTier.LOW, DeviceCapabilities.classify(totalRamMb = 12288, cores = 8, is64Bit = false))
    }

    @Test
    fun recommendationsFollowTier() {
        assertEquals(6144, DeviceCapabilities.recommendedNCtx(DeviceTier.LOW))
        assertEquals(12288, DeviceCapabilities.recommendedNCtx(DeviceTier.MID))
        assertEquals(20480, DeviceCapabilities.recommendedNCtx(DeviceTier.HIGH))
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
