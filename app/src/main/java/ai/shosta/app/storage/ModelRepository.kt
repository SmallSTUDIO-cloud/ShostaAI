package ai.shosta.app.storage

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.util.Log
import ai.shosta.app.ModelConfig
import java.io.FileInputStream

/**
 * Model registration state persisted across app restarts (and, through the
 * Storage Access Framework, across app *reinstalls* - the model file itself
 * lives in shared storage and is never deleted by the app).
 */
data class RegisteredModel(
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long,
    val verified: Boolean,
)

class ModelRepository(private val context: Context) {

    private val resolver = context.contentResolver
    private val prefs = context.getSharedPreferences("shosta_model", Context.MODE_PRIVATE)

    // ------------------------------------------------------------------
    // Download-folder tree (picked once via ACTION_OPEN_DOCUMENT_TREE)
    // ------------------------------------------------------------------

    fun savedTreeUri(): Uri? {
        val s = prefs.getString(KEY_TREE_URI, null) ?: return null
        val uri = Uri.parse(s)
        return uri.takeIf { hasPersistedPermission(it) }
    }

    fun saveTreeUri(uri: Uri) {
        persistPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        prefs.edit().putString(KEY_TREE_URI, uri.toString()).apply()
    }

    // ------------------------------------------------------------------
    // Registered model
    // ------------------------------------------------------------------

    fun registeredModel(): RegisteredModel? {
        val s = prefs.getString(KEY_MODEL_URI, null) ?: return null
        return RegisteredModel(
            uri = Uri.parse(s),
            displayName = prefs.getString(KEY_MODEL_DISPLAY, ModelConfig.SAVE_FILE_NAME) ?: ModelConfig.SAVE_FILE_NAME,
            sizeBytes = prefs.getLong(KEY_MODEL_SIZE, -1L),
            verified = prefs.getBoolean(KEY_MODEL_VERIFIED, false),
        )
    }

    fun registerModel(uri: Uri, verified: Boolean) {
        prefs.edit()
            .putString(KEY_MODEL_URI, uri.toString())
            .putBoolean(KEY_MODEL_VERIFIED, verified)
            .putLong(KEY_MODEL_SIZE, querySize(uri))
            .putString(KEY_MODEL_DISPLAY, queryDisplayName(uri) ?: ModelConfig.SAVE_FILE_NAME)
            .putBoolean(KEY_PERMISSION_LOST, false)
            .apply()
    }

    fun unregisterModel() {
        prefs.edit()
            .remove(KEY_MODEL_URI)
            .remove(KEY_MODEL_VERIFIED)
            .remove(KEY_MODEL_SIZE)
            .remove(KEY_MODEL_DISPLAY)
            .apply()
    }

    fun persistModelPermission(uri: Uri) {
        if (uri.scheme == "file") return // plain file access - nothing to persist
        persistPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    /** True when a fresh install lost the previously granted folder/file access. */
    fun markPermissionLost() { prefs.edit().putBoolean(KEY_PERMISSION_LOST, true).apply() }
    val permissionLostHint: Boolean get() = prefs.getBoolean(KEY_PERMISSION_LOST, false)

    fun hasPersistedPermission(uri: Uri): Boolean {
        if (uri.scheme == "file") return true // app-managed storage - always readable by us
        // UriPermission's grant flags are not part of the public API; the mere
        // existence of a persisted permission for this URI means takePersistable-
        // UriPermission succeeded earlier, which is what we need to know.
        return resolver.persistedUriPermissions.any { it.uri.toString() == uri.toString() }
    }

    /** Cheap accessibility probe: persisted permission + the file can be opened. */
    fun modelUriStillAccessible(uri: Uri): Boolean {
        if (uri.scheme == "file") {
            return try { java.io.File(uri.path.orEmpty()).let { it.isFile && it.canRead() } } catch (e: Exception) { false }
        }
        if (!hasPersistedPermission(uri)) return false
        return try {
            resolver.openFileDescriptor(uri, "r")?.use { true } ?: false
        } catch (e: Exception) {
            Log.w(TAG, "model uri not accessible", e)
            false
        }
    }

    fun openModelReadPfd(uri: Uri): ParcelFileDescriptor =
        if (uri.scheme == "file") {
            ParcelFileDescriptor.open(
                java.io.File(uri.path.orEmpty()),
                ParcelFileDescriptor.MODE_READ_ONLY,
            )
        } else {
            resolver.openFileDescriptor(uri, "r")
                ?: throw IllegalStateException("cannot open the registered model for reading")
        }

    // ------------------------------------------------------------------
    // Documents inside the chosen tree
    // ------------------------------------------------------------------

    fun findChild(treeUri: Uri, displayName: String): Uri? {
        val treeDocId = DocumentsContract.getTreeDocumentId(treeUri) ?: return null
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeDocId)
        resolver.query(
            childrenUri,
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null, null, null,
        )?.use { c ->
            val idIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            while (c.moveToNext()) {
                if (nameIdx >= 0 && c.getString(nameIdx) == displayName && idIdx >= 0) {
                    val docId = c.getString(idIdx)
                    return DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                }
            }
        }
        return null
    }

