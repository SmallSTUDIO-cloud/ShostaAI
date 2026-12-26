package ai.shosta.app.viewmodel

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import ai.shosta.app.ModelConfig
import ai.shosta.app.chat.ChatViewModel
import ai.shosta.app.download.DownloadState
import ai.shosta.app.download.AppManagedDownloader
import ai.shosta.app.download.AppManagedStore
import ai.shosta.app.download.ModelDownloader
import ai.shosta.app.download.humanBytes
import ai.shosta.app.engine.EngineParams
import ai.shosta.app.engine.LlamaEngine
import ai.shosta.app.storage.ModelRepository
import ai.shosta.app.storage.RegisteredModel
import ai.shosta.app.data.assets.BrainDecision
import ai.shosta.app.data.assets.BrainResolver
import ai.shosta.app.data.assets.RegistrationState
import ai.shosta.app.data.assets.SharedAssets
import ai.shosta.app.diagnostics.DeviceCapabilities
import ai.shosta.app.diagnostics.DeviceTier
import ai.shosta.app.diagnostics.ContextBudget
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
import java.io.File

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
    /** 0.2.0: auto token manager. ON by default; user can opt out in Settings. */
    val autoContext: Boolean,
    /** 0.2.0 experimental: q8_0 quantized K/V cache. OFF by default. */
    val kvCacheQ8: Boolean,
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
    /**
     * Label of a *discovered*-but-not-registered brain copy in the shared
     * "Shosta AI" folder (or app-private storage), when the user's own
     * registration is unreachable. Shown as an explicit recovery choice —
     * the app never switches to a copy silently.
     */
    val discoveredBrainLabel: String? = null,
    /**
     * True when direct access to shared storage is unavailable right now
     * (e.g. after reinstall without the re-grant). Assets may still exist
     * on the device — Android just will not show them to us until the user
     * grants access again. Drives the honest "permission needed" explainer.
     */
    val sharedAccessBlocked: Boolean = false,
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
    // Shared persistent root, when the OS grants direct shared-storage access
    // ("All files access" on Android 11+, or legacy WRITE_EXTERNAL_STORAGE on
    // Android <= 9). When present, brain downloads and verification happen
    // inside "<shared>/Shosta AI/model" and survive uninstall / reinstall.
    // When absent, everything falls back to app-specific storage exactly as
    // before (swept on uninstall, documented, one-click).
    private val sharedRoot: File? = SharedAssets.findDirectRoot(app)
    private val appStore = sharedRoot
        ?.let { AppManagedStore(app, SharedAssets.modelDir(it)) }
        ?: AppManagedStore(app)
    private val downloader = ModelDownloader(repo, viewModelScope)
    private val appDownloader = AppManagedDownloader(appStore, viewModelScope)
    private val settingsPrefs = app.getSharedPreferences("shosta_settings", Context.MODE_PRIVATE)

    private val KEY_N_CTX = "n_ctx"
    private val KEY_ALLOC_CTX = "n_ctx_alloc"
    private val KEY_ALLOC_REASON = "n_ctx_alloc_reason"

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
                    is DownloadState.Completed -> verifyAndRegister(appManaged = false)
                    is DownloadState.Error -> if (!ds.retrying) {
                        _state.update { it.copy(phase = ModelPhase.Error(ds.message)) }
                    }
                    else -> Unit
                }
            }
        }
        viewModelScope.launch {
            appDownloader.state.collect { ds ->
                _state.update { it.copy(download = ds) }
                when (ds) {
                    is DownloadState.Completed -> verifyAndRegister(appManaged = true)
                    is DownloadState.Error -> if (!ds.retrying) {
                        _state.update { it.copy(phase = ModelPhase.Error(ds.message)) }
                    }
                    else -> Unit
                }
            }
        }
        viewModelScope.launch { refreshOnStartup() }
    }

    private fun brainManifestEntry() = ai.shosta.app.data.assets.AssetEntry(
        id = SharedAssets.BRAIN_ASSET_ID,
        kind = ai.shosta.app.data.assets.AssetKind.MODEL_BRAIN,
        relPath = SharedAssets.brainRelPath(),
        sizeBytes = ModelConfig.SIZE_BYTES,
        sha256 = ModelConfig.SHA256,
        version = "1",
        installedMs = System.currentTimeMillis(),
    )

    private fun recordBrainInManifest() {
        sharedRoot?.let { root -> SharedAssets.recordAsset(root, brainManifestEntry()) }
    }

    // ------------------------------------------------------------------
    // Startup / discovery
    // ------------------------------------------------------------------

    private suspend fun refreshOnStartup() = withContext(Dispatchers.IO) {
        try {
            val app = getApplication<Application>()
            val shared = sharedRoot
            val sharedBlocked = !SharedAssets.canUseDirectSharedStorage(app)

            // 0) Converge the shared manifest with the filesystem (drop entries
            //    whose files vanished); cheap, and keeps the manifest honest.
            shared?.let { root ->
                SharedAssets.mutateManifest(root) { SharedAssets.pruneMissing(it, root) }
            }

            // One-time best-effort move of a pre-existing app-private brain
            // into the shared folder (survives reinstall after this). Rename
            // when possible, else copy+verify+delete; on ANY failure the
            // original file stays untouched.
            migrateLegacyBrainToSharedIfPossible()

            val sharedBrainPresent = shared?.let { SharedAssets.findPresentBrain(it) } != null
            val appFinal = appStore.finalFile()
            val appManagedPresent = appFinal.exists() && appFinal.length() == ModelConfig.SIZE_BYTES

            val reg = repo.registeredModel()
            val regValid = reg != null && reg.verified && repo.modelUriStillAccessible(reg.uri)
            val decision = BrainResolver.resolve(
                registration = when {
                    reg == null -> RegistrationState.None
                    regValid -> RegistrationState.Valid
                    else -> RegistrationState.Unavailable
                },
                sharedValid = sharedBrainPresent,
                appManagedValid = appManagedPresent,
            )

            when (decision) {
                BrainDecision.UseUserRegistration -> {
                    val r = reg ?: return@withContext
                    CrashReports.appendBreadcrumb(app, "auto-load: user registration valid, opening model pfd")
                    loadModel(r)
                }

                BrainDecision.ShowRecovery -> {
                    // The user's explicit pick is missing/unreadable. Never fall
                    // back silently: show the recovery chooser (re-pick file, or
                    // switch to a discovered copy — the user taps one).
                    val discovered = sharedBrainPresentLabel() ?: appManagedPresentLabel()
                    _state.update {
                        it.copy(
                            phase = ModelPhase.NotInstalled,
                            registered = reg,
                            permissionLost = true,
                            discoveredBrainLabel = discovered,
                            sharedAccessBlocked = sharedBlocked,
                        )
                    }
                }

                BrainDecision.AutoRegisterShared -> {
                    _state.update { it.copy(phase = ModelPhase.Verifying, sharedAccessBlocked = false) }
                    val verified = shared?.let { SharedAssets.verifyBrain(it) }
                    if (verified != null) {
                        val uri = android.net.Uri.fromFile(verified)
                        repo.registerModel(uri, verified = true)
                        recordBrainInManifest()
                        val fresh = repo.registeredModel()
                        if (fresh != null) {
                            CrashReports.appendBreadcrumb(app, "auto-load: shared 'Shosta AI' brain auto-registered")
                            loadModel(fresh)
                        }
                    } else {
                        // A file was found but failed verification. Do not register
                        // it; fall back to the app-private copy when one is valid
                        // (only reachable when no shared root exists — otherwise
                        // appStore already IS the shared file, already hashed),
                        // otherwise surface an honest error.
                        if (shared == null && appManagedPresent) {
                            verifyAndRegisterAppManaged()
                        } else {
                            _state.update {
                                it.copy(
                                    phase = ModelPhase.Error(
                                        "The shared brain file failed verification (size/SHA-256). " +
                                            "It may be corrupt or partially downloaded — delete it " +
                                            "from the Shosta AI folder or download again."
                                    ),
                                    sharedAccessBlocked = sharedBlocked,
                                )
                            }
                        }
                    }
                }

                BrainDecision.AutoRegisterAppManaged -> {
                    // Pre-existing behaviour: verify + register the app-private copy.
                    _state.update { it.copy(phase = ModelPhase.Verifying, sharedAccessBlocked = sharedBlocked) }
                    verifyAndRegisterAppManaged()
                }

                BrainDecision.NotInstalled -> _state.update {
                    it.copy(
                        phase = ModelPhase.NotInstalled,
                        registered = null,
                        permissionLost = false,
                        discoveredBrainLabel = null,
                        sharedAccessBlocked = sharedBlocked,
                    )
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

    private fun sharedBrainPresentLabel(): String? {
        val root = sharedRoot ?: return null
        val f = SharedAssets.findPresentBrain(root) ?: return null
        return "${f.name} · ${humanBytes(f.length())} · ${f.parentFile?.parentFile?.path ?: f.absolutePath}"
    }

    private fun appManagedPresentLabel(): String? {
        val f = appStore.finalFile()
        return if (f.exists() && f.length() == ModelConfig.SIZE_BYTES) {
            "${f.name} · ${humanBytes(f.length())} · app storage"
        } else null
    }

    /**
     * One-time move of a previously downloaded app-private brain into the
     * shared "Shosta AI" folder so it survives the next reinstall. Rename
     * first (same volume); on cross-device failure, copy + size-check +
     * delete the original. ANY failure leaves the original untouched.
     */
    private fun migrateLegacyBrainToSharedIfPossible() {
        val root = sharedRoot ?: return
        val prefs = getApplication<Application>().getSharedPreferences("shosta_settings", Context.MODE_PRIVATE)
        if (prefs.getBoolean("shared_brain_migrated", false)) return
        val legacy = AppManagedStore(getApplication()).finalFile() // app-private path (no override)
        val target = SharedAssets.brainFile(root)
        if (target.exists()) {
            prefs.edit().putBoolean("shared_brain_migrated", true).apply()
            return
        }
        if (!legacy.exists() || legacy.length() != ModelConfig.SIZE_BYTES) return
        try {
            val modelDir = SharedAssets.modelDir(root)
            if (!modelDir.exists() && !modelDir.mkdirs()) return
            val partTarget = SharedAssets.brainPartFile(root)
            val src = legacy
            var moved = src.renameTo(target)
            if (!moved) {
                // Cross-device: copy + verify size, then delete the source.
                src.inputStream().use { input ->
                    partTarget.outputStream().use { output -> input.copyTo(output, 1 shl 16) }
                }
                if (partTarget.length() == ModelConfig.SIZE_BYTES) {
                    moved = partTarget.renameTo(target)
                    if (moved) src.delete()
                } else {
                    partTarget.delete()
                }
            }
            if (moved) {
                // If the user's registration pointed at the file we just moved,
                // re-point it at the new shared location. It is the SAME file —
                // this is not a silent switch to a different brain.
                val reg = repo.registeredModel()
                if (reg?.uri?.scheme == "file" && reg.uri.path == legacy.absolutePath) {
                    repo.registerModel(android.net.Uri.fromFile(target), verified = true)
                    recordBrainInManifest()
                }
                prefs.edit().putBoolean("shared_brain_migrated", true).apply()
                Log.i("ShostaModel", "moved app-private brain into shared storage: ${target.absolutePath}")
            }
        } catch (t: Throwable) {
            Log.w("ShostaModel", "brain migration to shared storage failed (private copy kept)", t)
        }
    }

    /**
     * Recovery action from the "your brain is unreachable" screen: explicitly
     * switch to the discovered shared/app-private copy. Hash-verified before
     * anything is registered; the old registration is replaced ONLY because
     * the user tapped this button.
     */
    fun useDiscoveredBrain() {
        viewModelScope.launch {
            val shared = sharedRoot
            _state.update { it.copy(phase = ModelPhase.Verifying, permissionLost = false) }
            withContext(Dispatchers.IO) {
                try {
                    val verified = shared?.let { SharedAssets.verifyBrain(it) }
                    if (verified != null) {
                        val uri = android.net.Uri.fromFile(verified)
                        repo.registerModel(uri, verified = true)
                        recordBrainInManifest()
                        repo.registeredModel()?.let { loadModel(it) }
                        return@withContext
                    }
                    val appFinal = appStore.finalFile()
                    if (shared == null && appFinal.exists() && appFinal.length() == ModelConfig.SIZE_BYTES) {
                        verifyAndRegisterAppManaged()
                        return@withContext
                    }
                    _state.update {
                        it.copy(
                            phase = ModelPhase.Error(
                                "The discovered copy could not be verified. " +
                                    "Re-pick the brain file or download it again."
                            )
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

    /**
     * Re-probe shared-storage access (e.g. after returning from the Settings
     * page). When access was JUST restored (e.g. the user re-granted All
     * files access after a reinstall), re-run full startup discovery so a
     * shared brain/voice packs are reused instead of re-downloaded.
     */
    fun reprobeSharedAccess() {
        viewModelScope.launch {
            val wasBlocked = _state.value.sharedAccessBlocked
            val blocked = !SharedAssets.canUseDirectSharedStorage(getApplication())
            _state.update { it.copy(sharedAccessBlocked = blocked) }
            val busy = _state.value.isModelLoaded ||
                _state.value.phase == ModelPhase.Loading ||
                _state.value.phase == ModelPhase.Verifying
            if (wasBlocked && !blocked && !busy) {
                // Access restored: scan again and reuse what is there —
                // never a re-download just because Settings was reopened.
                withContext(Dispatchers.IO) { refreshOnStartup() }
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
                return@launch
            }
            // Reuse path: the picked folder may already contain a complete
            // brain (e.g. the shared “Shosta AI” folder after a reinstall,
            // or a folder of a previous install). Verify size + SHA-256 and
            // register it instead of re-downloading 1.3 GB.
            _state.update { it.copy(phase = ModelPhase.Verifying) }
            val found = withContext(Dispatchers.IO) { findAndVerifyBrainInTree(uri) }
            if (found != null) {
                repo.persistModelPermission(found)
                repo.registerModel(found, verified = true)
                val fresh = repo.registeredModel()
                if (fresh != null) {
                    loadModel(fresh)
                    return@launch
                }
            }
            // Nothing usable in the folder — proceed with the (resumable) download.
            startDownload(uri)
        }
    }

    /**
     * Scan a SAF tree for a usable brain, in order:
     *   1. current final name, SHA-256 verified;
     *   2. legacy pre-0.2.0 hub-side file name, SHA-256 verified;
     *   3. a complete `.part` (download interrupted by reinstall): promoted
     *      to the final name instead of re-downloaded.
     * Returns null when nothing usable is present. Never deletes the user's
     * files; only a stale final is replaced when a verified `.part` is
     * promoted.
     */
    private fun findAndVerifyBrainInTree(treeUri: Uri): Uri? {
        for (name in listOf(ModelConfig.SAVE_FILE_NAME, ModelConfig.LEGACY_SAVE_FILE_NAME)) {
            val doc = repo.findChild(treeUri, name) ?: continue
            if (repo.querySize(doc) != ModelConfig.SIZE_BYTES) continue
            val hash = runCatching { repo.sha256(doc) }.getOrNull() ?: continue
            if (hash.equals(ModelConfig.SHA256, ignoreCase = true)) return doc
        }
        val part = repo.findChild(treeUri, ModelConfig.SAVE_PART_FILE_NAME)
            ?: repo.findChild(treeUri, ModelConfig.LEGACY_SAVE_FILE_NAME + ".part")
        if (part != null && repo.querySize(part) == ModelConfig.SIZE_BYTES) {
            val hash = runCatching { repo.sha256(part) }.getOrNull()
            if (hash != null && hash.equals(ModelConfig.SHA256, ignoreCase = true)) {
                // Promote the complete .part: drop any stale/corrupt final first.
                repo.findChild(treeUri, ModelConfig.SAVE_FILE_NAME)?.let { repo.deleteDocument(it) }
                return if (repo.renameDocument(part, ModelConfig.SAVE_FILE_NAME)) {
                    repo.findChild(treeUri, ModelConfig.SAVE_FILE_NAME) ?: part
                } else {
                    part // rename refused by the provider — register the .part itself
                }
            }
        }
        return null
    }

    fun startDownload(treeUri: Uri? = repo.savedTreeUri()) {
        val uri = treeUri ?: return
        _state.update { it.copy(phase = ModelPhase.Downloading, permissionLost = false) }
        downloader.start(uri)
    }

    /**
     * Default, one-tap install (Shosta AI 2.0): downloads straight into the
     * app-managed shared-storage folder (`Android/data/.../files/Download/ShostaAI`).
     * No folder picker is shown - the user taps once and waits.
     */
    fun startOneTapInstall() {
        _state.update { it.copy(phase = ModelPhase.Downloading, permissionLost = false) }
        appDownloader.start()
    }

    fun pauseDownload() {
        if (appDownloader.isActive()) appDownloader.pause() else downloader.pause()
    }

    fun resumeDownload() {
        // App-managed resume needs no tree picker at all.
        if (appStore.hasModelFile()) {
            _state.update { it.copy(phase = ModelPhase.Downloading) }
            appDownloader.start()
            return
        }
        repo.savedTreeUri()?.let { uri ->
            _state.update { it.copy(phase = ModelPhase.Downloading) }
            downloader.start(uri)
        }
    }

    fun cancelDownload() {
        if (appStore.hasModelFile() || appDownloader.isActive()) {
            appDownloader.cancel()
        } else {
            repo.savedTreeUri()?.let { downloader.cancel(it) }
        }
        _state.update { it.copy(phase = ModelPhase.NotInstalled) }
    }

    fun retryDownload() {
        if (appStore.hasModelFile() || appDownloader.isActive()) {
            startOneTapInstall()
            return
        }
        repo.savedTreeUri()?.let { startDownload(it) }
    }

    // ------------------------------------------------------------------
    // Verification + registration (only a hash-verified file becomes "installed")
    // ------------------------------------------------------------------

    private suspend fun verifyAndRegister(appManaged: Boolean = false) = withContext(Dispatchers.IO) {
        _state.update { it.copy(phase = ModelPhase.Verifying, loadProgress = 0f) }
        try {
            if (appManaged) {
                verifyAndRegisterAppManaged()
                return@withContext
            }
            val treeUri = repo.savedTreeUri()
                ?: throw IllegalStateException("download folder is unknown - pick it again")
            val savePart = repo.findChild(treeUri, ModelConfig.SAVE_PART_FILE_NAME)
            val saveFinal = repo.findChild(treeUri, ModelConfig.SAVE_FILE_NAME)
            // Legacy names from builds before 0.2.0 (downloaded file kept the
            // hub-side file name). Adopted in place and renamed to SAVE_FILE_NAME.
            val legacyPart = repo.findChild(treeUri, ModelConfig.LEGACY_SAVE_FILE_NAME + ".part")
            val legacyFinal = repo.findChild(treeUri, ModelConfig.LEGACY_SAVE_FILE_NAME)
            val part = savePart ?: legacyPart
            val final = saveFinal ?: legacyFinal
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

            var registeredUri: Uri = src
            if (part != null) {
                // Replace any stale final and rename the staged file to the
                // user-facing brain name.
                if (saveFinal != null) repo.deleteDocument(saveFinal)
                if (legacyFinal != null) repo.deleteDocument(legacyFinal)
                if (!repo.renameDocument(part, ModelConfig.SAVE_FILE_NAME)) {
                    throw IllegalStateException("could not finalize the model file name")
                }
                registeredUri = repo.findChild(treeUri, ModelConfig.SAVE_FILE_NAME) ?: part
            } else if (legacyFinal != null) {
                // Legacy 0.x install: adopt silently and rename to ShostaAI.gguf.
                if (saveFinal != null) repo.deleteDocument(saveFinal)
                if (repo.renameDocument(legacyFinal, ModelConfig.SAVE_FILE_NAME)) {
                    registeredUri = repo.findChild(treeUri, ModelConfig.SAVE_FILE_NAME) ?: legacyFinal
                }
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

    /**
     * Verify + register a file downloaded into app-managed storage.
     * SHA-256 gates exactly as before; only a verified file is promoted to
     * the final name and registered. On failure the .part file is kept for
     * resume; the model is NOT registered.
     */
    private suspend fun verifyAndRegisterAppManaged() {
        val part = appStore.partFile()
        val final = appStore.finalFile()
        val src = when {
            part.exists() -> part
            final.exists() -> final
            appStore.legacyPartFile().exists() -> appStore.legacyPartFile()
            appStore.legacyFinalFile().exists() -> appStore.legacyFinalFile()
            else -> throw IllegalStateException("the downloaded file could not be found in app storage")
        }

        val size = src.length()
        if (size != ModelConfig.SIZE_BYTES) {
            throw IllegalStateException(
                "file size mismatch: got $size bytes, expected ${ModelConfig.SIZE_BYTES}. " +
                    "Press Retry to continue the download."
            )
        }

        val hash = repo.sha256(android.net.Uri.fromFile(src))
        if (!hash.equals(ModelConfig.SHA256, ignoreCase = true)) {
            throw IllegalStateException(
                "SHA-256 verification FAILED - the file was rejected.\n" +
                    "expected: ${ModelConfig.SHA256}\n" +
                    "actual:   $hash\n" +
                    "Press Retry to download it again."
            )
        }

        // Verified. Promote .part -> final atomically-ish (same volume rename).
        if (src == part || src == appStore.legacyPartFile()) {
            if (!appStore.promotePartToFinal()) {
                throw IllegalStateException("could not finalize the model file name")
            }
        }

        val uri = android.net.Uri.fromFile(appStore.finalFile())
        repo.registerModel(uri, verified = true)
        // Keep the shared manifest in sync when the store is the shared root.
        recordBrainInManifest()
        val reg = repo.registeredModel()
            ?: throw IllegalStateException("registration failed")
        loadModel(reg)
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
                            "this file is ${humanBytes(size)} - the Shosta AI brain is " +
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
            // 0.2.0 allocator: the KV cache size is chosen from total RAM (tier
            // table) with a free-RAM fallback chain at load time. Picking it
            // AFTER the user's n_ctx preference keeps Settings authoritative:
            // unset preference -> tier default; else the user's pick clamped
            // to the tier range; then stepped down only if free RAM cannot
            // hold the KV cache plus OS headroom.
            val userPick = s.nCtx.takeIf { settingsPrefs.contains(KEY_N_CTX) }
            val availBytes = (app.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager)
                ?.let { am ->
                    android.app.ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }.availMem
                } ?: -1L
            val alloc = ContextBudget.loadAllocContext(profile.tier, userPick, availBytes)
            CrashReports.appendBreadcrumb(
                app,
                "loadModel: alloc nCtx=${alloc.alloc} (requested=${alloc.requested}, fallback=${alloc.fallbackApplied}, availMb=${availBytes / (1024 * 1024)}, tier=${profile.tier}, abi=${profile.abi}, ramMb=${profile.totalRamMb}) - ${alloc.reason}",
            )
            settingsPrefs.edit().putInt(KEY_ALLOC_CTX, alloc.alloc)
                .putString(KEY_ALLOC_REASON, alloc.reason).apply()
            val params = EngineParams(
                nCtx = alloc.alloc,
                nThreads = s.nThreads,
                nBatch = profile.recommendedNBatch,
                enableThinking = s.enableThinking,
                kvCacheQ8 = s.kvCacheQ8,
            )
            CrashReports.appendBreadcrumb(app, "loadModel: installing crash capture + mapping lib")
            runCatching { LlamaEngine.initCrashCapture(java.io.File(app.filesDir, "crash-native.txt").absolutePath) }
                .onFailure {
                    CrashReports.appendBreadcrumb(
                        app,
                        "initCrashCapture FAILED: ${it.javaClass.simpleName}: ${it.message}",
                    )
                }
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
            if (dl is DownloadState.Error && !dl.retrying &&
                (repo.savedTreeUri() != null || appStore.hasModelFile())
            ) {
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
            _state.update {
                it.copy(
                    phase = ModelPhase.NotInstalled,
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
            KEY_N_CTX,
            runCatching { deviceProfile().recommendedNCtx }.getOrDefault(2048),
        ),
        nThreads = settingsPrefs.getInt(
            "n_threads",
            runCatching { defaultThreads() }.getOrDefault(4),
        ),
        enableThinking = settingsPrefs.getBoolean("enable_thinking", false),
        autoContext = settingsPrefs.getBoolean("auto_context", true),
        kvCacheQ8 = settingsPrefs.getBoolean("kv_cache_q8", false),
    )

    /** Allocation (tokens) actually used for the KV cache at last load. */
    fun allocatedContextSize(): Int = LlamaEngine.contextSize()

    /** Explanation for the allocation choice at last load (for Diagnostics). */
    fun allocationReason(): String = settingsPrefs.getString(KEY_ALLOC_REASON, null) ?: "not recorded yet"

    /** Tier-appropriate slider range for the context picker. */
    fun contextPickRange(): IntRange =
        ContextBudget.pickRangeForTier(runCatching { deviceProfile().tier }.getOrDefault(DeviceTier.LOW))

    fun updateSettings(
        nCtx: Int? = null,
        nThreads: Int? = null,
        enableThinking: Boolean? = null,
        autoContext: Boolean? = null,
        kvCacheQ8: Boolean? = null,
    ) {
        settingsPrefs.edit().apply {
            nCtx?.let { putInt(KEY_N_CTX, it) }
            nThreads?.let { putInt("n_threads", it) }
            enableThinking?.let { putBoolean("enable_thinking", it) }
            autoContext?.let { putBoolean("auto_context", it) }
            kvCacheQ8?.let { putBoolean("kv_cache_q8", it) }
        }.apply()
        _settings.value = currentSettings()
    }

    fun setContextLength(v: Int) = updateSettings(
        nCtx = ContextBudget.clampPickForTier(
            runCatching { deviceProfile().tier }.getOrDefault(DeviceTier.LOW),
            v,
        ),
    )
    fun setThreads(v: Int) = updateSettings(nThreads = v.coerceIn(1, 8))
    fun setEnableThinking(v: Boolean) = updateSettings(enableThinking = v)
    fun setAutoContext(v: Boolean) = updateSettings(autoContext = v)
    fun setKvCacheQ8(v: Boolean) = updateSettings(kvCacheQ8 = v)

    /** Tree URI string for display ("stored in your chosen folder"). */
    fun savedTreeUriString(): String? = repo.savedTreeUri()?.toString()

    /** Human-readable description of where the model lives right now. */
    fun storageLocationText(): String {
        val shared = sharedRoot
        val reg = repo.registeredModel()
        if (shared != null) {
            val regPath = reg?.uri?.takeIf { it.scheme == "file" }?.path
            val modelDir = SharedAssets.modelDir(shared).absolutePath
            // Shared when the active registration is the shared file (or nothing
            // is registered yet but the shared root is in use).
            if (regPath == null || regPath.startsWith(modelDir)) {
                return "Shared folder \"${SharedAssets.ROOT_DIR_NAME}\" ($modelDir). " +
                    "Survives app uninstall/reinstall."
            }
        }
        return if (reg?.uri?.scheme == "file") {
            "App storage (Android/data/ai.shosta.app/files/Download/ShostaAI). " +
                "Visible on-device and removable via Files or app uninstall."
        } else {
            repo.savedTreeUri()?.toString() ?: "Not installed"
        }
    }

    /** One-line detected-hardware summary for the settings screen. */
    fun deviceCapabilityText(): String =
        deviceProfile().summaryLine() +
            "\nAdaptive: context 6144 (4 GB) · 12288 (~6 GB) · up to 32768 (8 GB+, your pick) · " +
            "prefill threads use all cores (max 8); decode ${deviceProfile().recommendedThreads} · prefill batch ${deviceProfile().recommendedNBatch}" +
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
            // 0.2.0: free RAM and the KV allocation actually in use.
            val am = getApplication<Application>()
                .getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
            val mi = am?.let {
                android.app.ActivityManager.MemoryInfo().also { info -> it.getMemoryInfo(info) }
            }
            if (mi != null) {
                appendLine()
                appendLine("Free RAM right now: ${humanBytes(mi.availMem)}")
                appendLine("Device low-memory flag: ${mi.lowMemory}")
            }
            val resetReason = LlamaEngine.lastResetReason
            if (resetReason != null) {
                appendLine("Last KV reset: $resetReason")
            }
            val ctx = allocatedContextSize()
            if (ctx > 0) {
                appendLine()
                appendLine("KV cache allocated: $ctx tokens (~${humanBytes(ContextBudget.kvEstimateBytes(ctx))}, ${if (currentSettings().kvCacheQ8) "q8_0 requested" else "fp16"})")
                appendLine("Allocation: ${allocationReason()}")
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
            appendLine("First token (incl. template+tokenize): ${if (st.firstTokenMs >= 0) "${st.firstTokenMs} ms" else "n/a"}")
            appendLine("  of which chat template: ${st.templateMs} ms, tokenization: ${st.tokenizeMs} ms")
            appendLine("KV resets so far this session (epoch): ${st.kvEpoch}")
            appendLine("KV reset reasons:")
            append(runCatching { LlamaEngine.lastResetLog() }.getOrDefault("unavailable").trimEnd())
            appendLine()
            append("Context used: ${st.kvPositions} tokens")
        }
    }

    fun archiveText(): String =
        runCatching {
            val (live, sealed) = ai.shosta.app.data.archive.TranscriptDb.get(getApplication()).countsForReport()
            "Archive (shosta_archive.db): $live live + $sealed sealed messages - sealed rows are kept, never deleted"
        }.getOrElse { "Archive unavailable: ${it.message ?: it.javaClass.simpleName}" }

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