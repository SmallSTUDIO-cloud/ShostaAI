package ai.shosta.app.download

import android.net.Uri
import android.os.ParcelFileDescriptor
import ai.shosta.app.ModelConfig
import ai.shosta.app.storage.ModelRepository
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
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.coroutineContext

sealed interface DownloadState {
    data object Idle : DownloadState

    data class Running(
        val doneBytes: Long,
        val totalBytes: Long,
        val speedBps: Double,
        val etaSeconds: Long?,
        val resumedFromBytes: Long,
    ) : DownloadState

    data class Paused(val doneBytes: Long, val totalBytes: Long) : DownloadState

    /** @param retrying true while the downloader will retry automatically (transient network failure). */
    data class Error(val message: String, val doneBytes: Long, val retrying: Boolean = false) : DownloadState

    data object Completed : DownloadState
}

class DownloadException(message: String, cause: Throwable? = null) : Exception(message, cause)

fun humanBytes(bytes: Long): String = when {
    bytes >= 1_073_741_824L -> String.format("%.2f GB", bytes / 1_073_741_824.0)
    bytes >= 1_048_576L -> String.format("%.1f MB", bytes / 1_048_576.0)
    bytes >= 1024L -> String.format("%.0f KB", bytes / 1024.0)
    else -> "$bytes B"
}

fun formatSpeed(bytesPerSecond: Double): String = when {
    bytesPerSecond <= 0.0 -> "--"
    bytesPerSecond >= 1_048_576.0 -> String.format("%.1f MB/s", bytesPerSecond / 1_048_576.0)
    bytesPerSecond >= 1024.0 -> String.format("%.0f KB/s", bytesPerSecond / 1024.0)
    else -> String.format("%.0f B/s", bytesPerSecond)
}

fun formatEta(seconds: Long?): String = when {
    seconds == null -> "--"
    seconds < 60 -> "${seconds}s"
    seconds < 3600 -> "${seconds / 60}m ${seconds % 60}s"
    else -> "${seconds / 3600}h ${(seconds % 3600) / 60}m"
}

/**
 * Resumable model downloader.
 *
 * - Writes to a `.part` document inside the user-chosen shared-storage folder
 *   via the Storage Access Framework (never to app-private storage).
 * - Resumes with HTTP Range requests when the partial file is intact.
 * - Retries transient network failures with exponential backoff.
 * - Pause keeps the partial file; cancel deletes it.
 * - The file is only ever registered as "installed" after SHA-256 passes
 *   (verification is done by the caller, in a dedicated UI state).
 */
