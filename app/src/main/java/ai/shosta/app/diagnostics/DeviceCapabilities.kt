package ai.shosta.app.diagnostics

import android.app.ActivityManager
import android.content.Context
import android.os.Build

/**
 * Device capability detection & adaptive inference configuration (Master
 * Optimization 002 - universal device support, non-negotiable).
 *
 * Shosta AI is not an M02s-only app. This object detects the hardware at
 * runtime and derives safe inference defaults. The decision logic
 * (classification + recommendations) is pure and unit-tested; only the
 * probing reads Android APIs.
 *
 * Design rules:
 *  - 32-bit ARM (armeabi-v7a) is a first-class citizen, never dropped.
 *  - Defaults prefer stability and memory safety over peak throughput:
 *    on 4 GB devices the KV cache is the scarcest resource.
 *  - GPU/DSP acceleration is NEVER enabled automatically: it cannot be
 *    verified without the physical device (see docs/hardware-compatibility.md).
 *  - Every value here is a DEFAULT; the user can always override in Settings.
 */

/** Coarse performance tier of the device. */
enum class DeviceTier { LOW, MID, HIGH }

/** Static snapshot of the device, safe to display in Settings. */
data class DeviceProfile(
    val abi: String,
    val is64Bit: Boolean,
    val cores: Int,
    val totalRamMb: Long,
    val sdkInt: Int,
    val manufacturer: String,
    val model: String,
    val tier: DeviceTier,
    val recommendedNCtx: Int,
    val recommendedThreads: Int,
    val recommendedNBatch: Int,
) {
    /** One-line human summary for the settings screen. */
    fun summaryLine(): String =
        "$manufacturer $model · $abi · $cores cores · ${totalRamMb / 1024} GB RAM · Android $sdkInt · tier ${tier.name}"
}

object DeviceCapabilities {

    // ------------------------------------------------------------------
    // Pure decision logic (unit-tested on the JVM).
    // ------------------------------------------------------------------

    /** Classification thresholds, documented and stable. */
    internal const val MID_RAM_MB = 3584L      // >= 3.5 GB
    internal const val HIGH_RAM_MB = 6656L     // >= 6.5 GB

    fun classify(totalRamMb: Long, cores: Int, is64Bit: Boolean): DeviceTier {
        if (!is64Bit) return DeviceTier.LOW           // 32-bit: address space is the hard limit
        if (totalRamMb >= HIGH_RAM_MB && cores >= 8) return DeviceTier.HIGH
        if (totalRamMb >= MID_RAM_MB) return DeviceTier.MID
        return DeviceTier.LOW
    }

    /** Context window for the tier. KV cache ~56 KB/token: 4096 costs ~230 MB. */
    fun recommendedNCtx(tier: DeviceTier): Int = when (tier) {
        DeviceTier.LOW -> 1024
        DeviceTier.MID -> 2048
        DeviceTier.HIGH -> 4096
    }

    /** Decode/prefill threads. Default 4 (bandwidth limits); Settings exposes up to 8 for on-device A/B. */
    fun recommendedThreads(tier: DeviceTier, cores: Int): Int = when (tier) {
        DeviceTier.LOW -> 4.coerceAtMost(cores.coerceAtLeast(1))
        DeviceTier.MID -> 4.coerceAtMost(cores.coerceAtLeast(1))
        DeviceTier.HIGH -> 6.coerceAtMost(cores.coerceAtLeast(1))
    }

    /** Prefill chunk size (bounded transient RAM). */
    fun recommendedNBatch(tier: DeviceTier): Int = when (tier) {
        DeviceTier.LOW -> 128
        DeviceTier.MID -> 256
        DeviceTier.HIGH -> 512
    }

    // ------------------------------------------------------------------
    // Android probing (requires a Context).
    // ------------------------------------------------------------------

    fun detect(context: Context): DeviceProfile {
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)
        val totalRamMb = (memInfo.totalMem / (1024 * 1024)).coerceAtLeast(512L)
        val abis = Build.SUPPORTED_ABIS?.toList().orEmpty()
        val abi = abis.firstOrNull() ?: "unknown"
        val is64Bit = abis.any { it in listOf("arm64-v8a", "x86_64") }
        val tier = classify(totalRamMb, cores, is64Bit)
        return DeviceProfile(
            abi = abi,
            is64Bit = is64Bit,
            cores = cores,
            totalRamMb = totalRamMb,
            sdkInt = Build.VERSION.SDK_INT,
            manufacturer = Build.MANUFACTURER ?: "unknown",
            model = Build.MODEL ?: "unknown",
            tier = tier,
            recommendedNCtx = recommendedNCtx(tier),
            recommendedThreads = recommendedThreads(tier, cores),
            recommendedNBatch = recommendedNBatch(tier),
        )
    }
}
