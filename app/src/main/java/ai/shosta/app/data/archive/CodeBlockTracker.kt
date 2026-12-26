package ai.shosta.app.data.archive

/**
 * Incremental fenced-code-block detector for streamed model output (Layer D,
 * plan 004). Feed raw text chunks; completed blocks are emitted as soon as
 * their closing fence arrives. An unterminated block is surfaced by
 * [finish], so its partial bytes can still be recorded - an interrupted
 * artifact is resumable content, not garbage.
 *
 * Semantics (locked by unit tests):
 *  - opening fence: up to 3 leading spaces, >= 3 backticks, optional info
 *    string (the language) on the same line;
 *  - closing fence: up to 3 leading spaces, >= opening-length backticks,
 *    nothing else on the line;
 *  - block content = the lines between fences joined with '\n'
 *    (no trailing newline);
 *  - fences may split across chunk boundaries (handled via a tail buffer);
 *  - anything before the first fence passes through untracked.
 */
class CodeBlockTracker {

    data class Block(
        val language: String,
        val code: String,
        /** true when the closing fence was seen; false when output ended inside the block. */
        val closed: Boolean,
    )

    private var pendingLine = StringBuilder()
    private var inBlock = false
    private var openFenceLen = 0
    private var language = ""
    private var blockContent = StringBuilder()
    private var lineStart = true

    /** Feed a chunk; returns the blocks that completed within it. */
    fun feed(chunk: String): List<Block> {
        val out = mutableListOf<Block>()
        var i = 0
        while (i < chunk.length) {
            val c = chunk[i]
            if (lineStart) {
                if (c == '\n') {
                    // blank line
                    if (inBlock) appendContent("")
                    pendingLine.setLength(0)
                    i++; continue
                }
                lineStart = false
            }
            if (c == '\n') {
                // End of a line: decide what the line is.
                val line = pendingLine.toString()
                pendingLine.setLength(0)
                lineStart = true
                i++
                if (inBlock) {
                    if (isClosingFence(line, openFenceLen)) {
                        out += Block(language, blockContent.toString(), closed = true)
                        resetBlock()
                    } else {
                        appendContent(line)
                    }
                } else {
                    val open = matchOpeningFence(line)
                    if (open != null) {
                        inBlock = true
                        openFenceLen = open.first
                        language = open.second
                        blockContent = StringBuilder()
                    }
                }
                continue
            }
            pendingLine.append(c)
            i++
        }
        return out
    }

    /** Call exactly once at end of stream. Returns the unterminated block, if any. */
    fun finish(): Block? {
        // The pending line was never terminated by '\n' - evaluate it now.
        if (pendingLine.isNotEmpty()) {
            val line = pendingLine.toString()
            pendingLine.setLength(0)
            if (inBlock) {
                if (isClosingFence(line, openFenceLen)) {
                    val b = Block(language, blockContent.toString(), closed = true)
                    resetBlock()
                    return b
                }
                appendContent(line)
            } else {
                matchOpeningFence(line)?.let { (len, lang) ->
                    return Block(lang, "", closed = false)
                }
            }
        }
        return if (inBlock) Block(language, blockContent.toString(), closed = false) else null
    }

    private fun appendContent(line: String) {
        if (blockContent.isNotEmpty()) blockContent.append('\n')
        blockContent.append(line)
    }

    private fun resetBlock() {
        inBlock = false
        openFenceLen = 0
        language = ""
        blockContent = StringBuilder()
        lineStart = true
    }

    companion object {
        private val OPEN = Regex("""^( {0,3})(`{3,})(.*)$""")

        fun matchOpeningFence(line: String): Pair<Int, String>? {
            val m = OPEN.find(line) ?: return null
            val fence = m.groupValues[2]
            val info = m.groupValues[3].trim()
            // info string must not contain backticks (CommonMark)
            if (info.contains('`')) return null
            return fence.length to info.ifEmpty { "text" }
        }

        fun isClosingFence(line: String, openLen: Int): Boolean {
            // up to 3 leading spaces, then >= openLen backticks, then spaces only.
            // Manual scan (was a per-call Regex compile in the streaming hot path).
            var i = 0
            var leading = 0
            while (i < line.length && line[i] == ' ' && leading < 4) { i++; leading++ }
            if (leading > 3) return false
            var ticks = 0
            while (i < line.length && line[i] == '`') { i++; ticks++ }
            if (ticks < openLen) return false
            while (i < line.length) { if (line[i] != ' ') return false; i++ }
            return true
        }
    }
}
