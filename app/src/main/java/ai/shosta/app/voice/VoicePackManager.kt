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
import ai.shosta.app.data.assets.AssetEntry
import ai.shosta.app.data.assets.AssetKind
import ai.shosta.app.data.assets.AssetManifest
import ai.shosta.app.data.assets.SharedAssets
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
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

/** State of a SAF "restore voice packs from folder" pass. */
sealed interface VoiceImportState {
    data object Idle : VoiceImportState
    data class Running(val packIndex: Int, val packCount: Int, val packTitle: String) : VoiceImportState
    data class Completed(
        /** Pack ids copied in this run. */
        val imported: List<String>,
        /** Pack ids already present locally (nothing copied). */
        val alreadyPresent: List<String>,
        /** Pack ids not found in the folder or failing verification. */
        val failed: List<String>,
    ) : VoiceImportState
    data class Error(val message: String) : VoiceImportState
}

/** Raw result returned by [VoicePackManager.importPacksFromTree]. */
data class VoiceImportResult(
    val imported: List<String>,
    val alreadyPresent: List<String>,
    val failed: List<String>,
)

/**
 * Downloads + verifies + extracts the offline voice packs.
 *
 * Storage: the shared, persistent `<shared>/Shosta AI/voice` folder when the
 * OS grants direct shared-storage access (so packs survive uninstall /
 * reinstall, exactly like the brain), otherwise the app-specific external
 * files dir (`Android/data/ai.shosta.app/files/voice`) with internal files
 * dir as a last resort. No permissions are requested; when Android blocks
 * shared storage the app works normally but the packs are swept on uninstall
 * (the UI says so — nothing is faked). ~335 MB total across five packs.
 *
 * Integrity: exact byte count per pack (GitHub asset size) + post-extract
 * layout check + a successful engine load surfaces corrupt packs. GitHub
 * publishes no SHA-256 for these assets (verified 2026-12-23), so a hash
 * cannot be pinned - see docs/adr/0009-offline-voice.md.
 *
 * Atomicity: each pack is extracted into a sibling temp dir and renamed into
 * place only on success; a failed install never leaves a half-written pack
 * masquerading as installed. Part files resume across restarts.
 *
 * When the shared root is available, successfully installed packs are also
 * recorded in `<root>/manifest.txt` so a reinstalled app re-discovers them
 * without re-downloading.
 */
class VoicePackManager(private val app: Application) {

    private val sharedRoot: File? = SharedAssets.findDirectRoot(app)
    private val root: File = sharedRoot?.let { SharedAssets.voiceDir(it) } ?: resolveRoot(app)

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

    /** True when packs live in the shared, persistent folder (not swept on uninstall). */
    fun isSharedRoot(): Boolean = sharedRoot != null

    fun voiceRootDir(): File = root

    // ------------------------------------------------------------------
    // Shared-storage manifest + legacy migration
    // ------------------------------------------------------------------

    private val manifestPrefs = app.getSharedPreferences("shosta_settings", android.content.Context.MODE_PRIVATE)
    private val MIGRATED_FLAG = "shared_voice_migrated"

    private fun assetId(spec: VoicePackSpec): String = "voice." + spec.id
    private fun manifestKind(spec: VoicePackSpec): AssetKind =
        when (spec.kind) {
            VoicePackKind.STT -> AssetKind.STT
            VoicePackKind.TTS -> AssetKind.TTS
            VoicePackKind.LEXICON -> AssetKind.LEXICON
        }
    private fun relPath(spec: VoicePackSpec): String = "voice/${spec.installDirName}"

    /** Record an installed pack in the shared manifest (no-op off shared root). */
    private fun recordInstalled(spec: VoicePackSpec) {
        sharedRoot?.let { root ->
            SharedAssets.recordAsset(
                root,
                AssetEntry(
                    id = assetId(spec),
                    kind = manifestKind(spec),
                    relPath = relPath(spec),
                    sizeBytes = -1, // directory-layout entry; layout check governs
                    sha256 = null,
                    version = "1",
                    installedMs = System.currentTimeMillis(),
                ),
            )
        }
    }

    private fun forgetInstalled(spec: VoicePackSpec) {
        sharedRoot?.let { root -> SharedAssets.forgetAsset(root, assetId(spec)) }
    }

    /**
     * Converge the shared manifest with reality: installed packs get entries,
     * vanished packs lose them. O(packs) filesystem stats; safe to call at
     * every startup. No-op off the shared root.
     */
    fun reconcileManifest() {
        val root = sharedRoot ?: return
        val manifest = AssetManifest.load(SharedAssets.manifestFile(root))
        for (spec in VoicePacks.ALL) {
            val installed = isInstalled(spec)
            val entry = manifest.find(assetId(spec))
            when {
                installed && entry == null -> recordInstalled(spec)
                !installed && entry != null -> forgetInstalled(spec)
            }
        }
    }

