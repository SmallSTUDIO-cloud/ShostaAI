package ai.shosta.app.viewmodel

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import ai.shosta.app.ModelConfig
import ai.shosta.app.chat.ChatViewModel
import ai.shosta.app.download.DownloadState
import ai.shosta.app.download.ModelDownloader
import ai.shosta.app.download.humanBytes
import ai.shosta.app.engine.EngineParams
import ai.shosta.app.engine.LlamaEngine
import ai.shosta.app.storage.ModelRepository
import ai.shosta.app.storage.RegisteredModel
import ai.shosta.app.diagnostics.DeviceCapabilities
import ai.shosta.app.util.BatteryProbe
import ai.shosta.app.util.CrashReports
import ai.shosta.app.util.CpuProbe
import ai.shosta.app.util.NetworkProbe
import ai.shosta.app.util.ThermalProbe
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The six model states required by the product spec. */
sealed interface ModelPhase {
    data object NotInstalled : ModelPhase
    data object Downloading : ModelPhase
    data object Verifying : ModelPhase
    data object Loading : ModelPhase
    data object Ready : ModelPhase
    data class Error(val message: String) : ModelPhase
}

data class SettingsSnapshot(
    val nCtx: Int,
    val nThreads: Int,
    val enableThinking: Boolean,
)

data class AppState(
    val phase: ModelPhase = ModelPhase.NotInstalled,
    val download: DownloadState = DownloadState.Idle,
    val loadProgress: Float = 0f,
    val registered: RegisteredModel? = null,
    /** True when a previously downloaded model exists but access was lost (e.g. reinstall). */
    val permissionLost: Boolean = false,
    /** True only while the native model is actually resident in memory. */
    val isModelLoaded: Boolean = false,
)

/**
 * Owns the model lifecycle: discovery, download, SHA-256 verification,
 * registration, loading, and the settings that parameterize inference.
 *
 * Chat generation itself lives in [ChatViewModel]; both share the singleton
 * [LlamaEngine].
 */
class ModelManagerViewModel(app: Application) : AndroidViewModel(app) {

    private val repo = ModelRepository(app)
    private val downloader = ModelDownloader(repo, viewModelScope)
    private val settingsPrefs = app.getSharedPreferences("shosta_settings", Context.MODE_PRIVATE)

