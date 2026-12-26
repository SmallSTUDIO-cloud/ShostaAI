package ai.shosta.app.voice

import android.app.Application
import android.content.Context
import ai.shosta.app.download.humanBytes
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
import org.apache.commons.compress.archivers.ArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.coroutineContext

sealed interface VoiceInstallState {
    data object Idle : VoiceInstallState
    data class Running(
        val packId: String,
        val packTitle: String,
        val packIndex: Int,
        val packCount: Int,
        val bytesReceived: Long,
        val bytesTotal: Long,
    ) : VoiceInstallState {
        val fraction: Float get() = if (bytesTotal > 0) bytesReceived.toFloat() / bytesTotal else 0f
    }
    data object Completed : VoiceInstallState
    data class Error(val message: String) : VoiceInstallState
}

/**
 * Downloads + verifies + extracts the offline voice packs.
 *
 * Storage: app-specific external files dir (`Android/data/ai.shosta.app/
 * files/voice/<pack>/`) when available, internal files dir otherwise. No
 * permissions required; files vanish on uninstall (same contract as the
 * on-device brain). ~335 MB total across five packs.
 *
 * Integrity: exact byte count per pack (GitHub asset size) + post-extract
 * layout check + a successful engine load surfaces corrupt packs. GitHub
 * publishes no SHA-256 for these assets (verified 2026-12-23), so a hash
 * cannot be pinned - see docs/adr/0009-offline-voice.md.
 *
 * Atomicity: each pack is extracted into a sibling temp dir and renamed into
 * place only on success; a failed install never leaves a half-written pack
 * masquerading as installed. Part files resume across restarts.
 */
class VoicePackManager(private val app: Application) {

    private val root: File = resolveRoot(app)

    private val _state = MutableStateFlow<VoiceInstallState>(VoiceInstallState.Idle)
    val state: StateFlow<VoiceInstallState> = _state.asStateFlow()

    private var job: Job? = null
    @Volatile
    private var cancelledByUser = false

    private fun resolveRoot(context: Context): File {
        val external = context.getExternalFilesDir(null)
        val base = external ?: context.filesDir
        return File(base, "voice")
    }

    fun voiceRootDir(): File = root

    fun packDir(spec: VoicePackSpec): File = File(root, spec.installDirName)

    /** True when every required file of [spec] is on disk and non-trivial. */
    fun isInstalled(spec: VoicePackSpec): Boolean {
        val raw = spec.rawFileName
        if (raw != null) {
            // Single-file pack: exact byte count is the integrity check.
            val f = File(packDir(spec), raw)
            return f.isFile && f.length() == spec.archiveBytes
        }
        val dir = packDir(spec)
        if (!dir.isDirectory) return false
        var onnx = 0
        var files = 0
        var tokens = false
        dir.walkTopDown().maxDepth(4).forEach { f ->
            if (f.isFile) {
                files++
                if (f.name == "tokens.txt") tokens = true
                if (f.name.endsWith(".onnx", ignoreCase = true) && f.length() > 0L) onnx++
            }
        }
        val tokensOk = if (spec.kind == VoicePackKind.LEXICON) true else tokens
        return onnx >= spec.minOnnxFiles && files >= spec.minFiles && tokensOk
    }

    fun missingPacks(lang: String): List<VoicePackSpec> =
        VoicePacks.forLanguage(lang).filterNot { isInstalled(it) }

    fun allInstalled(): Boolean = VoicePacks.ALL.all { isInstalled(it) }

    fun voiceLanguageInstalled(lang: String): Boolean =
        VoicePacks.forLanguage(lang).all { isInstalled(it) }

    fun uninstallAll(): Boolean {
        stop()
        var ok = true
        VoicePacks.ALL.forEach { spec ->
            if (!deleteRecursively(packDir(spec))) ok = false
        }
        // Clean any stray temp dirs from interrupted installs.
        root.listFiles()?.filter { it.isDirectory && it.name.startsWith(".tmp-") }?.forEach {
            deleteRecursively(it)
        }
        _state.value = VoiceInstallState.Idle
        return ok
    }

    fun stop() {
        cancelledByUser = true
        job?.cancel()
        job = null
    }

    fun startInstall(scope: CoroutineScope) {
        if (job?.isActive == true) return
        cancelledByUser = false
        job = scope.launch { runInstall() }
    }

