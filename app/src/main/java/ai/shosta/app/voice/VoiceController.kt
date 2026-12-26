package ai.shosta.app.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import androidx.core.content.ContextCompat
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Offline voice engine (Chunk 6): Bangla + English STT and TTS through
 * sherpa-onnx. Nothing here ever touches the network or another process for
 * audio; models live in app-private/app-external storage installed by
 * [VoicePackManager].
 *
 * Lifecycle: heavy objects (recognizer / TTS / AudioRecord / AudioTrack) are
 * created lazily, cached per language, and released by [stopAll] / [release].
 * All native calls are wrapped in runCatching - a corrupt pack or native
 * failure degrades the UI to an honest error state instead of a crash.
 */
class VoiceController(
    private val app: android.app.Application,
    private val scope: CoroutineScope,
) {

    enum class Status { IDLE, LISTENING, TRANSCRIBING, SPEAKING, ERROR }

    data class UiState(
        val status: Status = Status.IDLE,
        val language: String = VoicePacks.LANG_BN,
        val speakReplies: Boolean = false,
        val packsInstalled: Boolean = false,
        val message: String? = null,
    )

    private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val packs = VoicePackManager(app)

    // The first snapshot is computed by initialSnapshot(), which never reads
    // instance state. snapshot() has a defaulted status argument that reads
    // _state, so seeding _state with snapshot() below NPE'd during
    // construction (crash on first composition of MainScreen).
    private val _state = MutableStateFlow(initialSnapshot())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val _transcript = MutableStateFlow<String?>(null)
    /** One-shot: the latest recognized text; UI consumes it into the input field. */
    val transcript: StateFlow<String?> = _transcript.asStateFlow()

    val installState: StateFlow<VoiceInstallState> get() = packs.state

    private val _importState = MutableStateFlow<VoiceImportState>(VoiceImportState.Idle)

    /** State of a SAF "restore voice packs from folder" pass (Settings → Voice). */
    val importState: StateFlow<VoiceImportState> = _importState.asStateFlow()

    // ------------------------------------------------------------------
    // settings
    // ------------------------------------------------------------------

    fun setLanguage(lang: String) {
        val normalized = if (lang.equals(VoicePacks.LANG_EN, ignoreCase = true)) VoicePacks.LANG_EN else VoicePacks.LANG_BN
        prefs.edit().putString(KEY_LANG, normalized).apply()
        releaseEngines()
        publish()
    }

    fun currentLanguage(): String =
        prefs.getString(KEY_LANG, VoicePacks.LANG_BN) ?: VoicePacks.LANG_BN

    fun speakRepliesEnabled(): Boolean = prefs.getBoolean(KEY_SPEAK_REPLIES, false)

    fun setSpeakReplies(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SPEAK_REPLIES, enabled).apply()
        publish()
    }

    // ------------------------------------------------------------------
    // pack installation
    // ------------------------------------------------------------------

    fun installPacks() {
        // packs.state is observed directly by the UI (progress bar / error);
        // nothing to mirror here.
        packs.startInstall(scope)
    }

    fun cancelInstall() = packs.stop()

    fun uninstallPacks() {
        stopAll()
        packs.uninstallAll()
        publish()
    }

    fun packsReady(): Boolean = VoicePacks.forLanguage(currentLanguage()).all { packs.isInstalled(it) }

    /**
     * Startup path (called once per process from the view model):
     *  1) migrate any legacy app-private voice packs into the shared
     *     "Shosta AI" folder when the OS allows it (verify-then-delete),
     *  2) converge the shared manifest with the filesystem,
     *  3) re-detect installed packs so the UI reflects reality.
     *
     * It deliberately does NOT construct the sherpa-onnx engines: they are
     * heavy (50–200 MB each) and the user may never touch voice this
     * session. Detection is cheap (filesystem stats); engine construction
     * happens lazily on first mic/speaker use and is cached per language.
     */
    fun migrateAndWarmUp() {
        runCatching { packs.migrateLegacyToSharedIfPossible() }
            .onFailure { android.util.Log.w("ShostaVoice", "voice migration failed", it) }
        runCatching { packs.reconcileManifest() }
            .onFailure { android.util.Log.w("ShostaVoice", "voice manifest reconcile failed", it) }
        // Publish fresh detection to the UI (packsInstalled etc.) without
        // touching the engines.
        runCatching { refresh() }
            .onFailure { android.util.Log.w("ShostaVoice", "voice detection refresh failed", it) }
    }

    /** True when the TTS packs (not STT) for the current language are installed. */
    fun ttsReady(): Boolean =
        VoicePacks.forLanguage(currentLanguage())
            .filter { it.kind != VoicePackKind.STT }
            .all { packs.isInstalled(it) }

    fun allPacksReady(): Boolean = packs.allInstalled()

    // ------------------------------------------------------------------
    // listening (STT)
    // ------------------------------------------------------------------

    private var recordJob: Job? = null
    private var recorder: AudioRecord? = null
    private var recorded: ShortArray = ShortArray(0)
    @Volatile
    private var recordedLength = 0

    /** True when the caller may record; UI requests the runtime permission. */
    fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    fun startListening() {
        val s = _state.value
        if (s.status == Status.LISTENING || s.status == Status.TRANSCRIBING) return
        if (!hasMicPermission()) {
            fail("Microphone permission is required for voice input.")
            return
        }
        val lang = currentLanguage()
        if (installState.value is VoiceInstallState.Running) {
            fail("Voice packs are still downloading - try again in a moment.")
            return
        }
        if (!packsReady()) {
            fail("Voice models for ${if (lang == VoicePacks.LANG_BN) "Bangla" else "English"} are not installed. Open Settings → Voice to download them (Wi-Fi recommended).")
            return
        }
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val bufferSize = maxOf(minBuf, SAMPLE_RATE / 2)
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize * 2,
            )
        } catch (t: Throwable) {
            fail("Could not open the microphone (${t.message ?: t.javaClass.simpleName}).")
            return
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            fail("Microphone is not available on this device.")
            return
        }
        recorded = ShortArray(MAX_SECONDS * SAMPLE_RATE)
        recordedLength = 0
        recorder = rec
        _state.value = s.copy(status = Status.LISTENING, message = null)
        recordJob = scope.launch(Dispatchers.IO) {
            val chunk = ShortArray(bufferSize)
            try {
                rec.startRecording()
            } catch (t: Throwable) {
                withContext(Dispatchers.Main) { fail("Could not start recording (${t.message ?: "unknown error"}).") }
                return@launch
            }
            while (isActive) {
                val n = try {
                    rec.read(chunk, 0, chunk.size)
                } catch (t: Throwable) { -1 }
                if (n < 0) break
                if (n > 0) {
                    synchronized(this@VoiceController) {
                        if (recordedLength + n <= recorded.size) {
                            System.arraycopy(chunk, 0, recorded, recordedLength, n)
                            recordedLength += n
                        }
                    }
                }
                if (recordedLength >= recorded.size) break // 60 s safety cap
            }
            try { rec.stop() } catch (_: Throwable) {}
            try { rec.release() } catch (_: Throwable) {}
            if (recorder === rec) recorder = null
        }
    }

    /** Stops recording and transcribes the clip; the text lands in [transcript]. */
    fun stopListeningAndTranscribe() {
        val s = _state.value
        if (s.status != Status.LISTENING) return
        _state.value = s.copy(status = Status.TRANSCRIBING, message = null)
        val job = recordJob
        recordJob = null
        job?.cancel()
        scope.launch(Dispatchers.Default) {
            // Let the recorder loop observe cancellation and flush its final
            // chunk before we snapshot the buffer (read() blocks at most one
            // buffer period, ~0.5 s).
            try { kotlinx.coroutines.withTimeout(2_000) { job?.join() } } catch (_: Throwable) {}
            val samples = synchronized(this@VoiceController) {
                recorded.copyOf(recordedLength)
            }
            recorder?.let { rec ->
                try { rec.stop() } catch (_: Throwable) {}
                try { rec.release() } catch (_: Throwable) {}
            }
            recorder = null
            val text = try {
                recognize(samples)
            } catch (t: Throwable) {
                fail("Speech recognition failed (${t.message ?: t.javaClass.simpleName}). The voice models may be corrupt - remove and re-download them in Settings → Voice.")
                return@launch
            }
            if (text.isBlank()) {
                fail("Didn't catch that. Try again, a little closer to the microphone.")
            } else {
                _transcript.value = text.trim()
                _state.value = snapshot(status = Status.IDLE)
            }
        }
    }

    /** Cancels an in-flight recording without transcribing. */
    fun cancelListening() {
        recordJob?.cancel()
        recordJob = null
        recorder?.let { rec ->
            try { rec.stop() } catch (_: Throwable) {}
            try { rec.release() } catch (_: Throwable) {}
        }
        recorder = null
        recordedLength = 0
        if (_state.value.status == Status.LISTENING || _state.value.status == Status.TRANSCRIBING) {
            _state.value = snapshot(status = Status.IDLE)
        }
    }

    fun consumeTranscript() {
        _transcript.value = null
    }

    /** Re-publish current state (e.g. after a background install completes). */
    fun refresh() = publish()

    /** Dismiss a sticky ERROR status back to IDLE. */
    fun clearError() {
        if (_state.value.status == Status.ERROR) {
            _state.value = snapshot(Status.IDLE).copy(message = null)
        }
    }

    /**
     * Restore voice packs from a user-picked SAF tree (e.g. the shared
     * "Shosta AI" folder) instead of re-downloading. Copies are verified
     * with the same layout rules as downloads before being swapped in.
     * Works with All files access OFF — that is the whole point of SAF.
     */
    fun importVoicePacksFromTree(uri: Uri) {
        scope.launch(Dispatchers.IO) {
            _importState.value = VoiceImportState.Running(0, VoicePacks.ALL.size, "")
            try {
                val result = packs.importPacksFromTree(uri) { index, total, title ->
                    _importState.value = VoiceImportState.Running(index, total, title)
                }
                runCatching { packs.reconcileManifest() }
                    .onFailure { android.util.Log.w("ShostaVoice", "manifest reconcile after import failed", it) }
                refresh()
                _importState.value = VoiceImportState.Completed(
                    imported = result.imported,
                    alreadyPresent = result.alreadyPresent,
                    failed = result.failed,
                )
            } catch (e: Exception) {
                android.util.Log.w("ShostaVoice", "voice import failed", e)
                _importState.value = VoiceImportState.Error(
                    e.message ?: "Could not read the picked folder.",
                )
            }
        }
    }

    fun clearVoiceImportState() {
        _importState.value = VoiceImportState.Idle
    }

    // ------------------------------------------------------------------
    // speaking (TTS)
    // ------------------------------------------------------------------

    private var tts: OfflineTts? = null
    private var ttsLanguage: String? = null
    private var audioTrack: AudioTrack? = null
    private var speakJob: Job? = null

    fun speak(rawText: String) {
        val text = VoiceText.speakable(rawText)
        if (text.isBlank()) return
        if (_state.value.status == Status.SPEAKING) {
            stopSpeaking()
            return
        }
        val lang = currentLanguage()
        if (!VoicePacks.forLanguage(lang).filter { it.kind != VoicePackKind.STT }.all { packs.isInstalled(it) }) {
            fail("The ${if (lang == VoicePacks.LANG_BN) "Bangla" else "English"} voice is not installed. Open Settings → Voice to download it.")
            return
        }
        speakJob = scope.launch(Dispatchers.Default) {
            val engine = try {
                synchronized(this@VoiceController) {
                    tts?.takeIf { ttsLanguage == lang } ?: createTts(lang).also {
                        tts = it; ttsLanguage = lang
                    }
                }
            } catch (t: Throwable) {
                fail("Could not load the ${if (lang == VoicePacks.LANG_BN) "Bangla" else "English"} voice (${t.message ?: t.javaClass.simpleName}). The packs may be corrupt - remove and re-download them in Settings → Voice.")
                return@launch
            }
            val audio = try {
                engine.generate(text, sid = 0, speed = 1.0f)
            } catch (t: Throwable) {
                fail("Speech synthesis failed (${t.message ?: t.javaClass.simpleName}).")
                return@launch
            }
            if (audio.samples.isEmpty()) {
                fail("Speech synthesis produced no audio.")
                return@launch
            }
            playAudio(audio.samples, audio.sampleRate)
        }
    }

    /** Auto-speak path: never interrupt current playback. */
    fun speakIfIdle(rawText: String) {
        if (_state.value.status == Status.SPEAKING) return
        speak(rawText)
    }

    fun stopSpeaking() {
        speakJob?.cancel()
        speakJob = null
        audioTrack?.let { track ->
            try { track.stop() } catch (_: Throwable) {}
            try { track.release() } catch (_: Throwable) {}
        }
        audioTrack = null
        if (_state.value.status == Status.SPEAKING) {
            _state.value = snapshot(status = Status.IDLE)
        }
    }

    private suspend fun playAudio(samples: FloatArray, sampleRate: Int) {
        val pcm = ShortArray(samples.size) { i ->
            (samples[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
        }
        val bytes = pcm.size * 2
        val track = try {
            if (Build.VERSION.SDK_INT >= 23) {
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build(),
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build(),
                    )
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .setBufferSizeInBytes(bytes)
                    .build()
            } else {
                @Suppress("DEPRECATION")
                AudioTrack(
                    AudioManager.STREAM_MUSIC,
                    sampleRate,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bytes,
                    AudioTrack.MODE_STATIC,
                )
            }
        } catch (t: Throwable) {
            fail("Could not play audio (${t.message ?: t.javaClass.simpleName}).")
            return
        }
        audioTrack = track
        _state.value = snapshot(status = Status.SPEAKING)
        try {
            track.write(pcm, 0, pcm.size)
            track.play()
            val totalFrames = pcm.size
            while (_state.value.status == Status.SPEAKING) {
                val pos = try { track.playbackHeadPosition } catch (_: Throwable) { totalFrames }
                if (pos >= totalFrames - 1) break
                delay(60)
            }
        } catch (t: Throwable) {
            if (t !is kotlinx.coroutines.CancellationException) {
                fail("Audio playback failed (${t.message ?: t.javaClass.simpleName}).")
            } else {
                throw t
            }
        } finally {
            try { track.stop() } catch (_: Throwable) {}
            try { track.release() } catch (_: Throwable) {}
            if (audioTrack === track) audioTrack = null
        }
        if (_state.value.status == Status.SPEAKING) {
            _state.value = snapshot(status = Status.IDLE)
        }
    }

    // ------------------------------------------------------------------
    // engines
    // ------------------------------------------------------------------

    private var recognizer: OnlineRecognizer? = null
    private var recognizerLanguage: String? = null

    private fun recognize(samples: ShortArray): String {
        if (samples.isEmpty()) return ""
        val lang = currentLanguage()
        val engine = synchronized(this@VoiceController) {
            recognizer?.takeIf { recognizerLanguage == lang } ?: createRecognizer(lang).also {
                recognizer = it; recognizerLanguage = lang
            }
        }
        val floats = FloatArray(samples.size) { samples[it] / 32768.0f }
        val stream = engine.createStream()
        try {
            stream.acceptWaveform(floats, SAMPLE_RATE)
            stream.inputFinished()
            while (engine.isReady(stream)) engine.decode(stream)
            return engine.getResult(stream).text
        } finally {
            try { stream.release() } catch (_: Throwable) {}
        }
    }

    private fun createRecognizer(lang: String): OnlineRecognizer {
        val dir = File(packs.voiceRootDir(), if (lang == VoicePacks.LANG_BN) VoicePacks.BN_STT.installDirName else VoicePacks.EN_STT.installDirName)
        val encoder = findOnnx(dir, "encoder", preferInt8 = true)
        val decoder = findOnnx(dir, "decoder", preferInt8 = false)
        val joiner = findOnnx(dir, "joiner", preferInt8 = true)
        val tokens = File(dir, "tokens.txt")
        require(encoder != null && decoder != null && joiner != null && tokens.isFile) {
            "voice pack is incomplete (missing encoder/decoder/joiner/tokens)"
        }
        val modelType = if (lang == VoicePacks.LANG_BN) "zipformer2" else "zipformer"
        return OnlineRecognizer(
            assetManager = null,
            config = OnlineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80, dither = 0f),
                modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = encoder.absolutePath,
                        decoder = decoder.absolutePath,
                        joiner = joiner.absolutePath,
                    ),
                    tokens = tokens.absolutePath,
                    numThreads = 2,
                    debug = false,
                    provider = "cpu",
                    modelType = modelType,
                ),
                enableEndpoint = false,
            ),
        )
    }

    private fun createTts(lang: String): OfflineTts {
        val isBn = lang == VoicePacks.LANG_BN
        val spec = if (isBn) VoicePacks.BN_TTS else VoicePacks.EN_TTS
        val dir = File(packs.voiceRootDir(), spec.installDirName)
        val model = findOnnx(dir, "", preferInt8 = true)
            ?: dir.walkTopDown().firstOrNull { it.isFile && it.name.endsWith(".onnx", true) }
        val tokens = dir.walkTopDown().firstOrNull { it.isFile && it.name == "tokens.txt" }
        // sherpa-onnx v2 ignores espeak `data_dir`. The Bengali model has a
        // built-in character frontend (no extra files); the English Piper
        // model reads the shared en-US lexicon downloaded as a raw file.
        val lexicon = if (isBn) {
            ""
        } else {
            val raw = VoicePacks.LEXICON_EN.rawFileName ?: "lexicon-en-us.txt"
            File(packs.voiceRootDir(), "${VoicePacks.LEXICON_EN.installDirName}/$raw").absolutePath
        }
        require(model != null && tokens != null) {
            "voice pack is incomplete (missing model/tokens)"
        }
        if (lexicon.isNotEmpty()) {
            require(File(lexicon).isFile) {
                "English voice pack is incomplete (missing lexicon-en-us.txt)"
            }
        }
        return OfflineTts(
            assetManager = null,
            config = OfflineTtsConfig(
                model = OfflineTtsModelConfig(
                    vits = OfflineTtsVitsModelConfig(
                        model = model.absolutePath,
                        tokens = tokens.absolutePath,
                        lexicon = lexicon,
                    ),
                    numThreads = 2,
                    debug = false,
                    provider = "cpu",
                ),
                maxNumSentences = 1,
            ),
        )
    }

    private fun findOnnx(dir: File, prefix: String, preferInt8: Boolean): File? {
        val matches = dir.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".onnx", true) && (prefix.isEmpty() || it.name.startsWith(prefix, true)) }
            .toList()
        if (matches.isEmpty()) return null
        val preferred = matches.filter { it.name.contains("int8", true) }
        val pool = if (preferInt8 && preferred.isNotEmpty()) preferred else matches.filterNot { it.name.contains("int8", true) }.ifEmpty { matches }
        return pool.minByOrNull { it.length() }
    }

    private fun releaseEngines() {
        synchronized(this@VoiceController) {
            recognizer?.let { runCatching { it.release() } }
            recognizer = null
            recognizerLanguage = null
            tts?.let { runCatching { it.free() } }
            tts = null
            ttsLanguage = null
        }
    }

    /** Stops recording, playback and releases every native handle. */
    fun stopAll() {
        cancelListening()
        stopSpeaking()
    }

    fun release() = stopAll().also { releaseEngines() }

    // ------------------------------------------------------------------

    /**
     * Seed for [_state] used exactly once, before [_state] is assigned.
     * Depends only on prefs/files (already initialized above) and never on
     * instance state, so it is safe to call at construction time.
     */
    private fun initialSnapshot(): UiState =
        UiState(
            status = Status.IDLE,
            language = currentLanguage(),
            speakReplies = speakRepliesEnabled(),
            packsInstalled = packsReady(),
            message = null,
        )

    private fun snapshot(status: Status = _state.value.status): UiState =
        UiState(
            status = status,
            language = currentLanguage(),
            speakReplies = speakRepliesEnabled(),
            packsInstalled = packsReady(),
            message = if (status == Status.ERROR) _state.value.message else null,
        )

    private fun publish() {
        _state.value = snapshot()
    }

    private fun fail(message: String) {
        _state.value = snapshot(Status.ERROR).copy(message = message)
    }

    companion object {
        private const val PREFS = "shosta_settings"
        private const val KEY_LANG = "voice_language"
        private const val KEY_SPEAK_REPLIES = "voice_speak_replies"
        private const val SAMPLE_RATE = 16000
        private const val MAX_SECONDS = 60
    }
}