    // Declaration order matters: _settings (below) is eagerly initialized and
    // its default depends on the device profile. The lazy must be declared
    // BEFORE _settings or currentSettings() reads a null delegate - that was
    // the 002 startup crash (NullPointerException in <init>).
    private val deviceProfileLazy by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        DeviceCapabilities.detect(getApplication())
    }

    private fun deviceProfile() = deviceProfileLazy

    private fun defaultThreads(): Int = deviceProfile().recommendedThreads

    private val _state = MutableStateFlow(AppState())
    val state: StateFlow<AppState> = _state.asStateFlow()

    private val _settings = MutableStateFlow(currentSettings())
    val settings: StateFlow<SettingsSnapshot> = _settings.asStateFlow()

    init {
        // Forward download progress/errors into the app state.
        viewModelScope.launch {
            downloader.state.collect { ds ->
                _state.update { it.copy(download = ds) }
                when (ds) {
                    is DownloadState.Completed -> verifyAndRegister()
                    is DownloadState.Error -> if (!ds.retrying) {
                        _state.update { it.copy(phase = ModelPhase.Error(ds.message)) }
                    }
                    else -> Unit
                }
            }
        }
        viewModelScope.launch { refreshOnStartup() }
    }

    // ------------------------------------------------------------------
    // Startup / discovery
    // ------------------------------------------------------------------

    private suspend fun refreshOnStartup() = withContext(Dispatchers.IO) {
        try {
            val app = getApplication<Application>()
            // DIAGNOSTIC BUILD (002 safe-mode): NEVER auto-load the native
            // model at startup - the build must boot to the UI so the crash
            // evidence dialog can show and the load can be triggered on demand
            // via the on-screen diagnostic button. Without this, every launch
            // can die before any UI exists and zero evidence becomes visible.
            val evidence = CrashReports.hasAny(app)
            CrashReports.appendBreadcrumb(
                app,
                "refreshOnStartup: evidence=$evidence, auto-load SUPPRESSED (safe-mode diagnostic build)",
            )
            val crashGuard = true
            CrashReports.appendBreadcrumb(app, "refreshOnStartup: crashGuard=$crashGuard")
            val reg = repo.registeredModel()
            when {
                reg == null -> _state.update {
                    it.copy(phase = ModelPhase.NotInstalled, registered = null, permissionLost = false)
                }
                crashGuard -> {
                    CrashReports.appendBreadcrumb(app, "auto-load SKIPPED (safe-mode diagnostic build)")
                    _state.update {
                        it.copy(phase = ModelPhase.NotInstalled, registered = reg, permissionLost = false)
                    }
                }
                reg.verified && repo.modelUriStillAccessible(reg.uri) -> {
                    CrashReports.appendBreadcrumb(app, "auto-load: verified, opening model pfd")
                    loadModel(reg)
                }
                else -> _state.update {
                    it.copy(phase = ModelPhase.NotInstalled, registered = reg, permissionLost = true)
                }
            }
        } catch (t: Throwable) {
            // Emergency (002): never let the startup probe take the process
            // down - surface it as a visible error state instead.
            _state.update {
                it.copy(
                    phase = ModelPhase.Error(
                        "startup discovery failed: ${t.message ?: t.javaClass.simpleName}"
                    ),
                    isModelLoaded = false,
                )
            }
        }
    }

    /** Called after the user picked the shared-storage folder (SAF tree). */
    fun onFolderPicked(uri: Uri) {
        viewModelScope.launch {
            repo.saveTreeUri(uri)
            val reg = repo.registeredModel()
            if (reg != null && reg.verified && repo.modelUriStillAccessible(reg.uri)) {
                // Validate-before-download: a usable model is already there.
                _state.update { it.copy(phase = ModelPhase.NotInstalled) }
                loadModel(reg)
            } else {
                startDownload(uri)
            }
        }
    }

    fun startDownload(treeUri: Uri? = repo.savedTreeUri()) {
        val uri = treeUri ?: return
        _state.update { it.copy(phase = ModelPhase.Downloading, permissionLost = false) }
        downloader.start(uri)
    }

    fun pauseDownload() = downloader.pause()

    fun resumeDownload() {
        repo.savedTreeUri()?.let { uri ->
            _state.update { it.copy(phase = ModelPhase.Downloading) }
            downloader.start(uri)
        }
    }

    fun cancelDownload() {
        repo.savedTreeUri()?.let { downloader.cancel(it) }
        _state.update { it.copy(phase = ModelPhase.NotInstalled) }
    }

    fun retryDownload() {
        repo.savedTreeUri()?.let { startDownload(it) }
    }

    // ------------------------------------------------------------------
    // Verification + registration (only a hash-verified file becomes "installed")
    // ------------------------------------------------------------------

    private suspend fun verifyAndRegister() = withContext(Dispatchers.IO) {
        _state.update { it.copy(phase = ModelPhase.Verifying, loadProgress = 0f) }
        try {
            val treeUri = repo.savedTreeUri()
                ?: throw IllegalStateException("download folder is unknown - pick it again")
            val part = repo.findChild(treeUri, ModelConfig.PART_FILE_NAME)
            val final = repo.findChild(treeUri, ModelConfig.FILE_NAME)
            val src = part ?: final
                ?: throw IllegalStateException("the downloaded file could not be found in the folder")

            val size = repo.querySize(src)
            if (size > 0 && size != ModelConfig.SIZE_BYTES) {
                throw IllegalStateException(
                    "file size mismatch: got $size bytes, expected ${ModelConfig.SIZE_BYTES}"
                )
            }

            val hash = repo.sha256(src)
            if (!hash.equals(ModelConfig.SHA256, ignoreCase = true)) {
                throw IllegalStateException(
                    "SHA-256 verification FAILED - the file was rejected.\n" +
                        "expected: ${ModelConfig.SHA256}\n" +
                        "actual:   $hash\n" +
                        "Press Retry to download it again."
                )
            }

            var registeredUri = src
            if (part != null) {
                if (final != null) repo.deleteDocument(final) // replace stale/invalid file
                if (!repo.renameDocument(part, ModelConfig.FILE_NAME)) {
                    throw IllegalStateException("could not finalize the model file name")
                }
                registeredUri = repo.findChild(treeUri, ModelConfig.FILE_NAME) ?: part
            }

            repo.persistModelPermission(registeredUri)
            repo.registerModel(registeredUri, verified = true)
            val reg = repo.registeredModel()
                ?: throw IllegalStateException("registration failed")
            loadModel(reg)
        } catch (t: Throwable) {
            _state.update {
                it.copy(phase = ModelPhase.Error(t.message ?: t.javaClass.simpleName))
            }
        }
    }

    /** Called after the user picked an existing model file ("Find Existing AI Brain"). */
    fun onModelFilePicked(uri: Uri) {
        viewModelScope.launch {
            _state.update { it.copy(phase = ModelPhase.Verifying, loadProgress = 0f, permissionLost = false) }
            withContext(Dispatchers.IO) {
                try {
                    repo.persistModelPermission(uri)
                    val size = repo.querySize(uri)
                    if (size > 0 && size != ModelConfig.SIZE_BYTES) {
                        throw IllegalStateException(
                            "this file is ${humanBytes(size)} - the Qwen3.5-2B Q4_K_M model is " +
                                "${humanBytes(ModelConfig.SIZE_BYTES)}. Wrong file?"
                        )
                    }
                    val hash = repo.sha256(uri)
                    if (!hash.equals(ModelConfig.SHA256, ignoreCase = true)) {
                        throw IllegalStateException(
                            "SHA-256 mismatch - this file is not the expected model.\n" +
                                "expected: ${ModelConfig.SHA256}\nactual:   $hash"
                        )
                    }
                    repo.registerModel(uri, verified = true)
                    val reg = repo.registeredModel() ?: throw IllegalStateException("registration failed")
                    loadModel(reg)
                } catch (t: Throwable) {
                    _state.update {
                        it.copy(phase = ModelPhase.Error(t.message ?: t.javaClass.simpleName))
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Loading
    // ------------------------------------------------------------------

    private suspend fun loadModel(reg: RegisteredModel) = withContext(Dispatchers.IO) {
        _state.update { it.copy(phase = ModelPhase.Loading, loadProgress = 0f) }
        try {
            val app = getApplication<Application>()
            CrashReports.appendBreadcrumb(app, "loadModel: enter")
            val s = currentSettings()
            val profile = deviceProfile()
            CrashReports.appendBreadcrumb(
                app,
                "loadModel: params nCtx=${s.nCtx} nThreads=${s.nThreads} nBatch=${profile.recommendedNBatch} tier=${profile.tier} abi=${profile.abi} ramMb=${profile.totalRamMb}",
            )
            val params = EngineParams(
                nCtx = s.nCtx,
                nThreads = s.nThreads,
                nBatch = profile.recommendedNBatch,
                enableThinking = s.enableThinking,
            )
            // DIAGNOSTIC BUILD (002): map the native library + install the
            // native crash handler HERE, at the on-demand load site - never
            // at process start. If the death occurs during dlopen/static-init,
            // the previous breadcrumb already pinpoints it; if it occurs
            // during nativeLoadModel, the handler writes crash-native.txt
            // with the signal, fault address and responsible library/offset.
            CrashReports.appendBreadcrumb(app, "loadModel: installing crash capture + mapping lib (dlopen happens here)")
            runCatching { LlamaEngine.initCrashCapture(java.io.File(app.filesDir, "crash-native.txt").absolutePath) }
                .onFailure {
                    CrashReports.appendBreadcrumb(
                        app,
                        "initCrashCapture FAILED: ${it.javaClass.simpleName}: ${it.message}",
                    )
                }
            CrashReports.appendBreadcrumb(app, "loadModel: crash capture done, opening pfd")
            var pfd: ParcelFileDescriptor? = null
            try {
                pfd = repo.openModelReadPfd(reg.uri)
                CrashReports.appendBreadcrumb(app, "loadModel: pfd opened, calling nativeLoadModel")
                // The engine dups() the descriptor and memory-maps from it;
                // our own reference can be closed immediately after.
                LlamaEngine.loadModel(pfd.fd, params) { v ->
                    _state.update { it.copy(loadProgress = v.coerceIn(0f, 1f)) }
                }
            } finally {
                try {
                    pfd?.close()
                } catch (_: Exception) {
                }
            }
            CrashReports.appendBreadcrumb(getApplication(), "loadModel: native returned OK")
            CrashReports.clearBreadcrumb(getApplication())
            _state.update {
                it.copy(
                    phase = ModelPhase.Ready,
                    loadProgress = 1f,
                    registered = repo.registeredModel(),
                    isModelLoaded = true,
                )
            }
        } catch (t: Throwable) {
            // Never claim Ready when loading failed. Catching Throwable (not
            // just Exception) keeps linkage errors - e.g. an unloadable
            // libshosta_ai.so - from killing the process outright.
            CrashReports.appendBreadcrumb(
                getApplication(),
                "loadModel: EXCEPTION ${t.javaClass.simpleName}: ${t.message}",
            )
            _state.update {
                it.copy(
                    phase = ModelPhase.Error(
                        "model load failed: ${t.message ?: t.javaClass.simpleName}"
                    ),
                    isModelLoaded = false,
                )
            }
        }
    }

    fun reloadModel() {
        viewModelScope.launch {
            runCatching { withContext(Dispatchers.IO) { LlamaEngine.unload() } }
            _state.update { it.copy(isModelLoaded = false) }
            val reg = repo.registeredModel()
            if (reg != null && reg.verified && repo.modelUriStillAccessible(reg.uri)) {
                loadModel(reg)
            } else {
                _state.update { it.copy(phase = ModelPhase.NotInstalled, permissionLost = reg != null) }
            }
        }
    }

    fun reverifyModel() {
        viewModelScope.launch {
            val reg = repo.registeredModel()
            if (reg == null) {
                _state.update { it.copy(phase = ModelPhase.NotInstalled) }
                return@launch
            }
            _state.update { it.copy(phase = ModelPhase.Verifying) }
            withContext(Dispatchers.IO) {
                try {
                    val hash = repo.sha256(reg.uri)
                    if (hash.equals(ModelConfig.SHA256, ignoreCase = true)) {
                        repo.registerModel(reg.uri, verified = true)
                        loadModel(reg.copy(verified = true))
                    } else {
                        throw IllegalStateException(
                            "re-verification FAILED - SHA-256 mismatch.\n" +
                                "expected: ${ModelConfig.SHA256}\nactual:   $hash\n" +
                                "The registered model was NOT modified."
                        )
                    }
                } catch (t: Throwable) {
                    _state.update {
                        it.copy(phase = ModelPhase.Error(t.message ?: t.javaClass.simpleName))
                    }
                }
            }
        }
    }

    /** Error-dialog action: retry whatever failed, or fall back to the gate. */
    fun retryOrReload() {
        viewModelScope.launch {
            val s = _state.value
            val dl = s.download
            if (dl is DownloadState.Error && !dl.retrying && repo.savedTreeUri() != null) {
                retryDownload()
                return@launch
            }
            val reg = repo.registeredModel()
            if (reg != null && reg.verified && repo.modelUriStillAccessible(reg.uri)) {
                runCatching { withContext(Dispatchers.IO) { LlamaEngine.unload() } }
                loadModel(reg)
            } else {
                _state.update { it.copy(phase = ModelPhase.NotInstalled) }
            }
        }
    }

    fun dismissError() {
        viewModelScope.launch {
            val reg = repo.registeredModel()
            _state.update {
                it.copy(
                    phase = if (reg == null || !reg.verified) ModelPhase.NotInstalled else ModelPhase.NotInstalled,
                    download = if (it.download !is DownloadState.Running) DownloadState.Idle else it.download,
                )
            }
        }
    }

    // ------------------------------------------------------------------
    // Settings
    // ------------------------------------------------------------------

    fun currentSettings(): SettingsSnapshot = SettingsSnapshot(
        nCtx = settingsPrefs.getInt(
            "n_ctx",
            runCatching { deviceProfile().recommendedNCtx }.getOrDefault(2048),
        ),
        nThreads = settingsPrefs.getInt(
            "n_threads",
            runCatching { defaultThreads() }.getOrDefault(4),
        ),
        enableThinking = settingsPrefs.getBoolean("enable_thinking", false),
    )

    fun updateSettings(nCtx: Int? = null, nThreads: Int? = null, enableThinking: Boolean? = null) {
        settingsPrefs.edit().apply {
            nCtx?.let { putInt("n_ctx", it) }
            nThreads?.let { putInt("n_threads", it) }
            enableThinking?.let { putBoolean("enable_thinking", it) }
        }.apply()
        _settings.value = currentSettings()
    }

    fun setContextLength(v: Int) = updateSettings(nCtx = v.coerceIn(512, 4096))
    fun setThreads(v: Int) = updateSettings(nThreads = v.coerceIn(1, 4))
    fun setEnableThinking(v: Boolean) = updateSettings(enableThinking = v)

    /** Tree URI string for display ("stored in your chosen folder"). */
    fun savedTreeUriString(): String? = repo.savedTreeUri()?.toString()

    /** One-line detected-hardware summary for the settings screen. */
    fun deviceCapabilityText(): String =
        deviceProfile().summaryLine() +
            "\nRecommended: context ${deviceProfile().recommendedNCtx} · " +
            "${deviceProfile().recommendedThreads} threads · prefill batch ${deviceProfile().recommendedNBatch}" +
            "\n(applied automatically until you override them in Settings)"

    // ------------------------------------------------------------------
    // Info for the settings screen (honest measurements, best effort)
    // ------------------------------------------------------------------

    fun availableStorageBytes(): Long = repo.availableStorageBytes()

    fun isWifiConnected(): Boolean = NetworkProbe.isWifi(getApplication())

    fun memoryText(): String {
        val snap = runCatching { LlamaEngine.memorySnapshot() }.getOrNull()
            ?: return "engine stats unavailable"
        return buildString {
            appendLine("Process RSS: ${humanBytes(snap.rssKb * 1024)}")
            if (snap.rssAnonKb > 0 || snap.rssFileKb > 0) {
                appendLine("  - anonymous (heap): ${humanBytes(snap.rssAnonKb * 1024)}")
                appendLine("  - file-backed (model mmap, evictable): ${humanBytes(snap.rssFileKb * 1024)}")
            }
            appendLine("Peak RSS (VmHWM): ${humanBytes(snap.peakKb * 1024)}")
            appendLine("Virtual size: ${humanBytes(snap.vmSizeKb * 1024)}")
            if (snap.modelFileBytes > 0) {
                append("Model file mapped: ${humanBytes(snap.modelFileBytes)}")
            }
        }
    }

    fun generationStatsText(): String {
        val st = runCatching { LlamaEngine.stats() }.getOrNull()
            ?: return "engine stats unavailable"
        if (st.tokens <= 0) return "no generation yet"
        return buildString {
            appendLine("Last turn: ${st.tokens} tokens in ${String.format("%.2f", st.seconds)} s")
            appendLine("Generation: ${String.format("%.2f", st.tokensPerSecond)} tok/s")
            if (st.newTokens > 0) {
                appendLine("Prompt processing: ${st.newTokens} new tokens in ${st.prefillMs} ms" +
                    (if (st.prefillTokensPerSecond > 0) " (${String.format("%.1f", st.prefillTokensPerSecond)} tok/s)" else ""))
                appendLine("Reused from context: ${st.reusedTokens} tokens" +
                    if (st.fullReprefill) " (full re-prefill this turn)" else "")
            }
            appendLine("First token: ${if (st.firstTokenMs >= 0) "${st.firstTokenMs} ms" else "n/a"}")
            append("Context used: ${st.kvPositions} tokens")
        }
    }

    fun systemInfoText(): String =
        runCatching { LlamaEngine.systemInfo() }
            .getOrElse { "engine info unavailable: ${it.message ?: it.javaClass.simpleName}" }

    fun temperatureText(): String {
        val c = ThermalProbe.bestEffortCelsius()
        return if (c != null) String.format("%.1f °C (best effort, device thermal zone)", c)
        else "unavailable on this device (thermal zones not readable)"
    }

    fun batteryText(): String {
        val s = BatteryProbe.snapshot(getApplication()) ?: return "unavailable"
        val current = BatteryProbe.currentNowMicros(getApplication())
        return if (current != null) "$s · ${String.format("%.1f", current / 1000.0)} mA" else s
    }

    fun cpuText(): String =
        listOfNotNull(CpuProbe.busySinceBoot(), CpuProbe.frequencies())
            .joinToString(" · ")
            .ifEmpty { "unavailable on this device (SELinux restrictions)" }

    fun loadTimeText(): String {
        val s = runCatching { LlamaEngine.loadSeconds() }.getOrDefault(0.0)
        return if (s > 0) String.format("%.2f s", s) else "n/a"
    }
}