class ModelDownloader(
    private val repo: ModelRepository,
    private val scope: CoroutineScope,
) {

    private val _state = MutableStateFlow<DownloadState>(DownloadState.Idle)
    val state: StateFlow<DownloadState> = _state.asStateFlow()

    private var job: Job? = null

    @Volatile
    private var cancelledByUser = false

    fun isActive(): Boolean = job?.isActive == true

    fun start(treeUri: Uri) {
        if (job?.isActive == true) return
        cancelledByUser = false
        job = scope.launch { runDownload(treeUri) }
    }

    /** Pause: keeps the partial file so the download can resume later. */
    fun pause() {
        cancelledByUser = false
        job?.cancel()
        // The cancelled coroutine sets DownloadState.Paused in its catch block.
    }

    /** Cancel: stops the job and deletes the partial file. */
    fun cancel(treeUri: Uri) {
        cancelledByUser = true
        job?.cancel()
        job = null
        scope.launch(Dispatchers.IO) {
            try {
                repo.findChild(treeUri, ModelConfig.PART_FILE_NAME)?.let { doc -> repo.deleteDocument(doc) }
            } catch (_: Exception) {
            }
            _state.value = DownloadState.Idle
        }
    }

    fun resetToIdle() {
        _state.value = DownloadState.Idle
    }

    private fun safePartSize(treeUri: Uri): Long = try {
        repo.findChild(treeUri, ModelConfig.PART_FILE_NAME)?.let { repo.querySize(it) } ?: 0L
    } catch (_: Exception) {
        0L
    }

    private suspend fun runDownload(treeUri: Uri) {
        try {
            // --- storage headroom check -----------------------------------
            val available = repo.availableStorageBytes()
            val already = safePartSize(treeUri)
            if (available >= 0 && available < ModelConfig.SIZE_BYTES - already + MIN_HEADROOM) {
                throw DownloadException(
                    "Not enough storage. The model needs ~${ModelConfig.APPROX_SIZE_GB} GB " +
                        "but only ${humanBytes(available)} is free."
                )
            }

            var docUri = repo.findChild(treeUri, ModelConfig.PART_FILE_NAME)
                ?: repo.createDocument(treeUri, ModelConfig.PART_FILE_NAME)
            if (docUri == null) {
                throw DownloadException(
                    "Could not create ${ModelConfig.PART_FILE_NAME} in the selected folder. " +
                        "Pick the folder again and make sure it is writable."
                )
            }

            // --- transfer with retries ------------------------------------
            var attempt = 0
            while (true) {
                attempt++
                try {
                    transfer(docUri)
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
                            safePartSize(treeUri),
                            retrying = true,
                        )
                    }
                    delay(backoffMs)
                }
            }

            _state.value = DownloadState.Completed
        } catch (ce: CancellationException) {
            // User paused (or cancelled - cancel() cleans up and resets state).
            if (!cancelledByUser) {
                _state.value = DownloadState.Paused(safePartSize(treeUri), ModelConfig.SIZE_BYTES)
            }
            throw ce
        } catch (e: Exception) {
            _state.value = DownloadState.Error(e.message ?: "download failed", safePartSize(treeUri))
        }
    }

    /**
     * One full transfer attempt (possibly resumed).
     *
     * Android has no public random-write API over a SAF file descriptor
     * (java.io.RandomAccessFile cannot wrap a FileDescriptor), so resume is
     * implemented with public APIs only:
     *   - current partial size comes from [ParcelFileDescriptor.statSize]
     *   - the shared fd position is advanced by reading-and-discarding
     *     (worst case: one extra local read of the existing partial file)
     *   - bytes are appended through a [FileOutputStream] on the same fd
     *   - if a server ignores the Range header, the partial document is
     *     recreated (there is no truncate) and the transfer starts from 0
     */
    private suspend fun transfer(docUri: Uri) = withContext(Dispatchers.IO) {
        var (targetUri, pfd) = openPartForWrite(docUri)
        var conn: HttpURLConnection? = null
        try {
            // Existing partial size via the DocumentsContract query - the same
            // proven path safePartSize() uses (no portable length API exists
            // on every provider's file descriptor).
            var offset = repo.querySize(targetUri).coerceAtLeast(0L)

            // The partial file may already be complete (a previous run died
            // right before rename/verification): go straight to verification.
            if (offset >= ModelConfig.SIZE_BYTES) {
                _state.value = DownloadState.Running(offset, ModelConfig.SIZE_BYTES, 0.0, 0L, offset)
                return@withContext
            }

            conn = openConnection(offset)
            var code = conn.responseCode
            if (code == HttpURLConnection.HTTP_OK && offset > 0) {
                // Server ignored the Range header: recreate the partial
                // document and start over from zero.
                conn.disconnect()
                conn = null
                pfd.close()
                repo.deleteDocument(targetUri)
                val re = openPartForWrite(targetUri)
                targetUri = re.first
                pfd = re.second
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

            // Advance the shared fd position to `offset` by reading and
            // discarding. Bounded by the existing partial size; a few seconds
            // at worst on local flash.
            if (offset > 0) {
                val skip = FileInputStream(pfd.fileDescriptor)
                val skipBuf = ByteArray(BUFFER)
                var remaining = offset
                while (remaining > 0) {
                    coroutineContext.ensureActive()
                    val n = skip.read(skipBuf, 0, minOf(skipBuf.size.toLong(), remaining).toInt())
                    if (n <= 0) break
                    remaining -= n
                }
                skip.close()
                if (remaining > 0) {
                    throw DownloadException("cannot position at resume offset $offset")
                }
            }

            FileOutputStream(pfd.fileDescriptor).use { out ->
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
                        out.write(buf, 0, n)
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
                out.fd.sync() // durability before declaring success
            }

            if (offset != ModelConfig.SIZE_BYTES) {
                throw DownloadException(
                    "incomplete download: received $offset of ${ModelConfig.SIZE_BYTES} bytes"
                )
            }
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
            try {
                pfd.close()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Opens the partial document for writing. Some providers reject "rw" or
     * fail on a deleted document; in that case the document is recreated.
     * Returns the (possibly new) document URI together with its descriptor.
     */
    private fun openPartForWrite(uri: Uri): Pair<Uri, ParcelFileDescriptor> = try {
        uri to repo.openForWrite(uri)
    } catch (e: Exception) {
        val treeUri = repo.savedTreeUri()
            ?: throw DownloadException("cannot reopen the partial file for writing", e)
        repo.deleteDocument(uri)
        val fresh = repo.createDocument(treeUri, ModelConfig.PART_FILE_NAME)
            ?: throw DownloadException("cannot recreate the partial file", e)
        fresh to repo.openForWrite(fresh)
    }

    private fun openConnection(from: Long): HttpURLConnection =
        (URL(ModelConfig.DOWNLOAD_URL).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 30_000
            readTimeout = 60_000
            setRequestProperty("User-Agent", "ShostaAI-Prototype/0.1 (offline AI assistant)")
            if (from > 0) setRequestProperty("Range", "bytes=$from-")
        }

    companion object {
        private const val MAX_ATTEMPTS = 5
        private const val BUFFER = 64 * 1024
        private const val UI_INTERVAL_NS = 250_000_000L // ~4 Hz UI updates
        private const val MIN_HEADROOM = 64L * 1024 * 1024
    }
}