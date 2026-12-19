package ai.shosta.app.data.archive

/**
 * Plan 004 phase 4: trim a model's "continuation" output down to the exact
 * artifact bytes. Models frequently re-emit an opening fence (```lang) and
 * terminate with a closing fence even when instructed to output only the
 * continuation. The rules are mechanical so they can be unit-tested:
 *
 *  1. a leading opening-fence line (``` plus optional language, up to 3
 *     leading spaces) is dropped;
 *  2. everything from the first closing-fence line onward is cut;
 *  3. leading/trailing blank lines are kept exactly as produced; the caller
 *     archives the result byte-for-byte.
 */
object ArtifactContinuation {

    private val OPEN_LINE = Regex("^ {0,3}```[A-Za-z0-9_+-]*[ ]*\\n")
    private val CLOSE_LINE = Regex("\\n {0,3}```[ ]*(\\n|$)")

    fun strip(raw: String): String {
        var t = raw
        OPEN_LINE.find(t)?.let { m -> t = t.substring(m.range.last + 1) }
        CLOSE_LINE.find(t)?.let { m -> t = t.substring(0, m.range.first) }
        return t
    }

    /**
     * Drop the largest leading run of [continuation] that is ALSO the suffix
     * of [anchorTail] (the exact bytes already persisted). Models routinely
     * re-emit the cut-off tail before resuming; appending those bytes verbatim
     * duplicates content in the artifact. Purely byte-based: the result never
     * contains bytes different from the model's output, it only drops a prefix.
     *
     * Returns [continuation] unchanged when there is no overlap. A continuation
     * that is nothing but a re-emitted tail collapses to "" (nothing to add).
     */
    fun stripOverlap(continuation: String, anchorTail: String, maxOverlap: Int = 600): String {
        if (continuation.isEmpty() || anchorTail.isEmpty()) return continuation
        val max = minOf(minOf(maxOverlap, anchorTail.length), continuation.length)
        for (l in max downTo 1) {
            if (anchorTail.endsWith(continuation.substring(0, l))) {
                return continuation.substring(l)
            }
        }
        return continuation
    }
}
