package ai.shosta.app.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards the generation-limit contract (Performance Optimization 001).
 *
 * Shipping default MUST be unlimited: the native engine only stops for EOS,
 * user abort, context exhaustion, or a genuine error. A positive
 * [EngineParams.maxNewTokens] exists for debugging/testing only. This test
 * fails if someone re-introduces an application-imposed response-length
 * ceiling (previously a hard 512-token cap).
 */
class EngineParamsTest {

    @Test
    fun defaultMaxNewTokensIsUnlimited() {
        // 0 or negative == unlimited (native contract: params_.max_new_tokens > 0
        // is required before any cap is applied).
        assertTrue(
            "default maxNewTokens must be <= 0 (unlimited), was " + EngineParams().maxNewTokens,
            EngineParams().maxNewTokens <= 0
        )
    }

    @Test
    fun explicitCapRemainsAvailable() {
        // A positive cap is still legal - it is just never the default.
        val capped = EngineParams(maxNewTokens = 512)
        assertEquals(512, capped.maxNewTokens)
    }

    @Test
    fun defaultContextIsDeviceSafe() {
        // 1024 tokens is the documented low-RAM ARMv7 default; the user can
        // raise it to 4096 in Settings. Guard against accidental inflation
        // (KV cache grows linearly with nCtx and the device has 4 GB RAM).
        assertEquals(1024, EngineParams().nCtx)
    }

    @Test
    fun defaultBatchChunkIsSane() {
        // Prefill chunk size: bounded transient RAM during prompt processing.
        assertTrue(EngineParams().nBatch in 16..1024)
    }
}
