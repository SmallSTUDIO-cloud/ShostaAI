package ai.shosta.app.data.archive

/**
 * Layer D facade (plan 004): durable task/artifact state on top of
 * [TranscriptDb] + [ArtifactLedger].
 *
 * Guarantees callers can rely on:
 *  - every segment's bytes and per-segment SHA-256 are persisted before the
 *    UI learns about them (write-ahead, never after-the-fact);
 *  - cumulative byte counts and running hashes are recomputed from the
 *    ledger and mirrored into the artifacts table on each segment;
 *  - structural checkpoints (\u003c/head\u003e etc.) are recorded as they stream by;
 *  - a summary is NEVER a substitute for the bytes: [loadArtifactContent]
 *    returns the exact artifact text reassembled from its segments.
 */
class ArtifactStore(private val db: TranscriptDb) {

    private data class Active(
        val taskId: Long,
        val artifactId: Long,
        val ledger: ArtifactLedger,
    )

    private val active = mutableMapOf<Long, Active>()

    /** Start a new task + artifact. Returns the artifact id. */
    @Synchronized
    fun begin(goal: String, name: String, kind: String): Long {
        val taskId = db.createTask(goal, kind)
        val artifactId = db.insertArtifact(taskId, name, kind)
        active[artifactId] = Active(taskId, artifactId, ArtifactLedger(name, kind))
        return artifactId
    }

    /**
     * Start a new artifact inside an EXISTING task (plan 004: the conversation
     * chat-task owns its artifacts; no per-artifact tasks are created).
     */
    @Synchronized
    fun beginInTask(taskId: Long, name: String, kind: String): Long {
        val artifactId = db.insertArtifact(taskId, name, kind)
        active[artifactId] = Active(taskId, artifactId, ArtifactLedger(name, kind))
        return artifactId
    }

    /** Append one exact segment; persists bytes + hashes + progress atomically-ish. */
    @Synchronized
    fun appendSegment(artifactId: Long, content: String): ArtifactLedger.Segment {
        val a = active[artifactId] ?: error("no active artifact $artifactId")
        val checkpointCountBefore = a.ledger.checkpoints().size
        val seg = a.ledger.append(content)
        db.insertSegment(artifactId, seg.seq, content, seg.byteCount, seg.sha256Hex)
        db.updateArtifactProgress(artifactId, a.ledger.bytes)
        // Structural checkpoints are detected inside append(); persist any new ones.
        for (cp in a.ledger.checkpoints().drop(checkpointCountBefore)) {
            db.insertCheckpoint(a.taskId, cp.label, cp.byteOffset, cp.afterSegmentSeq, cp.sha256Hex)
        }
        return seg
    }

    /** Record an explicit checkpoint (e.g. caller noticed a section boundary). */
    @Synchronized
    fun checkpoint(artifactId: Long, label: String): ArtifactLedger.Checkpoint {
        val a = active[artifactId] ?: error("no active artifact $artifactId")
        val cp = a.ledger.checkpoint(label)
        db.insertCheckpoint(a.taskId, cp.label, cp.byteOffset, cp.afterSegmentSeq, cp.sha256Hex)
        return cp
    }

    /** Finalize: store exact totals + overall hash. Returns the summary. */
    @Synchronized
    fun finish(artifactId: Long): ArtifactLedger.Summary {
        val a = active.remove(artifactId) ?: error("no active artifact $artifactId")
        val summary = a.ledger.finish()
        db.completeArtifact(artifactId, summary.totalBytes, summary.sha256Hex)
        // Note: the parent task stays open. A conversation can span multiple
        // artifacts; the chat task is sealed by "clear conversation".
        return summary
    }

    /** Exact artifact bytes reassembled from the persisted segments, in order. */
    fun loadArtifactContent(artifactId: Long): String = db.loadArtifactContent(artifactId)

    data class ResumeArtifact(
        val artifactId: Long,
        val name: String,
        val kind: String,
        val bytesTotal: Long,
        /** Running SHA-256 over the exact persisted bytes (Layer D). */
        val sha256Hex: String,
        /** The last [tailChars] characters of the exact persisted content. */
        val tail: String,
    )

    /** Newest still-open artifact with its exact byte tail, or null. */
    fun latestOpenArtifact(tailChars: Int = 600): ResumeArtifact? {
        val open = db.latestOpenArtifact() ?: return null
        val content = db.loadArtifactContent(open.id)
        val tail = content.takeLast(tailChars)
        val sha = if (open.sha256Hex != null) open.sha256Hex else db.artifactRunningSha256(open.id)
        return ResumeArtifact(
            artifactId = open.id,
            name = open.name,
            kind = open.kind,
            bytesTotal = open.bytesTotal,
            sha256Hex = sha,
            tail = tail,
        )
    }

    /**
     * Append exact continuation bytes to an artifact that was left open by an
     * earlier process (or an interrupted generation). Unlike [appendSegment],
     * this path needs no in-memory ledger: seq, per-segment hash and the
     * running byte total are recomputed from the database, so the append is
     * correct even after a cold start.
     */
    @Synchronized
    fun appendBytesToOpenArtifact(artifactId: Long, content: String) {
        val bytes = content.toByteArray(Charsets.UTF_8)
        val seq = db.nextSegmentSeq(artifactId)
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
        db.insertSegment(artifactId, seq, content, bytes.size.toLong(), sha)
        db.updateArtifactProgress(artifactId, db.artifactSegmentBytes(artifactId))
    }

    /** Mark an artifact finished after a resume completes it. */
    fun completeOpenArtifact(artifactId: Long) {
        val content = db.loadArtifactContent(artifactId)
        db.completeArtifact(artifactId, content.toByteArray(Charsets.UTF_8).size.toLong(), db.artifactRunningSha256(artifactId))
    }

    /**
     * Integrity check after a restart (follows the plan's Layer-D rule:
     * exact bytes + hash, never a summary). Reassembles the artifact from
     * its persisted segments, recomputes bytes + SHA-256 and compares them
     * with the values recorded when the artifact was finished.
     */
    fun verifyReassembled(artifactId: Long): Boolean {
        val content = db.loadArtifactContent(artifactId)
        val stored = db.artifactSummary(artifactId) ?: return false
        val ledger = ArtifactLedger("verify-$artifactId", "verify")
        ledger.append(content)
        val s = ledger.finish()
        return s.totalBytes == stored.first && stored.second != null && s.sha256Hex == stored.second
    }
}