    fun createDocument(treeUri: Uri, displayName: String, mime: String = "application/octet-stream"): Uri? {
        val treeDocId = DocumentsContract.getTreeDocumentId(treeUri) ?: return null
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeDocId)
        return DocumentsContract.createDocument(resolver, childrenUri, mime, displayName)
    }

    fun renameDocument(docUri: Uri, newName: String): Boolean = try {
        DocumentsContract.renameDocument(resolver, docUri, newName)
        true
    } catch (e: Exception) {
        Log.w(TAG, "rename failed", e)
        false
    }

    fun deleteDocument(docUri: Uri) {
        try {
            DocumentsContract.deleteDocument(resolver, docUri)
        } catch (e: Exception) {
            Log.w(TAG, "delete failed", e)
        }
    }

    fun openForWrite(docUri: Uri): ParcelFileDescriptor =
        resolver.openFileDescriptor(docUri, "rw")
            ?: throw IllegalStateException("cannot open the partial download for writing")

    // ------------------------------------------------------------------
    // Metadata / integrity
    // ------------------------------------------------------------------

    fun querySize(uri: Uri): Long {
        if (uri.scheme == "file") return try { java.io.File(uri.path.orEmpty()).length() } catch (e: Exception) { -1L }
        return queryColumn(uri, OpenableColumns.SIZE)?.toLongOrNull() ?: -1L
    }

    fun queryDisplayName(uri: Uri): String? {
        if (uri.scheme == "file") return java.io.File(uri.path.orEmpty()).name
        return queryColumn(uri, OpenableColumns.DISPLAY_NAME)
    }

    private fun queryColumn(uri: Uri, column: String): String? = try {
        resolver.query(uri, arrayOf(column), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(column)
                if (idx >= 0 && !c.isNull(idx)) c.getString(idx) else null
            } else null
        }
    } catch (e: Exception) {
        Log.w(TAG, "query failed for $uri", e)
        null
    }

    /**
     * Streams the whole file through SHA-256. Runs on a background thread.
     * ~1.3 GB takes roughly 20-60 s on budget hardware - the UI shows a
     * dedicated "Verifying model" state while this runs.
     */
    fun sha256(uri: Uri): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(1 shl 16)
        if (uri.scheme == "file") {
            java.io.FileInputStream(java.io.File(uri.path.orEmpty())).use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    md.update(buf, 0, n)
                }
            }
            val digest = md.digest()
            val sb = StringBuilder(64)
            for (b in digest) sb.append("%02x".format(b))
            return sb.toString()
        }
        resolver.openFileDescriptor(uri, "r")?.use { pfd ->
            FileInputStream(pfd.fileDescriptor).use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    md.update(buf, 0, n)
                }
            }
        } ?: throw IllegalStateException("cannot open file for verification")
        val digest = md.digest()
        val sb = StringBuilder(64)
        for (b in digest) sb.append("%02x".format(b))
        return sb.toString()
    }

    /**
     * Best-effort free space on the volume that hosts shared storage.
     * File.getUsableSpace() (public, long-valued) is used because
     * StatFs.availableBytesLong is not part of the public SDK.
     */
    fun availableStorageBytes(): Long = try {
        @Suppress("DEPRECATION")
        val shared = Environment.getExternalStorageDirectory()
        shared.usableSpace.coerceAtLeast(0L)
    } catch (e: Exception) {
        -1L
    }

    private fun persistPermission(uri: Uri, flags: Int) {
        try {
            resolver.takePersistableUriPermission(uri, flags)
        } catch (e: SecurityException) {
            // Not all pickers grant persistable permissions; the grant still
            // lives until reboot/uninstall. Surface a hint instead of failing.
            Log.w(TAG, "could not persist permission for $uri", e)
        }
    }

    companion object {
        private const val TAG = "ModelRepository"
        private const val KEY_TREE_URI = "tree_uri"
        private const val KEY_MODEL_URI = "model_uri"
        private const val KEY_MODEL_VERIFIED = "model_verified"
        private const val KEY_MODEL_SIZE = "model_size"
        private const val KEY_MODEL_DISPLAY = "model_display"
        private const val KEY_PERMISSION_LOST = "permission_lost"
    }
}