    /**
     * One-time migration of voice packs installed by older builds into the
     * app-specific external/internal dir. Copies pack by pack into the shared
     * root, verifies the layout there, and only then removes the legacy copy
     * (no data loss on failure; the pack is retried on the next launch).
     * Returns the number of packs migrated. No-op without a shared root.
     */
    fun migrateLegacyToSharedIfPossible(): Int {
        val target = sharedRoot ?: return 0
        if (manifestPrefs.getBoolean(MIGRATED_FLAG, false)) return 0
        val legacy = resolveRoot(app)
        if (legacy.absolutePath == root.absolutePath) {
            manifestPrefs.edit().putBoolean(MIGRATED_FLAG, true).apply()
            return 0
        }
        if (!legacy.isDirectory) {
            manifestPrefs.edit().putBoolean(MIGRATED_FLAG, true).apply()
            return 0
        }
        var migrated = 0
        var clean = true
        for (spec in VoicePacks.ALL) {
            val src = File(legacy, spec.installDirName)
            val dest = File(root, spec.installDirName)
            if (!src.exists()) continue
            if (dest.exists()) {
                // Target already present (maybe complete): only drop the legacy
                // copy once the shared copy verifies.
                if (isInstalled(spec)) {
                    deleteRecursively(src)
                    recordInstalled(spec)
                } else {
                    clean = false
                }
                continue
            }
            val tmp = File(root, ".tmp-migrate-${spec.installDirName}-${System.nanoTime()}")
            try {
                if (!root.exists() && !root.mkdirs()) { clean = false; break }
                copyRecursively(src, tmp)
                if (!tmp.renameTo(dest)) {
                    clean = false
                    deleteRecursively(tmp)
                    continue
                }
                if (isInstalled(spec)) {
                    deleteRecursively(src)
                    recordInstalled(spec)
                    migrated++
                } else {
                    // Copied but broken: remove the half-migrated copy, keep legacy.
                    deleteRecursively(dest)
                    clean = false
                }
            } catch (_: Exception) {
                deleteRecursively(tmp)
                clean = false
            }
        }
        if (clean) manifestPrefs.edit().putBoolean(MIGRATED_FLAG, true).apply()
        return migrated
    }

    private fun copyRecursively(src: File, dest: File) {
        if (src.isDirectory) {
            if (!dest.mkdirs() && !dest.isDirectory) throw IOException("could not create ${dest.absolutePath}")
            for (child in src.listFiles() ?: emptyArray()) {
                copyRecursively(child, File(dest, child.name))
            }
        } else {
            src.inputStream().use { input ->
                dest.outputStream().use { output -> input.copyTo(output, BUFFER) }
            }
        }
    }

    // ------------------------------------------------------------------
    // SAF import: reuse packs from a user-picked folder without re-downloading
    // ------------------------------------------------------------------

    private class TreeEntry(val docId: String, val name: String, val isDir: Boolean, val size: Long)

