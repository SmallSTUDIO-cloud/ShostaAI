package ai.shosta.app.voice

/**
 * Offline voice (Chunk 6): the five downloadable packs that power Bangla +
 * English speech-to-text and text-to-speech. They are fetched from the
 * official GitHub release assets on first use (the same trust channel as the
 * on-device brain) and are NEVER reached at chat time.
 *
 * TTS text frontends under sherpa-onnx v2.0.4: the VITS `data_dir`
 * (espeak-ng) is IGNORED since v2.0.0, so every model here is usable without
 * an external phonemizer - the Bengali model has a built-in character
 * frontend (`frontend=characters` in its ONNX metadata) and the English
 * Piper model uses the shared en-US lexicon. Both were chosen for that
 * reason; see docs/adr/0009-offline-voice-implementation.md.
 *
 * Sizes are the exact byte counts reported by the GitHub asset API and are
 * enforced after download; a mismatch is treated as corruption and retried.
 * No SHA-256 is published for these assets (GitHub reports `digest=MISSING`),
 * so integrity = exact size + a successful engine load after extraction.
 * See docs/adr/0009-offline-voice-implementation.md.
 */
enum class VoicePackKind { STT, TTS, LEXICON }

data class VoicePackSpec(
    val id: String,
    val title: String,
    val url: String,
    /** Exact expected size of the .tar.bz2 asset in bytes. */
    val archiveBytes: Long,
    val installDirName: String,
    val kind: VoicePackKind,
    /** Minimum count of *.onnx model files that must exist after extraction. */
    val minOnnxFiles: Int,
    /** Minimum count of regular files that must exist after extraction. */
    val minFiles: Int,
    /**
     * Non-null for packs that are a single plain file (e.g. the English
     * lexicon): the asset is downloaded as-is, never extracted, and is
     * stored as `<installDirName>/<rawFileName>`.
     */
    val rawFileName: String? = null,
) {
    val archiveName: String get() = url.substringAfterLast('/')
}

object VoicePacks {
    private const val ASR = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models"
    private const val TTS = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models"

    /** English first-release voice language codes: "en" | "bn". */
    const val LANG_EN = "en"
    const val LANG_BN = "bn"

    val BN_STT = VoicePackSpec(
        id = "stt-bn",
        title = "Bengali speech recognition (Vosk streaming Zipformer2)",
        url = "$ASR/sherpa-onnx-streaming-zipformer-bn-vosk-2026-02-09.tar.bz2",
        archiveBytes = 87_289_525L,
        installDirName = "stt-bn",
        kind = VoicePackKind.STT,
        minOnnxFiles = 3,
        minFiles = 5,
    )

    val EN_STT = VoicePackSpec(
        id = "stt-en",
        title = "English speech recognition (20M streaming Zipformer, int8)",
        url = "$ASR/sherpa-onnx-streaming-zipformer-en-20M-2023-02-17.tar.bz2",
        archiveBytes = 127_887_156L,
        installDirName = "stt-en",
        kind = VoicePackKind.STT,
        minOnnxFiles = 3,
        minFiles = 4,
    )

    val BN_TTS = VoicePackSpec(
        id = "tts-bn",
        title = "Bengali voice (Coqui custom female, char frontend)",
        url = "$TTS/vits-coqui-bn-custom_female.tar.bz2",
        archiveBytes = 108_053_596L,
        installDirName = "tts-bn",
        kind = VoicePackKind.TTS,
        minOnnxFiles = 1,
        minFiles = 2,
    )

    val EN_TTS = VoicePackSpec(
        id = "tts-en",
        title = "English voice (Piper en_US LJSpeech, medium, int8)",
        url = "$TTS/vits-piper-en_US-ljspeech-medium-int8.tar.bz2",
        archiveBytes = 21_090_429L,
        installDirName = "tts-en",
        kind = VoicePackKind.TTS,
        minOnnxFiles = 1,
        minFiles = 2,
    )

    /**
     * Shared en-US pronunciation lexicon required by the Piper VITS model.
     * Downloaded as a raw file (not an archive).
     */
    val LEXICON_EN = VoicePackSpec(
        id = "lexicon-en-us",
        title = "English pronunciation lexicon (en-US, shared)",
        url = "$TTS/lexicon-en-us.txt",
        archiveBytes = 6_305_773L,
        installDirName = "lexicon-en-us",
        kind = VoicePackKind.LEXICON,
        minOnnxFiles = 0,
        minFiles = 1,
        rawFileName = "lexicon-en-us.txt",
    )

    /** Order matters: download biggest pack last so progress stays snappy. */
    val ALL: List<VoicePackSpec> = listOf(LEXICON_EN, EN_TTS, BN_TTS, BN_STT, EN_STT)

    /** Packs required to STT/TTS a single language. */
    fun forLanguage(lang: String): List<VoicePackSpec> = when (lang.lowercase()) {
        LANG_BN -> listOf(BN_TTS, BN_STT)
        else -> listOf(LEXICON_EN, EN_TTS, EN_STT)
    }

    const val TOTAL_BYTES: Long = 87_289_525L + 127_887_156L + 108_053_596L + 21_090_429L + 6_305_773L
}
