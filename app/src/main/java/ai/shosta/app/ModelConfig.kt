package ai.shosta.app

/**
 * Single source of truth for the brain shipped with Shosta AI.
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
 *
 * NOTE (0.2.0, user-facing identity): the brain is branded "Shosta AI"
 * everywhere the user can see it. The downloaded brain file is saved and
 * registered on disk as ShostaAI.gguf (see SAVE_FILE_NAME). The Hub-side
 * FILE_NAME / HF_REPO / DOWNLOAD_URL / SHA256 constants are unchanged and
 * remain the verification source of truth.
 */
object ModelConfig {
    /** Name shown in the UI and in Settings / diagnostics exports. */
    const val DISPLAY_NAME = "Shosta AI"

    /** Kept for internal diagnostics/spec parity; never shown to users. */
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

    /** File name the user sees in their chosen folder once the brain is installed. */
    const val SAVE_FILE_NAME = "ShostaAI.gguf"

    /** Partial-download file name used while transferring. */
    const val SAVE_PART_FILE_NAME = "$SAVE_FILE_NAME.part"

    /** @deprecated kept only for legacy adoption scans; do not create files with this name. */
    const val LEGACY_SAVE_FILE_NAME = FILE_NAME

    /** @deprecated use [SAVE_PART_FILE_NAME]; kept as the partial name too. */
    const val PART_FILE_NAME = SAVE_PART_FILE_NAME
}