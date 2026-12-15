package ai.shosta.app.diagnostics

/**
 * Context-window budgeting for Shosta AI (0.2.0).
 *
 * Why this exists
 * ---------------
 * The KV cache is allocated ONCE at model load (native, fixed size). It is the
 * scarcest resource on low-RAM phones. The 0.2.0 "auto token manager" never
 * grows the KV allocation at runtime - that would require a model reload. It
 * instead scales the EFFECTIVE context (how much history the app will plan a
 * prompt from, how soon it compacts, and how much output reserve it keeps)
 * between a floor and the allocated KV size, using live free-RAM readings.
 *
 * When the device has headroom the effective budget rises toward the
 * allocation; when free RAM drops the effective budget steps DOWN to a coarser
 * ladder rung (with hysteresis in the caller) so the app stops silently
 * starving other apps - and the OOM killer - of memory. Growth never exceeds
 * what was allocated at load; reported numbers are always labelled estimates.
 *
 * All functions are pure (no Android APIs) so the policy is unit-tested on
 * the JVM.
 */
object ContextBudget {

    // ------------------------------------------------------------------
    // Allocation table (the user-approved 0.2.0 mapping by total RAM)
    // ------------------------------------------------------------------
    const val LOW_DEFAULT = 6144      // <= ~5.25 GB RAM (4 GB class)
    const val MID_DEFAULT = 12288     // ~5.25 - 7.25 GB (6 GB class)
    const val HIGH_DEFAULT = 20480    // >= ~7.25 GB (8/10/12 GB+)
    const val HIGH_MAX = 32768        // pickable maximum on HIGH
    const val HIGH_MIN_PICK = 4096    // pickable minimum on HIGH
    const val MID_MIN_PICK = 1024
    const val LOW_MIN_PICK = 512
    const val MID_MAX = 12288
    const val LOW_MAX = 6144

    /**
     * Effective-budget floor the auto manager never crosses, even under
     * pressure. (The user can still pick a smaller explicit value manually.)
     */
    const val MIN_RUNTIME = 2048

    /** Approximate KV cost per token (llama.cpp, fp16 cache, this model). */
    const val KV_BYTES_PER_TOKEN: Long = 56L * 1024

    /** Free RAM that must remain after KV cache for the OS/apps to live. */
    const val MIN_FREE_AFTER_KV: Long = 128L * 1024 * 1024

    /** Ladder rungs (tokens) from largest to smallest. */
    val LADDER: List<Int> = listOf(
        32768, 24576, 20480, 16384, 12288, 8192, 6144, 4096, 2048,
    )

    /** Default allocation for a tier. */
    fun allocDefaultForTier(tier: DeviceTier): Int = when (tier) {
        DeviceTier.LOW -> LOW_DEFAULT
        DeviceTier.MID -> MID_DEFAULT
        DeviceTier.HIGH -> HIGH_DEFAULT
    }

    /** User-pickable range for the tier (Settings slider). */
    fun pickRangeForTier(tier: DeviceTier): IntRange = when (tier) {
        DeviceTier.LOW -> LOW_MIN_PICK..LOW_MAX
        DeviceTier.MID -> MID_MIN_PICK..MID_MAX
        DeviceTier.HIGH -> HIGH_MIN_PICK..HIGH_MAX
    }

    /** Clamp a user pick to the tier's pick range. */
    fun clampPickForTier(tier: DeviceTier, requested: Int): Int {
        val range = pickRangeForTier(tier)
        return requested.coerceIn(range.first, range.last)
    }

    /** Estimated KV cache bytes for [nCtx] fp16 tokens. */
    fun kvEstimateBytes(nCtx: Int): Long = nCtx.coerceAtLeast(0) * KV_BYTES_PER_TOKEN

    /**
     * Per-tier free-RAM watermark (bytes). Below this, the auto manager steps
     * the effective budget DOWN one ladder rung. HYSTERESIS is applied by the
     * caller (two consecutive readings) - this function is one reading.
     */
    fun watermarkBytes(tier: DeviceTier): Long = when (tier) {
        DeviceTier.LOW -> 350L * 1024 * 1024
        DeviceTier.MID -> 700L * 1024 * 1024
        DeviceTier.HIGH -> 1_200L * 1024 * 1024
    }

