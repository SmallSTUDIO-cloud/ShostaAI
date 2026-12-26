package ai.shosta.app.data.assets

import ai.shosta.app.ModelConfig
import java.io.File

/**
 * Shared, persistent storage for every large asset the app downloads:
 * the Qwen brain, STT/TTS voice packs, and future packs (e.g. vision).
 *
 * ## Why
 * Everything shipped in 0.2.1 lived in app-specific directories
 * (`/Android/data/ai.shosta.app/...`), which Android removes on uninstall.
 * Reinstalling the app meant re-downloading ~1.6 GB. The assets now live in
 * a single, clearly named folder on shared storage:
 *
 * ```
 * <shared>/Shosta AI/
 *   manifest.txt          <- line-based index (see AssetManifest)
 *   model/ShostaAI.gguf   <- the brain
 *   voice/<pack>/...      <- STT/TTS packs (as before)
 * ```
 *
 * The folder survives uninstall/reinstall. After a reinstall, the app
 * re-discovers and re-registers verified assets with **no setup clicks** —
 * provided Android still lets the app see shared storage (see below).
 *
 * ## Android storage restrictions (honest contract)
 * On Android 10+ (targetSdk >= 29) scoped storage forbids arbitrary apps
 * from reading/writing shared storage by path. The only routes to a shared
 * "Shosta AI" folder are:
 *
 *  1. "All files access" (`MANAGE_EXTERNAL_STORAGE`) granted in system
 *     Settings — direct paths, memory-mappable, works everywhere. The user
 *     must opt in; the app never requests it silently.
 *  2. Android <= 9 with READ/WRITE_EXTERNAL_STORAGE granted — direct paths.
 *  3. SAF (`ACTION_OPEN_DOCUMENT_TREE`) with a persisted permission — this
 *     is what the model download uses today; it works for the brain
 *     (mmap via openFileDescriptor) but NOT for voice packs, because the
 *     sherpa-onnx engine requires real filesystem paths. SAF tree access is
 *     also wiped on uninstall (re-grant fixes it).
 *
 * Nothing in this file bypasses those rules: [canUseDirectSharedStorage]
 * reports what the OS actually allows right now, and [findDirectRoot]
 * returns null when direct access is unavailable. Callers fall back to
 * app-specific storage (current behaviour) and surface an honest explainer
 * — they never pretend the files are unreachable-or-missing.
 */

enum class AssetKind { MODEL_BRAIN, STT, TTS, LEXICON, VISION, OTHER }

data class AssetEntry(
    val id: String,
    val kind: AssetKind,
    /** Path relative to the "Shosta AI" root, posix-separated, e.g. `model/ShostaAI.gguf`. */
    val relPath: String,
    /** Exact expected byte size, or -1 when not pinned (voice packs). */
    val sizeBytes: Long = -1L,
    /** Lowercase hex SHA-256, or null when not pinned (voice packs ship no upstream hash). */
    val sha256: String? = null,
    /** Asset producer version (git tag / release name); "1" for the current brain. */
    val version: String = "1",
    val installedMs: Long = System.currentTimeMillis(),
) {
    /** Directory-style entries (extracted voice packs) are checked by layout, not bytes. */
    val isDirectoryEntry: Boolean get() = sizeBytes < 0 && sha256 == null
}

data class ScanReport(
    /** Present on disk and consistent with the manifest (or pinned spec). */
    val valid: List<AssetEntry>,
    /** In the manifest but absent on disk. */
    val missing: List<AssetEntry>,
    /** Present but inconsistent (wrong size, wrong hash, broken layout). */
    val corrupted: List<AssetEntry>,
) {
    val isClean: Boolean get() = missing.isEmpty() && corrupted.isEmpty()
}

object SharedAssets {

    /** The clearly named folder everything lives in. */
    const val ROOT_DIR_NAME = "Shosta AI"
    const val MANIFEST_FILE_NAME = "manifest.txt"
    const val MODEL_SUBDIR = "model"
    const val VOICE_SUBDIR = "voice"

    const val BRAIN_ASSET_ID = "model.brain"

    fun brainRelPath(): String = "$MODEL_SUBDIR/${ModelConfig.SAVE_FILE_NAME}"

    // ------------------------------------------------------------------
    // Access probe (Android-version dependent; not unit-testable on JVM)
    // ------------------------------------------------------------------

