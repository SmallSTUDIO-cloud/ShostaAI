package ai.shosta.app.data.archive

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Layer A (plan 004): durable transcript archive.
 *
 * The archive is the source of truth for "what was said" — the native KV
 * cache is a disposable accelerator, this table is not disposable. Every
 * user message is written the moment it is accepted; the assistant's
 * streaming message row is rewritten on every UI publish tick; the final
 * text is marked `finalized = 1` when the turn ends (or errors). Nothing is
 * ever deleted: "clear conversation" seals the live rows (`sealed_ms` set)
 * and starts a fresh, empty live view; the sealed rows remain in the file.
 *
 * Storage is raw SQLite (android.database.sqlite) on purpose: zero new
 * dependencies, works fully offline, and the schema is small enough to
 * verify by reading. DataStore is deliberately NOT used (it is not built
 * for growing per-message text blobs).
 */
class TranscriptDb private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(SCHEMA_MESSAGES)
        db.execSQL(SCHEMA_TASKS)
        db.execSQL(SCHEMA_ARTIFACTS)
        db.execSQL(SCHEMA_SEGMENTS)
        db.execSQL(SCHEMA_CHECKPOINTS)
        db.execSQL(SCHEMA_TASK_STATE)
        // Indexes are created in openAndReady() (single source of truth,
        // defensive for pre-existing installs).
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Never destructive: archive bytes are the product's memory.
        // schema evolution happens by CREATE TABLE IF NOT EXISTS in
        // openAndReady(); real migrations get added defensively there.
    }

    /** Chained to open helper after every getWritableDatabase(). */
    private fun openAndReady(): SQLiteDatabase {
        val db = writableDatabase
        // WAL: concurrent readers (diagnostics) while streaming rewrites the
        // assistant row on every publish tick; synchronous=NORMAL keeps the
        // commit cost low without sacrificing crash safety of the archive.
        runCatching { db.enableWriteAheadLogging() }
        // Defensive "create missing" on every open: cheap (no-op when all
        // tables exist) and keeps old installs safe across schema evolution.
        db.execSQL(SCHEMA_MESSAGES.replace("CREATE TABLE", "CREATE TABLE IF NOT EXISTS"))
        db.execSQL(SCHEMA_TASKS.replace("CREATE TABLE", "CREATE TABLE IF NOT EXISTS"))
        db.execSQL(SCHEMA_ARTIFACTS.replace("CREATE TABLE", "CREATE TABLE IF NOT EXISTS"))
        db.execSQL(SCHEMA_SEGMENTS.replace("CREATE TABLE", "CREATE TABLE IF NOT EXISTS"))
        db.execSQL(SCHEMA_CHECKPOINTS.replace("CREATE TABLE", "CREATE TABLE IF NOT EXISTS"))
        db.execSQL(SCHEMA_TASK_STATE.replace("CREATE TABLE", "CREATE TABLE IF NOT EXISTS"))
        // Indexes need the same defensive treatment: installs that predate the
        // index definitions would never gain them otherwise (onCreate is only
        // called for brand-new databases).
        db.execSQL(INDEX_MESSAGES_LIVE)
        db.execSQL(INDEX_SEGMENTS_ARTIFACT)
        return db
    }

    // ------------------------------------------------------------------
    // Layer A — transcript
    // ------------------------------------------------------------------

    data class StoredMessage(
        val id: Long,
        val role: String,
        val text: String,
        val createdMs: Long,
        val finalized: Boolean,
    )

    @Synchronized
    fun insertMessage(role: String, text: String, finalized: Boolean): Long {
        val v = ContentValues().apply {
            put("role", role)
            put("text", text)
            put("created_ms", System.currentTimeMillis())
            put("finalized", if (finalized) 1 else 0)
            putNull("sealed_ms")
        }
        return openAndReady().insert("transcript_messages", null, v)
    }

    @Synchronized
    fun updateMessageText(id: Long, text: String) {
        val v = ContentValues().apply { put("text", text) }
        openAndReady().update("transcript_messages", v, "id = ?", arrayOf(id.toString()))
    }

    @Synchronized
    fun finalizeMessage(id: Long, text: String) {
        val v = ContentValues().apply {
            put("text", text)
            put("finalized", 1)
        }
        openAndReady().update("transcript_messages", v, "id = ?", arrayOf(id.toString()))
    }

    /** Live (unsealed) messages of the current session, id order. */
    @Synchronized
    fun loadLiveMessages(): List<StoredMessage> {
        val cur = openAndReady().query(
            "transcript_messages",
            arrayOf("id", "role", "text", "created_ms", "finalized"),
            "sealed_ms IS NULL",
            null, null, null, "id ASC",
        )
        val out = mutableListOf<StoredMessage>()
        cur.use {
            while (it.moveToNext()) {
                out += StoredMessage(
                    id = it.getLong(0),
                    role = it.getString(1),
                    text = it.getString(2),
                    createdMs = it.getLong(3),
                    finalized = it.getInt(4) != 0,
                )
            }
        }
        return out
    }

    /** Finalize any rows still marked streaming (crash between publishes).
     *  Returns how many were recovered. Nothing is deleted. */
    @Synchronized
    fun sealInterruptedStreams(): Int {
        val v = ContentValues().apply { put("finalized", 1) }
        return openAndReady().update(
            "transcript_messages", v,
            "finalized = 0 AND sealed_ms IS NULL", null,
        )
    }

    /** Seal the current live session: keeps every byte, hides it from restore. */
    @Synchronized
    fun sealLiveSession(): Int {
        val v = ContentValues().apply { put("sealed_ms", System.currentTimeMillis()) }
        return openAndReady().update(
            "transcript_messages", v, "sealed_ms IS NULL", null,
        )
    }

    /**
     * Move the most recent SEALED session back into the live view by
     * clearing its seal flag (an UPDATE, never a copy/delete: every byte
     * of the archived conversation survives). Returns how many messages
     * were restored (0 = nothing to restore). Used by the Settings
     * "Restore previous chat" action: sealing happens implicitly when a
     * chat is cleared, and until this existed the sealed history was
     * retained on disk but unreachable from the UI - which reads as
     * "history lost".
     *
     * Move semantics are deliberate: an earlier copy-based implementation
     * duplicated the session on every tap. Peeling sessions off the sealed
     * stack keeps the action idempotent - each tap surfaces the next older
     * closed chat instead of cloning the same one.
     */
    @Synchronized
    fun restoreLatestSealedSession(): Int {
        val db = openAndReady()
        val latestSealed = db.rawQuery(
            "SELECT MAX(sealed_ms) FROM transcript_messages WHERE sealed_ms IS NOT NULL",
            null,
        ).use { cur -> if (cur.moveToFirst() && !cur.isNull(0)) cur.getLong(0) else -1L }
        if (latestSealed <= 0) return 0
        val v = ContentValues().apply { putNull("sealed_ms") }
        return db.update(
            "transcript_messages", v,
            "sealed_ms = ?", arrayOf(latestSealed.toString()),
        )
    }

    // ------------------------------------------------------------------
    // History drawer support: sealed sessions grouped by their seal time.
    // Each "clear chat" seals the live rows under one sealed_ms value, so a
    // sealed_ms batch IS one past session. Restoring unseals the batch
    // (never copies, never deletes).
    // ------------------------------------------------------------------

    data class SealedSession(
        val sealedMs: Long,
        val startedMs: Long,
        val messageCount: Int,
        val title: String,
    )

    @Synchronized
    fun listSealedSessions(limit: Int = 50): List<SealedSession> {
        val db = openAndReady()
        val out = mutableListOf<SealedSession>()
        val cur = db.rawQuery(
            """
            SELECT s.sealed_ms, MIN(s.created_ms), COUNT(*),
                   (SELECT t.text FROM transcript_messages t
                    WHERE t.sealed_ms = s.sealed_ms
                    ORDER BY (t.role = 'USER') DESC, t.id ASC
                    LIMIT 1)
            FROM transcript_messages s
            WHERE s.sealed_ms IS NOT NULL
            GROUP BY s.sealed_ms
            ORDER BY s.sealed_ms DESC
            LIMIT ?
            """.trimIndent(),
            arrayOf(limit.toString()),
        )
        cur.use { while (it.moveToNext()) {
            val title = it.getString(3)?.replace('\n', ' ')?.trim()
            out += SealedSession(
                sealedMs = it.getLong(0),
                startedMs = it.getLong(1),
                messageCount = it.getInt(2),
                title = if (title.isNullOrBlank()) "Chat" else title.take(90),
            )
        } }
        return out
    }

    /**
     * Seal whatever is live right now (no-op when the view is empty), then
     * unseal the chosen historical batch. Returns how many messages were
     * moved back into the live view (0 = sealed id not found or empty).
     *
     * The live seal is applied only AFTER the target batch is known to
     * exist, and seal+unseal run in one transaction: a switch to a missing
     * or already-restored batch must never sweep the current chat into the
     * archive (previously the live view vanished while the UI reported
     * "That archived chat is empty."). The fresh seal timestamp is kept
     * strictly ahead of the target's so the unseal can never pick up the
     * freshly sealed rows.
     */
    @Synchronized
    fun switchToSealedSession(sealedMs: Long): Int {
        val db = openAndReady()
        val exists = db.rawQuery(
            "SELECT COUNT(*) FROM transcript_messages WHERE sealed_ms = ?",
            arrayOf(sealedMs.toString()),
        ).use { cur -> if (cur.moveToFirst()) cur.getInt(0) else 0 }
        if (exists <= 0) return 0
        // Pick a seal timestamp no existing batch uses, so the freshly sealed
        // rows never merge into an unrelated archived session. Fresh seal is
        // always strictly ahead of the target's, so the unseal below can never
        // pick the freshly sealed rows up either.
        var now = System.currentTimeMillis()
        if (now <= sealedMs) now = sealedMs + 1
        while (true) {
            val clash = db.rawQuery(
                "SELECT COUNT(*) FROM transcript_messages WHERE sealed_ms = ?",
                arrayOf(now.toString()),
            ).use { cur -> if (cur.moveToFirst()) cur.getInt(0) else 0 }
            if (clash == 0) break
            now += 1
        }
        db.beginTransaction()
        try {
            val sealNow = ContentValues().apply { put("sealed_ms", now) }
            db.update("transcript_messages", sealNow, "sealed_ms IS NULL", null)
            val unseal = ContentValues().apply { putNull("sealed_ms") }
            val moved = db.update(
                "transcript_messages", unseal,
                "sealed_ms = ?", arrayOf(sealedMs.toString()),
            )
            if (moved > 0) db.setTransactionSuccessful()
            return moved
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    fun countsForReport(): Pair<Int, Int> {
        fun count(where: String?): Int {
            val cur = openAndReady().rawQuery(
                "SELECT COUNT(*) FROM transcript_messages" + (where?.let { " WHERE $it" } ?: ""),
                null,
            )
            cur.use { it.moveToFirst(); return it.getInt(0) }
        }
        return count("sealed_ms IS NULL") to count("sealed_ms IS NOT NULL")
    }

    // ------------------------------------------------------------------
    // Layer D — tasks / artifacts / segments / checkpoints / state
    // ------------------------------------------------------------------

    @Synchronized
    fun createTask(goal: String, kind: String): Long {
        val now = System.currentTimeMillis()
        val v = ContentValues().apply {
            put("goal", goal)
            put("kind", kind)
            put("status", "active")
            put("created_ms", now)
            put("updated_ms", now)
        }
        return openAndReady().insert("tasks", null, v)
    }

    @Synchronized
    fun insertArtifact(taskId: Long, name: String, kind: String): Long {
        val now = System.currentTimeMillis()
        val v = ContentValues().apply {
            put("task_id", taskId)
            put("name", name)
            put("kind", kind)
            put("bytes_total", 0L)
            putNull("sha256_hex")
            put("status", "streaming")
            put("created_ms", now)
            put("updated_ms", now)
        }
        return openAndReady().insert("artifacts", null, v)
    }

    @Synchronized
    fun insertSegment(artifactId: Long, seq: Int, content: String, byteCount: Long, sha256Hex: String) {
        val v = ContentValues().apply {
            put("artifact_id", artifactId)
            put("seq", seq)
            put("content", content)
            put("byte_count", byteCount)
            put("sha256_hex", sha256Hex)
            put("created_ms", System.currentTimeMillis())
        }
        openAndReady().insert("artifact_segments", null, v)
    }

    @Synchronized
    fun updateArtifactProgress(artifactId: Long, bytesTotal: Long) {
        val v = ContentValues().apply {
            put("bytes_total", bytesTotal)
            put("updated_ms", System.currentTimeMillis())
        }
        openAndReady().update("artifacts", v, "id = ?", arrayOf(artifactId.toString()))
    }

    @Synchronized
    fun completeArtifact(artifactId: Long, bytesTotal: Long, sha256Hex: String) {
        val v = ContentValues().apply {
            put("bytes_total", bytesTotal)
            put("sha256_hex", sha256Hex)
            put("status", "complete")
            put("updated_ms", System.currentTimeMillis())
        }
        openAndReady().update("artifacts", v, "id = ?", arrayOf(artifactId.toString()))
    }

    @Synchronized
    fun insertCheckpoint(taskId: Long, label: String, byteOffset: Long, afterSegmentSeq: Int, sha256Hex: String) {
        val v = ContentValues().apply {
            put("task_id", taskId)
            put("label", label)
            put("byte_offset", byteOffset)
            put("after_segment_seq", afterSegmentSeq)
            put("sha256_hex", sha256Hex)
            put("created_ms", System.currentTimeMillis())
        }
        openAndReady().insert("task_checkpoints", null, v)
    }

    @Synchronized
    fun upsertTaskState(taskId: Long, json: String) {
        val v = ContentValues().apply {
            put("task_id", taskId)
            put("json", json)
            put("updated_ms", System.currentTimeMillis())
        }
        openAndReady().insertWithOnConflict(
            "task_state", null, v, SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    @Synchronized
    fun loadTaskState(taskId: Long): String? {
        val cur = openAndReady().query(
            "task_state", arrayOf("json"), "task_id = ?", arrayOf(taskId.toString()),
            null, null, null,
        )
        cur.use { return if (it.moveToFirst()) it.getString(0) else null }
    }

    @Synchronized
    fun updateTaskStatus(taskId: Long, status: String) {
        val v = ContentValues().apply {
            put("status", status)
            put("updated_ms", System.currentTimeMillis())
        }
        openAndReady().update("tasks", v, "id = ?", arrayOf(taskId.toString()))
    }

    /** Id of the newest active task of [kind], or null. */
    @Synchronized
    fun findActiveTask(kind: String): Long? {
        val cur = openAndReady().query(
            "tasks", arrayOf("id"),
            "kind = ? AND status = 'active'", arrayOf(kind),
            null, null, "id DESC", "1",
        )
        cur.use { return if (it.moveToFirst()) it.getLong(0) else null }
    }

    /** Seal active tasks of [kind] (used by "clear conversation"). */
    @Synchronized
    fun sealActiveTasks(kind: String, status: String = "sealed"): Int {
        val v = ContentValues().apply {
            put("status", status)
            put("updated_ms", System.currentTimeMillis())
        }
        return openAndReady().update(
            "tasks", v, "kind = ? AND status = 'active'", arrayOf(kind),
        )
    }

    /** Newest artifact still marked streaming, or null. */
    @Synchronized
    fun latestOpenArtifact(): OpenArtifact? {
        val cur = openAndReady().query(
            "artifacts",
            arrayOf("id", "name", "kind", "bytes_total", "sha256_hex"),
            "status = 'streaming'", null, null, null, "id DESC", "1",
        )
        cur.use {
            if (!it.moveToFirst()) return null
            return OpenArtifact(
                id = it.getLong(0),
                name = it.getString(1),
                kind = it.getString(2),
                bytesTotal = it.getLong(3),
                sha256Hex = if (it.isNull(4)) null else it.getString(4),
            )
        }
    }

    data class OpenArtifact(
        val id: Long,
        val name: String,
        val kind: String,
        val bytesTotal: Long,
        val sha256Hex: String?,
    )

    /** Running hash of every persisted segment of [artifactId] (Layer-D verify). */
    @Synchronized
    fun artifactRunningSha256(artifactId: Long): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val cur = openAndReady().query(
            "artifact_segments", arrayOf("content"),
            "artifact_id = ?", arrayOf(artifactId.toString()),
            null, null, "seq ASC",
        )
        cur.use {
            while (it.moveToNext()) {
                digest.update(it.getString(0).toByteArray(Charsets.UTF_8))
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Next segment seq for [artifactId] (0 when empty). */
    @Synchronized
    fun nextSegmentSeq(artifactId: Long): Int {
        val cur = openAndReady().query(
            "artifact_segments", arrayOf("MAX(seq)"),
            "artifact_id = ?", arrayOf(artifactId.toString()),
            null, null, null,
        )
        cur.use {
            return if (it.moveToFirst() && !it.isNull(0)) it.getInt(0) + 1 else 0
        }
    }

    /** Sum of segment bytes for [artifactId]. */
    @Synchronized
    fun artifactSegmentBytes(artifactId: Long): Long {
        val cur = openAndReady().query(
            "artifact_segments", arrayOf("COALESCE(SUM(byte_count), 0)"),
            "artifact_id = ?", arrayOf(artifactId.toString()),
            null, null, null,
        )
        cur.use {
            return if (it.moveToFirst()) it.getLong(0) else 0L
        }
    }

    /** Stored (bytes_total, sha256_hex) of a finished artifact. */
    @Synchronized
    fun artifactSummary(artifactId: Long): Pair<Long, String?>? {
        val cur = openAndReady().query(
            "artifacts", arrayOf("bytes_total", "sha256_hex"),
            "id = ?", arrayOf(artifactId.toString()), null, null, null,
        )
        cur.use {
            if (!it.moveToFirst()) return null
            return it.getLong(0) to (if (it.isNull(1)) null else it.getString(1))
        }
    }

    /** Raw artifact bytes in order — used by the Phase-4 resume path. */
    @Synchronized
    fun loadArtifactContent(artifactId: Long): String {
        val cur = openAndReady().query(
            "artifact_segments", arrayOf("content"),
            "artifact_id = ?", arrayOf(artifactId.toString()),
            null, null, "seq ASC",
        )
        val sb = StringBuilder()
        cur.use { while (it.moveToNext()) sb.append(it.getString(0)) }
        return sb.toString()
    }

    companion object {
        private const val DB_NAME = "shosta_archive.db"
        private const val DB_VERSION = 1

        @Volatile private var instance: TranscriptDb? = null

        fun get(context: Context): TranscriptDb =
            instance ?: synchronized(this) {
                instance ?: TranscriptDb(context.applicationContext).also { instance = it }
            }

        private const val SCHEMA_MESSAGES = """
            CREATE TABLE transcript_messages(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                role TEXT NOT NULL,
                text TEXT NOT NULL,
                created_ms INTEGER NOT NULL,
                finalized INTEGER NOT NULL DEFAULT 0,
                sealed_ms INTEGER
            )"""
        private const val SCHEMA_TASKS = """
            CREATE TABLE tasks(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                goal TEXT NOT NULL,
                kind TEXT NOT NULL,
                status TEXT NOT NULL,
                created_ms INTEGER NOT NULL,
                updated_ms INTEGER NOT NULL
            )"""
        private const val SCHEMA_ARTIFACTS = """
            CREATE TABLE artifacts(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                task_id INTEGER NOT NULL,
                name TEXT NOT NULL,
                kind TEXT NOT NULL,
                bytes_total INTEGER NOT NULL DEFAULT 0,
                sha256_hex TEXT,
                status TEXT NOT NULL,
                created_ms INTEGER NOT NULL,
                updated_ms INTEGER NOT NULL,
                FOREIGN KEY(task_id) REFERENCES tasks(id)
            )"""
        private const val SCHEMA_SEGMENTS = """
            CREATE TABLE artifact_segments(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                artifact_id INTEGER NOT NULL,
                seq INTEGER NOT NULL,
                content TEXT NOT NULL,
                byte_count INTEGER NOT NULL,
                sha256_hex TEXT NOT NULL,
                created_ms INTEGER NOT NULL,
                FOREIGN KEY(artifact_id) REFERENCES artifacts(id)
            )"""
        private const val SCHEMA_CHECKPOINTS = """
            CREATE TABLE task_checkpoints(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                task_id INTEGER NOT NULL,
                label TEXT NOT NULL,
                byte_offset INTEGER NOT NULL,
                after_segment_seq INTEGER NOT NULL,
                sha256_hex TEXT NOT NULL,
                created_ms INTEGER NOT NULL,
                FOREIGN KEY(task_id) REFERENCES tasks(id)
            )"""
        private const val SCHEMA_TASK_STATE = """
            CREATE TABLE task_state(
                task_id INTEGER PRIMARY KEY,
                json TEXT NOT NULL,
                updated_ms INTEGER NOT NULL,
                FOREIGN KEY(task_id) REFERENCES tasks(id)
            )"""
        private const val INDEX_MESSAGES_LIVE =
            "CREATE INDEX IF NOT EXISTS idx_messages_live ON transcript_messages(sealed_ms, id)"
        private const val INDEX_SEGMENTS_ARTIFACT =
            "CREATE INDEX IF NOT EXISTS idx_segments_artifact ON artifact_segments(artifact_id, seq)"
    }
}
