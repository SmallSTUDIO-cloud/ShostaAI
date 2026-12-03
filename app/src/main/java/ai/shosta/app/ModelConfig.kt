package ai.shosta.app

/**
 * Single source of truth for the model shipped with Shosta AI prototype 001.
 *
 * Verified against the Hugging Face repository metadata on 2026-12-03:
 *   repo     gguf/Qwen3.5-2B-GGUF
 *   file     qwen3.5-2b-Q4_K_M.gguf
 *   size     1,312,164,352 bytes (~1.31 GB)
 *   sha256   9a3d0aa6c920f096441139b6a254542da855223fdad06855ea00c6c087fd713d
 *
 * These values are also checked by CI (scripts/verify-model-spec.sh) and by
 * the unit test ModelConfigTest. Do not change them without re-verifying
 * against https://huggingface.co/api/models/gguf/Qwen3.5-2B-GGUF/tree/main
 */
object ModelConfig {
    /** Name shown in the UI, e.g. "Qwen3.5-2B Q4_K_M". */
    const val DISPLAY_NAME = "Qwen3.5-2B Q4_K_M"

    const val MODEL_NAME = "Qwen3.5-2B"
    const val QUANTIZATION = "Q4_K_M"
    const val FILE_NAME = "qwen3.5-2b-Q4_K_M.gguf"
    const val SIZE_BYTES = 1_312_164_352L
    const val SHA256 = "9a3d0aa6c920f096441139b6a254542da855223fdad06855ea00c6c087fd713d"
    const val HF_REPO = "gguf/Qwen3.5-2B-GGUF"
    const val DOWNLOAD_URL = "https://huggingface.co/$HF_REPO/resolve/main/$FILE_NAME"

    /** Approximate sizes for human-readable display. */
    val APPROX_SIZE_GB: Double = SIZE_BYTES / 1_000_000_000.0   // 1.31
    val APPROX_SIZE_GIB: Double = SIZE_BYTES / 1_073_741_824.0  // 1.22

    /** Recommended shared-storage folder (guidance text; user picks via SAF). */
    const val FOLDER_HINT = "Download/ShostaAI/Models"

    /** Partial-download file name used while transferring. */
    const val PART_FILE_NAME = "$FILE_NAME.part"
}