    /**
     * Pure access decision, unit-testable on the JVM. The Android-facing
     * wrapper [canUseDirectSharedStorage] only gathers SDK/permission state
     * and feeds it here — the policy lives in exactly one place:
     *
     *  - API 30+ (Android 11+): "All files access" granted in Settings
     *    (MANAGE_EXTERNAL_STORAGE). Nothing else qualifies.
     *  - API 29 (Android 10):    scoped storage with no declared legacy flag,
     *    so direct paths are NEVER available here (SAF-only).
     *  - API <= 28 (Android 9):  direct paths with WRITE_EXTERNAL_STORAGE.
     */
    internal fun accessDecision(
        sdkInt: Int,
        manageAllFilesGranted: Boolean,
        legacyWriteGranted: Boolean,
    ): Boolean = when {
        sdkInt >= 30 -> manageAllFilesGranted
        sdkInt == 29 -> false
        else -> legacyWriteGranted
    }

    /**
     * True when the OS allows this app to use direct filesystem paths in
     * shared storage right now. Deliberately checks far more than a mere
     * "directory exists" — scoped storage lies about existence on some OEMs.
     */
    fun canUseDirectSharedStorage(context: android.content.Context): Boolean {
        val sdk = android.os.Build.VERSION.SDK_INT
        val manageAll = if (sdk >= 30) {
            runCatching { android.os.Environment.isExternalStorageManager() }.getOrDefault(false)
        } else false
        val legacyWrite = if (sdk < 29) {
            androidx.core.content.ContextCompat.checkSelfPermission(
                context, android.Manifest.permission.WRITE_EXTERNAL_STORAGE,
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        } else false
        return accessDecision(sdk, manageAll, legacyWrite)
    }

    /**
     * Returns a usable direct root, creating `<shared>/Shosta AI/` if the OS
     * allows it right now. Null when direct shared-storage access is
     * unavailable (caller falls back to app-specific storage).
     */
    @Suppress("DEPRECATION") // getExternalStorageDirectory() — the only direct path on API <= 28/29
    fun findDirectRoot(context: android.content.Context): File? {
        if (!canUseDirectSharedStorage(context)) return null
        val candidates = buildList {
            add(File(android.os.Environment.getExternalStorageDirectory(), ROOT_DIR_NAME))
            add(File("/storage/emulated/0", ROOT_DIR_NAME))
            add(File("/storage/self/primary", ROOT_DIR_NAME))
        }
        for (dir in candidates) {
            if (probeWritable(dir)) return dir
        }
        // Nothing exists yet: create the first candidate.
        val target = candidates.first()
        return runCatching { target.mkdirs(); target.takeIf { it.isDirectory && it.canWrite() } }
            .getOrNull()
    }

    /** True when [dir] exists (or can be created) and is writable. */
    private fun probeWritable(dir: File): Boolean = try {
        if (!dir.exists()) dir.mkdirs()
        dir.isDirectory && dir.canWrite()
    } catch (_: Exception) {
        false
    }

    // ------------------------------------------------------------------
    // Layout
    // ------------------------------------------------------------------

    fun modelDir(root: File): File = File(root, MODEL_SUBDIR)
    fun voiceDir(root: File): File = File(root, VOICE_SUBDIR)
    fun brainFile(root: File): File = File(modelDir(root), ModelConfig.SAVE_FILE_NAME)
    fun brainPartFile(root: File): File = File(modelDir(root), ModelConfig.SAVE_PART_FILE_NAME)
    fun manifestFile(root: File): File = File(root, MANIFEST_FILE_NAME)

    // ------------------------------------------------------------------
    // Brain discovery (files + manifest). Pure filesystem; no 1.3 GB hashing
    // in the steady state (see verifyBrain).
    // ------------------------------------------------------------------

    /**
     * Candidate brain files inside [root], in preference order:
     * manifest entry first, then well-known names (current, then legacy).
     * Pure: does not hash; callers decide how hard to verify.
     */
    fun brainCandidates(root: File): List<File> {
        val out = LinkedHashSet<File>()
        val manifest = AssetManifest.load(manifestFile(root))
        manifest.find(BRAIN_ASSET_ID)?.let { entry ->
            if (isSafeRelPath(entry.relPath)) out += File(root, entry.relPath)
        }
        out += brainFile(root)
        out += File(modelDir(root), ModelConfig.LEGACY_SAVE_FILE_NAME)
        out += File(root, ModelConfig.SAVE_FILE_NAME)
        out += File(root, ModelConfig.LEGACY_SAVE_FILE_NAME)
        return out.filter { it.isFile }
    }

    /** A candidate is "present" if it exists; byte-level verification happens in [verifyBrain]. */
    fun findPresentBrain(root: File): File? = brainCandidates(root).firstOrNull()

    /**
     * Full integrity check for the brain. Streaming SHA-256 (~20–60 s for
     * 1.3 GB on budget hardware) — only runs when no verified registration
     * exists (fresh install, reinstall, or a mismatch report).
     *
     * [expectedSize]/[expectedSha256] default to the pinned spec but are
     * parameters so unit tests can exercise the hash path with fixtures.
     */
    fun verifyBrain(
        root: File,
        expectedSize: Long = ModelConfig.SIZE_BYTES,
        expectedSha256: String = ModelConfig.SHA256,
    ): File? {
        for (candidate in brainCandidates(root)) {
            if (candidate.length() != expectedSize) continue
            val hash = sha256File(candidate)
            if (hash.equals(expectedSha256, ignoreCase = true)) return candidate
        }
        return null
    }

    // ------------------------------------------------------------------
    // Generic scan (used for voice packs and future assets)
    // ------------------------------------------------------------------

    /**
     * Quick reconciliation pass: every manifest entry is checked for presence
     * and cheap consistency (size for files; layout for directories). Never
     * hashes large files — see [verifyBrain] for the deep check.
     */
    fun scan(root: File, layoutOk: (AssetEntry, File) -> Boolean = { e, f ->
        if (e.isDirectoryEntry) f.isDirectory else f.isFile && (e.sizeBytes < 0 || f.length() == e.sizeBytes)
    }): ScanReport {
        val manifest = AssetManifest.load(manifestFile(root))
        val valid = mutableListOf<AssetEntry>()
        val missing = mutableListOf<AssetEntry>()
        val corrupted = mutableListOf<AssetEntry>()
        for (entry in manifest.entries) {
            if (!isSafeRelPath(entry.relPath)) { corrupted += entry; continue }
            val target = File(root, entry.relPath)
            when {
                !target.exists() -> missing += entry
                !layoutOk(entry, target) -> corrupted += entry
                else -> valid += entry
            }
        }
        return ScanReport(valid, missing, corrupted)
    }

    /** Drop entries whose files vanished; returns the pruned manifest (caller saves it). */
    fun pruneMissing(manifest: AssetManifest, root: File): AssetManifest {
        val kept = manifest.entries.filter { e ->
            isSafeRelPath(e.relPath) && File(root, e.relPath).exists()
        }
        return manifest.copy(entries = kept)
    }

    fun isSafeRelPath(relPath: String): Boolean {
        if (relPath.isBlank()) return false
        if (relPath.startsWith("/") || relPath.startsWith("\\")) return false
        // Tolerate trailing slashes and harmless "." segments; reject ".." and
        // empty segments outright so a hand-edited manifest cannot escape root.
        val normalized = relPath.replace('\\', '/').trim('/')
        if (normalized.isEmpty()) return false
        return normalized.split('/').none { it == ".." || it == "." || it.isEmpty() }
    }

    private val manifestLock = Any()

    /**
     * Read-modify-write the shared manifest under a process-local lock.
     * Returns true when the manifest was saved. Never throws.
     */
    fun mutateManifest(root: File, edit: (AssetManifest) -> AssetManifest): Boolean =
        synchronized(manifestLock) {
            try {
                val current = AssetManifest.load(manifestFile(root))
                val updated = edit(current)
                AssetManifest.save(manifestFile(root), updated)
            } catch (_: Exception) {
                false
            }
        }

    /** Upsert the manifest entry for an asset (installed / verified). */
    fun recordAsset(root: File, entry: AssetEntry): Boolean =
        mutateManifest(root) { it.upsert(entry) }

    /** Drop the manifest entry for [id] (e.g. uninstalled pack). */
    fun forgetAsset(root: File, id: String): Boolean =
        mutateManifest(root) { it.remove(id) }

    /** Streaming SHA-256 of a file (pure Java; unit-testable). */
    fun sha256File(file: File): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(1 shl 16)
        file.inputStream().use { input ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        val sb = StringBuilder(64)
        for (b in md.digest()) sb.append("%02x".format(b))
        return sb.toString()
    }
}

/**
 * The shared manifest. Intentionally line-based, not JSON: zero dependencies,
 * diff-friendly, trivially parseable on every API level, and small. Format:
 *
 * ```
 * SHOSTA-ASSETS 1
 * <id>|<KIND>|<relPath>|<sizeBytes>|<sha256-or->|<version>|<installedMs>
 * ```
 *
 * `sizeBytes` = -1 and `sha256` = `-` mark directory-layout entries (extracted
 * voice packs), which are validated by [VoicePackManager] layout rules.
 * Parsing ignores blank lines and `#` comments, validates every field, and
 * never throws on corrupt lines — corrupt lines are dropped, the rest is
 * kept (a manifest is an index, never a point of failure).
 */
data class AssetManifest(val entries: List<AssetEntry>) {