    private suspend fun runInstall() {
        try {
            cleanupStaleTempDirs()
            VoicePacks.ALL.forEachIndexed { index, spec ->
                if (isInstalled(spec)) return@forEachIndexed
                installPack(spec, index, VoicePacks.ALL.size)
            }
            _state.value = VoiceInstallState.Completed
        } catch (ce: CancellationException) {
            if (!cancelledByUser) {
                _state.value = VoiceInstallState.Error("Voice download was interrupted.")
            } else {
                _state.value = VoiceInstallState.Idle
            }
            throw ce
        } catch (e: Exception) {
            _state.value = VoiceInstallState.Error(e.message ?: "voice download failed")
        }
    }

    private suspend fun installPack(spec: VoicePackSpec, index: Int, count: Int) {
        val part = File(root, spec.archiveName + ".part")
        if (!root.exists() && !root.mkdirs()) {
            throw IOException("could not create ${root.absolutePath}")
        }
        // --- headroom --------------------------------------------------------
        val free = usableSpace()
        val remaining = VoicePacks.ALL.drop(index).sumOf { it.archiveBytes }
        if (free >= 0 && free < remaining + MIN_HEADROOM) {
            throw IOException(
                "Not enough storage. Voice packs need ~${humanBytes(remaining)} but only " +
                    "${humanBytes(free)} is free on this device.",
            )
        }
        // --- transfer with retries -------------------------------------------
        var attempt = 0
        while (true) {
            attempt++
            try {
                transfer(spec, part, index, count)
                break
            } catch (io: IOException) {
                if (attempt >= MAX_ATTEMPTS) {
                    throw IOException(
                        "Voice download failed after $attempt attempts (${io.message}). " +
                            "The partial file was kept - press Retry to continue.", io,
                    )
                }
                delay((1L shl attempt).coerceAtMost(30L) * 1000L)
            }
        }
        if (part.length() != spec.archiveBytes) {
            throw IOException(
                "Downloaded ${spec.archiveName} is ${part.length()} bytes, expected " +
                    "${spec.archiveBytes}. The server may have sent a truncated file - press Retry.",
            )
        }
        // --- single-file pack: no extraction ---------------------------------
        if (spec.rawFileName != null) {
            val dir = packDir(spec)
            if (dir.exists()) deleteRecursively(dir)
            if (!dir.mkdirs()) throw IOException("could not create ${dir.absolutePath}")
            val target = File(dir, spec.rawFileName)
            if (!part.renameTo(target)) {
                // Cross-device rename can fail; fall back to a copy.
                part.inputStream().use { input -> target.outputStream().use { input.copyTo(it) } }
                try { part.delete() } catch (_: Exception) {}
            }
            if (target.length() != spec.archiveBytes) {
                throw IOException("Installed ${spec.archiveName} has the wrong size - press Retry.")
            }
            return
        }
        // --- extract (temp dir → atomic rename) -------------------------------
        val tmp = File(root, ".tmp-${spec.installDirName}-${System.nanoTime()}")
        try {
            withContext(Dispatchers.IO) { extractTarBz2(part, tmp) }
            val target = packDir(spec)
            if (target.exists()) deleteRecursively(target)
            if (!tmp.renameTo(target)) {
                throw IOException("could not move extracted voice pack into place")
            }
        } catch (e: Exception) {
            deleteRecursively(tmp)
            throw e
        } finally {
            try { part.delete() } catch (_: Exception) {}
        }
        if (!isInstalled(spec)) {
            throw IOException(
                "Extracted ${spec.archiveName} does not look like a complete voice pack - press Retry.",
            )
        }
    }

    private suspend fun transfer(spec: VoicePackSpec, part: File, index: Int, count: Int) =
        withContext(Dispatchers.IO) {
            var offset = if (part.exists()) part.length() else 0L
            if (offset > spec.archiveBytes) {
                // Over-long partial: corrupt — restart this pack from zero.
                part.delete(); offset = 0L
            }
            var conn: HttpURLConnection? = openConnection(spec.url, offset)
            try {
                // openConnection() never returns null here (see its signature);
                // the nullable local exists only because resuming can close +
                // reopen it.
                var code = requireNotNull(conn) { "fresh HTTP connection unexpectedly null" }.responseCode
                if (code == HttpURLConnection.HTTP_OK && offset > 0) {
                    conn.disconnect(); conn = null
                    part.delete(); offset = 0L
                    conn = openConnection(spec.url, 0L)
                    code = conn.responseCode
                }
                if (code != HttpURLConnection.HTTP_PARTIAL && code != HttpURLConnection.HTTP_OK) {
                    throw IOException("server returned HTTP $code for ${spec.archiveName}")
                }
                // Report progress against the pinned exact asset size rather
                // than Content-Length: we know it exactly, and some servers
                // omit Content-Length (or misreport it on range responses),
                // which would leave the bar stuck at ~0%.
                val total = spec.archiveBytes

                RandomAccessFile(part, "rw").use { raf ->
                    raf.seek(offset)
                    conn.inputStream.use { input ->
                        val buf = ByteArray(BUFFER)
                        var received = offset
                        var lastEmit = 0L
                        while (true) {
                            coroutineContext.ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            if (n == 0) continue
                            raf.write(buf, 0, n)
                            received += n
                            val now = System.nanoTime()
                            if (lastEmit == 0L || now - lastEmit >= UI_INTERVAL_NS) {
                                _state.update {
                                    VoiceInstallState.Running(
                                        packId = spec.id,
                                        packTitle = spec.title,
                                        packIndex = index,
                                        packCount = count,
                                        bytesReceived = received,
                                        bytesTotal = total,
                                    )
                                }
                                lastEmit = now
                            }
                        }
                    }
                    raf.fd.sync()
                }
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        }

    private fun openConnection(url: String, from: Long): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 30_000
            readTimeout = 60_000
            setRequestProperty("User-Agent", "ShostaAI-2.0 (offline voice packs)")
            if (from > 0) setRequestProperty("Range", "bytes=$from-")
        }

