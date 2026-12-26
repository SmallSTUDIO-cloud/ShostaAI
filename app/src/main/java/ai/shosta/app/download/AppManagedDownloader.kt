package ai.shosta.app.download

import android.content.Context
import android.net.Uri
import ai.shosta.app.ModelConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.coroutineContext

/**
 * App-managed (no SAF) model storage + downloader.
 *
 * Files live under the app-specific external files dir
 *   <shared-storage>/Android/data/ai.shosta.app/files/Download/ShostaAI
 * by default (no permissions, swept on uninstall), or — when the OS grants
 * direct shared-storage access (see [ai.shosta.app.data.assets.SharedAssets]) —
 * inside the persistent `<shared>/Shosta AI/model` folder via [dirOverride],
 * so the brain survives uninstall + reinstall. A SAF shared-folder install
 * remains supported end-to-end for users who prefer it (see Settings).
 *
 * Same wire behavior as the SAF downloader:
 *  - HTTP Range resume from `.part`, restart from 0 if the server ignores it
 *  - exponential backoff (max ~30 s), 5 attempts
 *  - pause keeps the partial file; cancel deletes it
 *  - SHA-256 is verified by the caller; only verified files register
 */
class AppManagedStore(context: Context, dirOverride: File? = null) {

    private val dir: File = dirOverride
        ?: File(
            context.getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS),
            "ShostaAI",
        )

    fun modelDir(): File = dir

    fun partFile(): File = File(dir, ModelConfig.SAVE_PART_FILE_NAME)
    fun finalFile(): File = File(dir, ModelConfig.SAVE_FILE_NAME)
    fun legacyPartFile(): File = File(dir, ModelConfig.LEGACY_SAVE_FILE_NAME + ".part")
    fun legacyFinalFile(): File = File(dir, ModelConfig.LEGACY_SAVE_FILE_NAME)

    fun usableSpace(): Long = try {
        val d = if (dir.exists()) dir else dir.parentFile ?: return -1L
        d.usableSpace.coerceAtLeast(0L)
    } catch (_: Exception) { -1L }

    fun currentPartSize(): Long = try {
        val f = partFile(); if (f.exists()) f.length() else 0L
    } catch (_: Exception) { 0L }

    /** True once a complete-looking file exists at the final path (not yet verified). */
    fun finalExists(): Boolean = finalFile().exists() && finalFile().length() == ModelConfig.SIZE_BYTES

    /** Any app-managed model file, partial or complete (current or legacy names). */
    fun hasModelFile(): Boolean =
        partFile().exists() || finalFile().exists() ||
            legacyPartFile().exists() || legacyFinalFile().exists()

    fun deletePart() { try { partFile().delete() } catch (_: Exception) {} }

    /** Atomically move a fully written .part into place (rename on same volume). */
    fun promotePartToFinal(): Boolean = try {
        val part = partFile()
        val legacyPart = legacyPartFile()
        val src = if (part.exists()) part else legacyPart.takeIf { it.exists() } ?: return false
        val target = finalFile()
        if (target.exists()) target.delete()
        if (legacyFinalFile().exists()) legacyFinalFile().delete()
        src.renameTo(target)
    } catch (_: Exception) { false }

    fun fileUri(file: File): Uri = Uri.fromFile(file)
}

