package ai.shosta.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards the non-negotiable model spec. These values were verified against
 * the Hugging Face API for gguf/Qwen3.5-2B-GGUF on 2026-12-03 and are
 * cross-checked online by scripts/verify-model-spec.sh (CI job: model-spec).
 *
 * If any of these assertions ever fails, the app would download or verify
 * the WRONG model - do not "fix" the test, fix the spec reconciliation.
 */
class ModelConfigTest {

    @Test
    fun fileNameIsExact() {
        assertEquals("qwen3.5-2b-Q4_K_M.gguf", ModelConfig.FILE_NAME)
    }

    @Test
    fun repoIsExact() {
        assertEquals("gguf/Qwen3.5-2B-GGUF", ModelConfig.HF_REPO)
    }

    @Test
    fun modelNameAndQuantization() {
        assertEquals("Qwen3.5-2B", ModelConfig.MODEL_NAME)
        assertEquals("Q4_K_M", ModelConfig.QUANTIZATION)
        assertEquals("Shosta AI", ModelConfig.DISPLAY_NAME)
    }

    @Test
    fun sizeMatchesHubMetadata() {
        assertEquals(1_312_164_352L, ModelConfig.SIZE_BYTES)
    }

    @Test
    fun sha256MatchesHubMetadata() {
        assertEquals(
            "9a3d0aa6c920f096441139b6a254542da855223fdad06855ea00c6c087fd713d",
            ModelConfig.SHA256,
        )
    }

    @Test
    fun downloadUrlIsHttpsAndPointsAtPinnedRepo() {
        assertTrue(
            ModelConfig.DOWNLOAD_URL.startsWith(
                "https://huggingface.co/gguf/Qwen3.5-2B-GGUF/resolve/main/"
            )
        )
        assertTrue(ModelConfig.DOWNLOAD_URL.endsWith(ModelConfig.FILE_NAME))
    }

    @Test
    fun textOnlyNeverDownloadsVisionProjector() {
        // The prototype is text-only; the separate mmproj file (~668 MB)
        // must never be referenced as a download target.
        assertFalse(ModelConfig.DOWNLOAD_URL.contains("mmproj"))
        assertFalse(ModelConfig.PART_FILE_NAME.contains("mmproj"))
    }

    @Test
    fun saveFileNameIsShostaBrand() {
        // User-facing: the brain file on disk must appear as ShostaAI.gguf.
        assertEquals("ShostaAI.gguf", ModelConfig.SAVE_FILE_NAME)
    }

    @Test
    fun partFileNameIsDerivedFromSaveFileName() {
        assertEquals("${ModelConfig.SAVE_FILE_NAME}.part", ModelConfig.SAVE_PART_FILE_NAME)
        assertEquals(ModelConfig.SAVE_PART_FILE_NAME, ModelConfig.PART_FILE_NAME)
        // Partial names must never collide with final names.
        assertFalse(ModelConfig.SAVE_PART_FILE_NAME == ModelConfig.SAVE_FILE_NAME)
        assertFalse(ModelConfig.SAVE_PART_FILE_NAME.contains("qwen", ignoreCase = true))
        assertFalse(ModelConfig.SAVE_FILE_NAME.contains("qwen", ignoreCase = true))
    }

    @Test
    fun sha256IsLowercaseHex64() {
        assertTrue(ModelConfig.SHA256.matches(Regex("[0-9a-f]{64}")))
    }
}