    fun find(id: String): AssetEntry? = entries.find { it.id == id }

    fun forKind(kind: AssetKind): List<AssetEntry> = entries.filter { it.kind == kind }

    fun upsert(entry: AssetEntry): AssetManifest =
        copy(entries = entries.filterNot { it.id == entry.id } + entry)

    fun remove(id: String): AssetManifest =
        copy(entries = entries.filterNot { it.id == id })

    /** Merge keeping at most one entry per id; the newer installedMs wins. */
    fun merge(other: AssetManifest): AssetManifest {
        val byId = LinkedHashMap<String, AssetEntry>()
        for (e in entries + other.entries) {
            val prev = byId[e.id]
            if (prev == null || e.installedMs >= prev.installedMs) byId[e.id] = e
        }
        return copy(entries = byId.values.toList())
    }

    fun toText(): String = buildString {
        appendLine(HEADER)
        appendLine("# <id>|<KIND>|<relPath>|<sizeBytes>|<sha256|->|<version>|<installedMs>")
        for (e in entries) {
            append(e.id).append('|')
                .append(e.kind.name).append('|')
                .append(e.relPath).append('|')
                .append(e.sizeBytes).append('|')
                .append(e.sha256 ?: "-").append('|')
                .append(e.version).append('|')
                .append(e.installedMs)
                .append('\n')
        }
    }