    private fun extractTarBz2(archive: File, destDir: File) {
        if (!destDir.exists() && !destDir.mkdirs()) {
            throw IOException("could not create ${destDir.absolutePath}")
        }
        val prefix = archiveCommonPrefix(archive)
        val rootPath = destDir.canonicalFile.path + File.separator
        BZip2CompressorInputStream(BufferedInputStream(FileInputStream(archive))).use { bz ->
            TarArchiveInputStream(bz).use { tar ->
                var entry: ArchiveEntry? = tar.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory) {
                        val name = stripArchivePrefix(entry.name, prefix)
                        if (name.isNotEmpty()) {
                            val outFile = File(destDir, name)
                            val canonical = outFile.canonicalFile
                            if (!canonical.path.startsWith(rootPath)) {
                                throw SecurityException("unsafe path in voice archive: ${entry.name}")
                            }
                            canonical.parentFile?.mkdirs()
                            canonical.outputStream().use { out -> tar.copyTo(out, BUFFER) }
                        }
                    }
                    entry = tar.nextEntry
                }
            }
        }
    }

    /**
     * GitHub release tarballs may or may not wrap everything in one
     * top-level directory (e.g. `sherpa-onnx-.../encoder.onnx` vs flat files).
     * Determine the shared leading component by scanning the entry list once,
     * then strip exactly that prefix - never more, never less.
     */
    private fun archiveCommonPrefix(archive: File): String {
        var prefix: String? = null
        BZip2CompressorInputStream(BufferedInputStream(FileInputStream(archive))).use { bz ->
            TarArchiveInputStream(bz).use { tar ->
                var entry: ArchiveEntry? = tar.nextEntry
                while (entry != null) {
                    val name = entry.name.replace('\\', '/').removePrefix("./")
                    val idx = name.indexOf('/')
                    val top = if (idx >= 0) name.substring(0, idx + 1) else ""
                    prefix = when {
                        prefix == null -> top
                        prefix == top -> prefix
                        else -> ""
                    }
                    entry = tar.nextEntry
                }
            }
        }
        return prefix.orEmpty()
    }

    private fun stripArchivePrefix(entryName: String, prefix: String): String {
        val normalized = entryName.replace('\\', '/').removePrefix("./")
        val stripped = if (prefix.isNotEmpty() && normalized.startsWith(prefix)) {
            normalized.substring(prefix.length)
        } else {
            normalized
        }
        return if (stripped.startsWith("../") || stripped.startsWith("/") || stripped == "..") "" else stripped
    }

    private fun usableSpace(): Long = try {
        val d = if (root.exists()) root else root.parentFile ?: return -1L
        d.usableSpace.coerceAtLeast(0L)
    } catch (_: Exception) { -1L }

    private fun cleanupStaleTempDirs() {
        root.listFiles()?.filter { it.isDirectory && it.name.startsWith(".tmp-") }?.forEach {
            deleteRecursively(it)
        }
    }

    private fun deleteRecursively(f: File): Boolean {
        if (f.isDirectory) f.listFiles()?.forEach { deleteRecursively(it) }
        return try { f.delete() } catch (_: Exception) { false }
    }

    private companion object {
        private const val MAX_ATTEMPTS = 5
        private const val BUFFER = 64 * 1024
        private const val UI_INTERVAL_NS = 250_000_000L
        private const val MIN_HEADROOM = 128L * 1024 * 1024
    }
}