    /** Headroom (bytes) above which the auto manager may step UP one rung. */
    fun headroomBytes(tier: DeviceTier): Long = watermarkBytes(tier) + watermarkBytes(tier) / 2

    data class AllocResult(
        /** KV tokens to allocate natively at load time (after fallbacks). */
        val alloc: Int,
        /** What the user (or the tier default) asked for before fallbacks. */
        val requested: Int,
        /** True when the free-RAM fallback reduced the allocation. */
        val fallbackApplied: Boolean,
        /** Short human-readable explanation for diagnostics. */
        val reason: String,
    )

    private fun rungsFor(ceiling: Int): List<Int> {
        val rungs = LADDER.filter { it <= ceiling }.toMutableList()
        if (rungs.isEmpty()) rungs.add(MIN_RUNTIME)
        if (rungs.last() != MIN_RUNTIME) rungs.add(MIN_RUNTIME)
        return rungs
    }

    private fun fitsFreeRam(nCtx: Int, availBytes: Long): Boolean =
        availBytes >= kvEstimateBytes(nCtx) + MIN_FREE_AFTER_KV

    /**
     * Load-time allocation. Starts from the user's pick (or the tier default),
     * then applies the availability fallback chain (largest ladder rung not
     * exceeding the request first; e.g. pick 20480 -> 20480, 16384, 12288 ...).
     * Fits are checked against free RAM at load; if nothing fits, the smallest
     * ladder rung is returned and the load may still fail - surfacing as the
     * normal load error, never a silent wrong-size load.
     */
    fun loadAllocContext(
        tier: DeviceTier,
        userPick: Int?,
        availBytes: Long,
    ): AllocResult {
        val requested = userPick?.let { clampPickForTier(tier, it) } ?: allocDefaultForTier(tier)
        if (availBytes < 0) {
            // Availability could not be probed: honor the request rather than
            // silently shrink the context; a genuinely impossible allocation
            // surfaces as the normal, readable load error.
            return AllocResult(requested, requested, false, "free RAM unknown; requested allocation unchanged")
        }
        for (rung in rungsFor(requested)) {
            if (fitsFreeRam(rung, availBytes)) {
                return AllocResult(
                    alloc = rung,
                    requested = requested,
                    fallbackApplied = rung != requested,
                    reason = if (rung == requested) {
                        "allocated requested context ($rung)"
                    } else {
                        "free RAM ${availBytes / (1024 * 1024)} MB is not enough for $requested tokens; allocated $rung"
                    },
                )
            }
        }
        val smallest = rungsFor(requested).last()
        return AllocResult(
            alloc = smallest,
            requested = requested,
            fallbackApplied = true,
            reason = "free RAM ${availBytes / (1024 * 1024)} MB cannot fit any ladder rung; using minimum $smallest",
        )
    }

    /**
     * One runtime reading of the auto manager. [currentEffective] is the
     * current effective budget (starts at the allocated KV size); [ceiling] is
     * the maximum the effective budget may reach (the allocation; or the
     * user's pick when auto mode uses a tighter ceiling).
     *
     * Returns the NEW effective budget (may equal [currentEffective]).
     * The CALLER must apply hysteresis: only step DOWN after two consecutive
     * pressure readings and only step UP after two consecutive headroom
     * readings, and must not apply a change mid-generation.
     */
    fun computeRuntimeBudget(
        currentEffective: Int,
        ceiling: Int,
        availBytes: Long,
        tier: DeviceTier,
    ): Int {
        val effectiveCeiling = ceiling.coerceAtLeast(MIN_RUNTIME)
        val current = currentEffective.coerceIn(MIN_RUNTIME, effectiveCeiling)
        val watermark = watermarkBytes(tier)
        val headroom = headroomBytes(tier)
        return when {
            availBytes < watermark -> stepDown(current)
            availBytes >= headroom -> stepUp(current, effectiveCeiling)
            else -> current
        }
    }

    fun stepDown(current: Int): Int {
        val lower = LADDER.filter { it < current }
        return if (lower.isEmpty()) MIN_RUNTIME else lower.first()
    }

    fun stepUp(current: Int, ceiling: Int): Int {
        val upper = LADDER.filter { it > current && it <= ceiling }
        return if (upper.isEmpty()) ceiling.coerceAtMost(LADDER.first()) else upper.last()
    }
}