    companion object {
        const val HEADER = "SHOSTA-ASSETS 1"

        fun empty() = AssetManifest(emptyList())

        fun load(file: File): AssetManifest = try {
            if (!file.isFile) empty() else parse(file.readText())
        } catch (_: Exception) {
            empty()
        }

        fun save(file: File, manifest: AssetManifest): Boolean = try {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(manifest.toText())
            tmp.renameTo(file)
        } catch (_: Exception) {
            false
        }

        fun parse(text: String): AssetManifest {
            val out = mutableListOf<AssetEntry>()
            for (rawLine in text.lines()) {
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                if (line.startsWith("SHOSTA-ASSETS")) continue
                val parts = line.split('|')
                if (parts.size != 7) continue
                val id = parts[0].trim()
                val kind = runCatching { AssetKind.valueOf(parts[1].trim()) }.getOrNull() ?: continue
                val relPath = parts[2].trim()
                val size = parts[3].trim().toLongOrNull() ?: continue
                val sha = parts[4].trim().takeUnless { it == "-" || it.isEmpty() }
                val version = parts[5].trim().ifEmpty { "1" }
                val installedMs = parts[6].trim().toLongOrNull() ?: 0L
                if (id.isEmpty() || relPath.isEmpty()) continue
                // Never trust a stored path that escapes the root.
                if (!SharedAssets.isSafeRelPath(relPath)) continue
                // ids are [A-Za-z0-9._-] only; anything else is a corrupt line.
                if (!id.all { it.isLetterOrDigit() || it == '.' || it == '_' || it == '-' }) continue
                out += AssetEntry(id, kind, relPath, size, sha, version, installedMs)
            }
            // Dedupe by id, newer wins (a hand-edited manifest must not crash us).
            val byId = LinkedHashMap<String, AssetEntry>()
            for (e in out) {
                val prev = byId[e.id]
                if (prev == null || e.installedMs >= prev.installedMs) byId[e.id] = e
            }
            return AssetManifest(byId.values.toList())
        }
    }
}