class AppManagedDownloader(
    private val store: AppManagedStore,
    private val scope: CoroutineScope,
) {

    private val _state = MutableStateFlow<DownloadState>(DownloadState.Idle)
    val state: StateFlow<DownloadState> = _state.asStateFlow()

    private var job: Job? = null

    @Volatile
    private var cancelledByUser = false

    fun isActive(): Boolean = job?.isActive == true

    fun start() {
        if (job?.isActive == true) return
        cancelledByUser = false
        job = scope.launch { runDownload() }
    }

    fun pause() {
        cancelledByUser = false
        job?.cancel()
    }

    fun cancel() {
        cancelledByUser = true
        job?.cancel()
        job = null
        scope.launch(Dispatchers.IO) {
            // Cancel wipes only PARTIAL files. A fully written (but unverified)
            // final file is kept: it may be the only complete copy, and the
            // startup path re-verifies it cheaply on next launch.
            store.deletePart()
            try { store.legacyPartFile().delete() } catch (_: Exception) {}
            _state.value = DownloadState.Idle
        }
    }

    fun resetToIdle() { _state.value = DownloadState.Idle }

    private suspend fun runDownload() {
        try {
            // --- storage headroom ---------------------------------------------
            val available = store.usableSpace()
            val already = store.currentPartSize()
            if (available >= 0 && available < ModelConfig.SIZE_BYTES - already + MIN_HEADROOM) {
                throw DownloadException(
                    "Not enough storage. The model needs ~${ModelConfig.APPROX_SIZE_GB} GB " +
                        "but only ${humanBytes(available)} is free on this phone."
                )
            }

            // --- transfer with retries -----------------------------------------
            var attempt = 0
            while (true) {
                attempt++
                try {
                    transfer()
                    break
                } catch (io: IOException) {
                    if (attempt >= MAX_ATTEMPTS) {
                        throw DownloadException(
                            "Network failed after $attempt attempts (${io.message}). " +
                                "The partial file was kept - press Retry to continue.", io
                        )
                    }
                    val backoffMs = (1L shl attempt).coerceAtMost(30L) * 1000L
                    _state.update {
                        DownloadState.Error(
                            "Connection lost - retrying in ${backoffMs / 1000}s (${io.message})",
                            store.currentPartSize(),
                            retrying = true,
                        )
                    }
                    delay(backoffMs)
                }
            }

            _state.value = DownloadState.Completed
        } catch (ce: CancellationException) {
            if (!cancelledByUser) {
                _state.value = DownloadState.Paused(store.currentPartSize(), ModelConfig.SIZE_BYTES)
            }
            throw ce
        } catch (e: Exception) {
            _state.value = DownloadState.Error(e.message ?: "download failed", store.currentPartSize())
        }
    }

    private suspend fun transfer() = withContext(Dispatchers.IO) {
        val dir = store.modelDir()
        if (!dir.exists() && !dir.mkdirs()) {
            throw DownloadException("could not create ${dir.absolutePath}")
        }
        val part = store.partFile()
        var target = part
        var conn: HttpURLConnection? = null

        try {
            // Only the final file exists (process died before verify): nothing to download.
            if (!part.exists() && store.finalExists()) {
                _state.value = DownloadState.Running(ModelConfig.SIZE_BYTES, ModelConfig.SIZE_BYTES, 0.0, 0L, ModelConfig.SIZE_BYTES)
                return@withContext
            }
            // Already complete? Go straight to verification.
            var offset = if (part.exists()) part.length() else 0L
            if (offset >= ModelConfig.SIZE_BYTES) {
                _state.value = DownloadState.Running(offset, ModelConfig.SIZE_BYTES, 0.0, 0L, offset)
                return@withContext
            }

            conn = openConnection(offset)
            var code = conn.responseCode
            if (code == HttpURLConnection.HTTP_OK && offset > 0) {
                // Server ignored Range: restart from zero.
                conn.disconnect(); conn = null
                if (part.exists()) part.delete()
                offset = 0
                conn = openConnection(0)
                code = conn.responseCode
            }
            if (code != HttpURLConnection.HTTP_PARTIAL && code != HttpURLConnection.HTTP_OK) {
                throw DownloadException("server returned HTTP $code")
            }
            val startOffset = offset
            val total = conn.contentLengthLong.coerceAtLeast(0L) + offset
            _state.value = DownloadState.Running(offset, total, 0.0, null, startOffset)

            val raf = java.io.RandomAccessFile(target, "rw")
            try {
                raf.seek(offset)
                conn.inputStream.use { input ->
                    val buf = ByteArray(BUFFER)
                    var lastUiNs = 0L
                    var windowBytes = 0L
                    var windowStartNs = System.nanoTime()

                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n == 0) continue
                        raf.write(buf, 0, n)
                        offset += n
                        windowBytes += n

                        val now = System.nanoTime()
                        if (lastUiNs == 0L || now - lastUiNs >= UI_INTERVAL_NS) {
                            val elapsedSec = (now - windowStartNs) / 1_000_000_000.0
                            val speed = if (elapsedSec > 0.2) windowBytes / elapsedSec else 0.0
                            val remainingBytes = (total - offset).coerceAtLeast(0L)
                            val eta = if (speed > 1.0) (remainingBytes / speed).toLong() else null
                            _state.value = DownloadState.Running(offset, total, speed, eta, startOffset)
                            lastUiNs = now
                            windowBytes = 0
                            windowStartNs = now
                        }
                    }
                }
                raf.fd.sync()
            } finally {
                raf.close()
            }

            if (offset != ModelConfig.SIZE_BYTES) {
                throw DownloadException(
                    "incomplete download: received $offset of ${ModelConfig.SIZE_BYTES} bytes"
                )
            }
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun openConnection(from: Long): HttpURLConnection =
        (URL(ModelConfig.DOWNLOAD_URL).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 30_000
            readTimeout = 60_000
            setRequestProperty("User-Agent", "ShostaAI-2.0 (offline AI assistant)")
            if (from > 0) setRequestProperty("Range", "bytes=$from-")
        }

    companion object {
        private const val MAX_ATTEMPTS = 5
        private const val BUFFER = 64 * 1024
        private const val UI_INTERVAL_NS = 250_000_000L // ~4 Hz UI updates
        private const val MIN_HEADROOM = 64L * 1024 * 1024
    }
}