    private fun treeChildren(treeUri: Uri, parentDocId: String): List<TreeEntry> {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val out = mutableListOf<TreeEntry>()
        try {
            app.contentResolver.query(
                childrenUri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                    DocumentsContract.Document.COLUMN_SIZE,
                ),
                null, null, null,
            )?.use { c ->
                val idIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                while (c.moveToNext()) {
                    val id = if (idIdx >= 0) c.getString(idIdx) else null
                    val name = if (nameIdx >= 0) c.getString(nameIdx) else null
                    if (id.isNullOrEmpty() || name.isNullOrEmpty()) continue
                    val mime = if (mimeIdx >= 0) c.getString(mimeIdx).orEmpty() else ""
                    val size = if (sizeIdx >= 0) c.getLong(sizeIdx) else -1L
                    out += TreeEntry(id, name, mime == DocumentsContract.Document.MIME_TYPE_DIR, size)
                }
            }
        } catch (e: Exception) {
            Log.w("ShostaVoice", "tree query failed for $treeUri", e)
            throw IOException(
                "Could not read the picked folder (${e.message ?: e.javaClass.simpleName}). " +
                    "Pick the folder once more, or pick the “Shosta AI” folder on shared storage.",
            )
        }
        return out
    }

    /**
     * Locate the document id of the folder that holds [spec]'s files inside
     * the picked tree. Probes, in order:
     *   1. `<tree>/voice/<installDirName>`  (the shared "Shosta AI" root)
     *   2. `<tree>/<installDirName>`        (the voice folder itself)
     *   3. the tree root itself             (a pack folder picked directly)
     * Returns null when the pack is not there.
     */
    private fun findPackDirInTree(
        treeUri: Uri,
        spec: VoicePackSpec,
        treeDocId: String,
        rootKids: List<TreeEntry>,
    ): String? {
        rootKids.firstOrNull { it.isDir && it.name == SharedAssets.VOICE_SUBDIR }?.let { voice ->
            treeChildren(treeUri, voice.docId)
                .firstOrNull { it.isDir && it.name == spec.installDirName }
                ?.let { return it.docId }
        }
        rootKids.firstOrNull { it.isDir && it.name == spec.installDirName }?.let { return it.docId }
        if (rootKids.any { it.name == "tokens.txt" || it.name.endsWith(".onnx", ignoreCase = true) }) {
            return treeDocId
        }
        return null
    }

    /** Recursively copy a SAF tree directory into [destDir]. */
    private fun copyTreeDir(treeUri: Uri, dirDocId: String, destDir: File) {
        if (!destDir.mkdirs() && !destDir.isDirectory) {
            throw IOException("could not create ${destDir.absolutePath}")
        }
        for (child in treeChildren(treeUri, dirDocId)) {
            val dest = File(destDir, child.name)
            if (child.isDir) {
                copyTreeDir(treeUri, child.docId, dest)
            } else {
                val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, child.docId)
                val input = app.contentResolver.openInputStream(docUri)
                    ?: throw IOException("could not open ${child.name} in the picked folder")
                input.use { src -> dest.outputStream().use { out -> src.copyTo(out, BUFFER) } }
            }
        }
    }

    /**
     * Copy every missing voice pack from a user-picked SAF tree (e.g. the
     * shared “Shosta AI” folder) into the active voice root, without
     * re-downloading anything.
     *
     * Each pack is copied into a temp directory, verified with the same
     * layout rules used for downloads, and only then renamed into place
     * (verify-then-swap; a broken source never lands in the pack slot). An
     * existing-but-broken destination is moved aside (.broken-import-*) and
     * never deleted. Packs already installed are skipped. Works whether or
     * not direct shared-storage access is granted — SAF is the fallback
     * route Android cannot revoke once the user picks the folder.
     */
    fun importPacksFromTree(
        treeUri: Uri,
        onProgress: (packIndex: Int, packCount: Int, packTitle: String) -> Unit = { _, _, _ -> },
    ): VoiceImportResult {
        val imported = mutableListOf<String>()
        val alreadyPresent = mutableListOf<String>()
        val failed = mutableListOf<String>()
        // Fail fast with one friendly error when the picked folder cannot be
        // read at all, instead of marking every pack "failed".
        val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
            ?: throw IOException("The picked folder cannot be read as a tree. Pick the folder again.")
        val rootKids = treeChildren(treeUri, treeDocId)
        // Sweep stale import temp dirs from previous interrupted runs.
        root.listFiles()?.filter { it.isDirectory && it.name.startsWith(".tmp-import-") }
            ?.forEach { deleteRecursively(it) }
        VoicePacks.ALL.forEachIndexed { index, spec ->
            if (isInstalled(spec)) {
                alreadyPresent += spec.id
                return@forEachIndexed
            }
            onProgress(index, VoicePacks.ALL.size, spec.title)
            try {
                val dirDocId = findPackDirInTree(treeUri, spec, treeDocId, rootKids)
                if (dirDocId == null) {
                    failed += spec.id
                    return@forEachIndexed
                }
                val tmp = File(root, ".tmp-import-${spec.installDirName}-${System.nanoTime()}")
                try {
                    copyTreeDir(treeUri, dirDocId, tmp)
                    if (!VoicePackLayout.isInstalledIn(tmp, spec)) {
                        throw IOException("copied pack does not pass layout verification")
                    }
                    val dest = packDir(spec)
                    if (dest.exists()) {
                        val aside = File(root, ".broken-import-${spec.installDirName}-${System.nanoTime()}")
                        if (!dest.renameTo(aside)) {
                            throw IOException("existing ${dest.name} could not be moved aside")
                        }
                    }
                    if (!tmp.renameTo(dest)) {
                        throw IOException("could not place ${dest.name}")
                    }
                    recordInstalled(spec)
                    imported += spec.id
                } catch (e: Exception) {
                    deleteRecursively(tmp)
                    Log.w("ShostaVoice", "import of ${spec.id} failed", e)
                    failed += spec.id
                }
            } catch (e: Exception) {
                Log.w("ShostaVoice", "import of ${spec.id} failed", e)
                failed += spec.id
            }
        }
        return VoiceImportResult(imported, alreadyPresent, failed)
    }

    fun packDir(spec: VoicePackSpec): File = File(root, spec.installDirName)

    /** True when every required file of [spec] is on disk and non-trivial. */
    fun isInstalled(spec: VoicePackSpec): Boolean =
        VoicePackLayout.isInstalledIn(packDir(spec), spec)

    fun missingPacks(lang: String): List<VoicePackSpec> =
        VoicePacks.forLanguage(lang).filterNot { isInstalled(it) }

    fun allInstalled(): Boolean = VoicePacks.ALL.all { isInstalled(it) }

    fun voiceLanguageInstalled(lang: String): Boolean =
        VoicePacks.forLanguage(lang).all { isInstalled(it) }

    fun uninstallAll(): Boolean {
        stop()
        var ok = true
        VoicePacks.ALL.forEach { spec ->
            if (!deleteRecursively(packDir(spec))) ok = false else forgetInstalled(spec)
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
            recordInstalled(spec)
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
        recordInstalled(spec)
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
