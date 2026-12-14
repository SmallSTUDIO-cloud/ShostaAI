package ai.shosta.app.data.archive

import java.security.MessageDigest

/**
 * Layer D (plan 004): exact task/artifact ledger.
 *
 * An artifact (for example "index.html of the bakery site") is built as an
 * ordered sequence of segments. This ledger tracks, with **exact byte counts
 * and cryptographic hashes computed over the real bytes**, what has been
 * produced so far:
 *
 *  - per segment: UTF-8 byte count + SHA-256 of that segment's bytes
 *  - cumulative: total bytes + running SHA-256 (digest cloned at checkpoint
 *    positions, so every checkpoint commits to every byte before it)
 *  - structural checkpoints: boundaries that correspond to a complete
 *    syntactic construct (e.g. `</head>` in an HTML artifact). Checkpoints
 *    may start in one segment and end in a later one (the ledger keeps a
 *    small carry window). A checkpoint is navigation, never a substitute
 *    for the bytes.
 *
 * Pure JVM (no Android dependencies) so the whole lifecycle is unit-testable:
 * create -> append segments -> checkpoint -> finish -> verify.
 *
 * Nothing in this class knows about SQL, coroutines or the UI; persistence
 * lives in ArtifactStore.
 */
class ArtifactLedger(
    val name: String,
    val kind: String,
) {
    data class Segment(
        val seq: Int,
        val byteCount: Long,
        val sha256Hex: String,
        /** Cumulative byte offset AFTER this segment. */
        val endOffset: Long,
    )

    data class Checkpoint(
        val label: String,
        /** Exact cumulative bytes of artifact content at the checkpoint (right after the marker). */
        val byteOffset: Long,
        /** Sequence number of the segment during which the checkpoint was reached. */
        val afterSegmentSeq: Int,
        /** Running SHA-256 of every byte before this checkpoint. */
        val sha256Hex: String,
    )

    data class Summary(
        val name: String,
        val kind: String,
        val segmentCount: Int,
        val totalBytes: Long,
        val sha256Hex: String,
    )

    private val digest = MessageDigest.getInstance("SHA-256")
    private var seq = 0
    private var totalBytes = 0L
    private val checkpoints = mutableListOf<Checkpoint>()
    private var finished = false
    private var finishSummary: Summary? = null

    // Carry window of the tail of scanned content; enough to catch a marker
    // that straddles a segment boundary (markers are all short).
    private var scanCarry = ""

    val segmentCount: Int get() = seq
    val bytes: Long get() = totalBytes

    /**
     * Append one exact segment of artifact content. Structural markers
     * (see STRUCTURAL_MARKERS) found inside the content - including markers
     * that started in the previous segment - are recorded as checkpoints,
     * hashing the exact prefix bytes. Returns the segment record.
     */
    @Synchronized
    fun append(content: String): Segment {
        check(!finished) { "artifact already finished" }
        val bytes = content.toByteArray(Charsets.UTF_8)
        val curBase = totalBytes

        // Find marker ends (as absolute byte offsets) within scanCarry+content.
        val window = scanCarry + content
        val windowBase = totalBytes - scanCarry.toByteArray(Charsets.UTF_8).size
        val markerEnds = mutableListOf<Pair<Long, String>>() // (absEndByte, label)
        var from = 0
        while (true) {
            var bestIdx = Int.MAX_VALUE
            var bestLen = 0
            var bestLabel: String? = null
            for ((marker, label) in STRUCTURAL_MARKERS) {
                val idx = window.indexOf(marker, from, ignoreCase = true)
                if (idx >= 0 && idx < bestIdx) {
                    bestIdx = idx
                    bestLen = marker.length
                    bestLabel = label
                }
            }
            if (bestLabel == null) break
            val endChar = bestIdx + bestLen
            val absEnd = windowBase +
                window.substring(0, endChar).toByteArray(Charsets.UTF_8).size
            if (absEnd > curBase) markerEnds += absEnd to bestLabel
            from = endChar
        }

        // Feed the running digest in slices, cloning at each marker end.
        val segDigest = MessageDigest.getInstance("SHA-256")
        var feedFrom = 0
        for ((absEnd, label) in markerEnds.sortedBy { it.first }) {
            val endInCur = (absEnd - curBase).toInt().coerceIn(0, bytes.size)
            if (endInCur > feedFrom) {
                digest.update(bytes, feedFrom, endInCur - feedFrom)
                feedFrom = endInCur
            }
            checkpoints += Checkpoint(
                label = label,
                byteOffset = absEnd,
                afterSegmentSeq = seq + 1,
                sha256Hex = (digest.clone() as MessageDigest).digest().hex(),
            )
        }
        if (feedFrom < bytes.size) digest.update(bytes, feedFrom, bytes.size - feedFrom)

        segDigest.update(bytes)
        seq += 1
        totalBytes += bytes.size
        scanCarry = window.takeLast(CARRY_CHARS)
        return Segment(seq = seq, byteCount = bytes.size.toLong(), sha256Hex = segDigest.digest().hex(), endOffset = totalBytes)
    }

    /** Record an explicit checkpoint at the current position. */
    @Synchronized
    fun checkpoint(label: String): Checkpoint {
        check(!finished) { "artifact already finished" }
        return Checkpoint(
            label = label,
            byteOffset = totalBytes,
            afterSegmentSeq = seq,
            sha256Hex = (digest.clone() as MessageDigest).digest().hex(),
        ).also { checkpoints += it }
    }

    /** All checkpoints recorded so far (read-only view), in byte order. */
    @Synchronized
    fun checkpoints(): List<Checkpoint> = checkpoints.toList()

    /** Finalize the artifact. Idempotent. Returns the summary. */
    @Synchronized
    fun finish(): Summary {
        finishSummary?.let { return it }
        finished = true
        return Summary(
            name = name,
            kind = kind,
            segmentCount = seq,
            totalBytes = totalBytes,
            sha256Hex = digest.digest().hex(),
        ).also { finishSummary = it }
    }

    companion object {
        private const val CARRY_CHARS = 31

        private val STRUCTURAL_MARKERS: List<Pair<String, String>> = listOf(
            "</head>" to "html:/head",
            "</style>" to "html:/style",
            "</script>" to "html:/script",
            "</header>" to "html:/header",
            "</main>" to "html:/main",
            "</footer>" to "html:/footer",
            "</body>" to "html:/body",
            "</html>" to "html:/html",
        )

        fun sha256HexOf(content: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(content.toByteArray(Charsets.UTF_8))
                .hex()

        private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }
    }
}
