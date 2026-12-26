package ai.shosta.app.ui.markdown

/**
 * Lightweight, mobile-friendly Markdown parser for LLM chat output
 * (Prototype 002, P4).
 *
 * Design goals:
 *  - TOTAL function: any input (including half-generated streaming text)
 *    parses to something renderable; unmatched emphasis delimiters, unclosed
 *    code fences etc. degrade to literal text, never to corruption.
 *  - Unicode-safe: operates on UTF-16 chars; Bengali, Arabic, emoji (incl.
 *    surrogate pairs and ZWJ sequences) and math symbols pass through
 *    untouched. Delimiter matching never uses ASCII-only \b boundaries.
 *  - Streaming-friendly: [StreamingMarkdown] re-parses only the tail of an
 *    append-only document, so a token storm does not re-parse the whole
 *    response (P4/P5 requirement).
 *  - Pure Kotlin (no Android/Compose imports) so it is unit-testable on the
 *    JVM: app/src/test/java/ai/shosta/app/ui/markdown/MarkdownParserTest.kt
 *
 * Supported subset: headings (#..######), bold/italic/bold-italic, inline
 * code, fenced code blocks (``` / ~~~, language tag), unordered and ordered
 * lists (with continuation lines), blockquotes (single level), pipe tables
 * with alignment, horizontal rules, paragraphs, hard line breaks, links
 * ([text](url) and bare http(s) URLs), backslash escapes.
 *
 * Deliberate simplifications (documented, prototype scope): no nested list
 * levels, no setext headings, no link titles/reference links, no tables with
 * escaped pipes.
 */

// ---------------------------------------------------------------------------
// Document model
// ---------------------------------------------------------------------------

sealed interface Inline {
    data class Plain(val text: String) : Inline
    data class Bold(val children: List<Inline>) : Inline
    data class Italic(val children: List<Inline>) : Inline
    data class Code(val text: String) : Inline
    data class Link(val children: List<Inline>, val url: String) : Inline
}

enum class TableAlign { LEFT, CENTER, RIGHT }

sealed interface Block {
    data class Heading(val level: Int, val children: List<Inline>) : Block
    data class Paragraph(val children: List<Inline>) : Block
    data class UnorderedList(val items: List<List<Inline>>) : Block
    data class OrderedList(val start: Int, val items: List<List<Inline>>) : Block
    data class Code(val language: String, val code: String) : Block
    data class Quote(val children: List<Block>) : Block
    data class Table(
        val header: List<List<Inline>>,
        val rows: List<List<List<Inline>>>,
        val aligns: List<TableAlign>,
    ) : Block
    data object HorizontalRule : Block
}

/** Parser output with the source line index where each block starts. */
data class ParseResult(val blocks: List<Block>, val lineStarts: List<Int>)

// ---------------------------------------------------------------------------
// Inline parser (hand-rolled scanner; no regex word boundaries -> Unicode-safe)
// ---------------------------------------------------------------------------

object InlineParser {

    private val ESCAPABLE = "!\"#$%&'()*+,-./:;<=>?@\\]^_`{|}~".toSet() +
        setOf('·', '§', '¶', '¡', '¿', '«', '»', '「', '」')

    fun parse(s: String): List<Inline> {
        val out = mutableListOf<Inline>()
        val buf = StringBuilder()
        var i = 0

        fun flush() {
            if (buf.isNotEmpty()) {
                out += Inline.Plain(buf.toString())
                buf.setLength(0)
            }
        }

        while (i < s.length) {
            val c = s[i]
            when {
                // Backslash escapes: \* \_ \` \[ etc. stay literal.
                // Dollar escapes become U+E000 (private use) which MathText
                // maps back to '$' - the raw '$' would be liable to open a
                // paired-dollar math run and vanish the currency.
                c == '\\' && i + 1 < s.length && s[i + 1] in ESCAPABLE -> {
                    if (s[i + 1] == '$') buf.append('\uE000') else buf.append(s[i + 1])
                    i += 2
                }

                // Code spans: `code`, ``code with ` inside``.
                c == '`' -> {
                    val run = runLengthAt(s, i, '`')
                    val close = findClosingRun(s, i + run, '`', run)
                    if (close != null) {
                        var code = s.substring(i + run, close)
                        // CommonMark: strip one leading+trailing space if both.
                        if (code.length >= 2 && code.first() == ' ' && code.last() == ' ') {
                            code = code.substring(1, code.length - 1)
                        }
                        flush(); out += Inline.Code(code); i = close + run
                    } else {
                        buf.append(c); i++
                    }
                }

                // Emphasis: ***bold-italic***, **bold**, *italic*, __..__, _.._.
                c == '*' || c == '_' -> {
                    val run = runLengthAt(s, i, c)
                    // Underscores inside words are common (snake_case): only
                    // treat as delimiter when not preceded by alphanumerics.
                    val prevOk = c == '*' || i == 0 || !s[i - 1].isLetterOrDigit()
                    val hit = if (prevOk) tryEmphasis(s, i, run, c) else null
                    if (hit != null) {
                        flush(); out += hit.first; i = hit.second
                    } else {
                        buf.append(c); i++
                    }
                }

                // Links: [text](url)
                c == '[' -> {
                    val hit = tryLink(s, i)
                    if (hit != null) {
                        flush(); out += hit.first; i = hit.second
                    } else {
                        buf.append(c); i++
                    }
                }

                // Bare URLs (http:// and https://).
                c == 'h' && (s.startsWith("http://", i) || s.startsWith("https://", i)) -> {
                    val end = scanUrlEnd(s, i)
                    var url = s.substring(i, end)
                    while (url.isNotEmpty() && url.last() in ".,;:!?'\"") url = url.dropLast(1)
                    if (url.endsWith(")") && !url.contains("(")) url = url.dropLast(1)
                    if (url.isNotEmpty()) {
                        flush()
                        out += Inline.Link(listOf(Inline.Plain(url)), url)
                        i += url.length
                    } else {
                        buf.append(c); i++
                    }
                }

                else -> {
                    buf.append(c); i++
                }
            }
        }
        flush()
        return out
    }

    private fun runLengthAt(s: String, i: Int, c: Char): Int {
        var n = 0
        while (i + n < s.length && s[i + n] == c) n++
        return n
    }

    /** First index >= from where a run of >= minRun copies of c starts. */
    private fun findClosingRun(s: String, from: Int, c: Char, minRun: Int = 1): Int? {
        var j = from
        while (j < s.length) {
            if (s[j] == c) {
                val run = runLengthAt(s, j, c)
                if (run >= minRun) return j
                j += run
            } else {
                j++
            }
        }
        return null
    }

    private fun tryEmphasis(s: String, i: Int, run: Int, c: Char): Pair<Inline, Int>? {
        // ***bold italic***
        if (run >= 3) {
            val close = findClosingRun(s, i + 3, c, 3)
            if (close != null) {
                val inner = s.substring(i + 3, close)
                if (inner.isNotBlank() && !inner.startsWith(" ") && !inner.endsWith(" ")) {
                    return Inline.Bold(listOf(Inline.Italic(parse(inner)))) to close + 3
                }
            }
        }
        // **bold**
        if (run >= 2) {
            val close = findClosingRun(s, i + 2, c, 2)
            if (close != null) {
                val inner = s.substring(i + 2, close)
                if (inner.isNotBlank() && !inner.startsWith(" ") && !inner.endsWith(" ")) {
                    return Inline.Bold(parse(inner)) to close + 2
                }
            }
        }
        // *italic*
        val close = findClosingRun(s, i + 1, c, 1)
        if (close != null) {
            val inner = s.substring(i + 1, close)
            if (inner.isNotBlank() && !inner.startsWith(" ") && !inner.endsWith(" ")) {
                return Inline.Italic(parse(inner)) to close + 1
            }
        }
        return null
    }

    private fun tryLink(s: String, i: Int): Pair<Inline.Link, Int>? {
        // Find the matching ']' (one nesting level of '[' allowed).
        var depth = 0
        var j = i
        while (j < s.length) {
            when (s[j]) {
                '[' -> depth++
                ']' -> { depth--; if (depth == 0) break }
            }
            j++
        }
        if (j >= s.length || s[j] != ']') return null
        if (j + 1 >= s.length || s[j + 1] != '(') return null
        val text = s.substring(i + 1, j)
        var k = j + 2
        while (k < s.length && !s[k].isWhitespace() && s[k] != ')') k++
        if (k >= s.length || s[k] != ')') return null
        val url = s.substring(j + 2, k)
        if (url.isEmpty()) return null
        return Inline.Link(parse(text), url) to (k + 1)
    }

    private fun scanUrlEnd(s: String, from: Int): Int {
        var k = from
        while (k < s.length && !s[k].isWhitespace() && s[k] !in "<>\"'") k++
        return k
    }
}

// ---------------------------------------------------------------------------
// Block parser
// ---------------------------------------------------------------------------

object MarkdownParser {

    private val TABLE_SEP_CELL = Regex("^:?-+:?$")

    fun parse(text: String): List<Block> = parseWithSpans(text).blocks

    fun parseWithSpans(text: String): ParseResult {
        // Normalize CRLF so line indices stay stable for the streaming wrapper.
        val lines = text.replace("\r\n", "\n").split('\n')
        val blocks = mutableListOf<Block>()
        val lineStarts = mutableListOf<Int>()
        var i = 0

        while (i < lines.size) {
            val startLine = i
            val raw = lines[i]
            val trimmed = raw.trimStart()
            // Computed once per line (cheap, guards on c0) so the list branch
            // needs no second call and no !! force-unwrap.
            val listMarker = listMarkerOf(trimmed)

            when {
                trimmed.isEmpty() -> i++

                isFence(trimmed) -> {
                    val fenceChar = trimmed[0]
                    val fenceLen = trimmed.takeWhile { it == fenceChar }.length
                    val lang = trimmed.substring(fenceLen).trim()
                    val codeLines = mutableListOf<String>()
                    var j = i + 1
                    while (j < lines.size) {
                        val t = lines[j].trim()
                        if (t.length >= fenceLen && t.all { it == fenceChar }) {
                            j++ // consume the closing fence
                            break
                        }
                        codeLines += lines[j] // preserve indentation verbatim
                        j++
                    }
                    // Unterminated fence (mid-stream) renders as a code block
                    // with everything so far - safe, no corruption.
                    blocks += Block.Code(lang, codeLines.joinToString("\n"))
                    lineStarts += startLine
                    i = j
                }

                isHeading(trimmed) -> {
                    val level = trimmed.takeWhile { it == '#' }.length
                    val content = trimmed.drop(level).trim()
                    blocks += Block.Heading(level.coerceIn(1, 6), InlineParser.parse(content))
                    lineStarts += startLine
                    i++
                }

                isHorizontalRule(trimmed) -> {
                    blocks += Block.HorizontalRule
                    lineStarts += startLine
                    i++
                }

                trimmed.startsWith(">") -> {
                    val inner = StringBuilder()
                    var j = i
                    while (j < lines.size) {
                        val t = lines[j].trimStart()
                        if (t.startsWith(">")) {
                            if (inner.isNotEmpty()) inner.append('\n')
                            inner.append(t.drop(1).trimStart())
                            j++
                        } else {
                            break
                        }
                    }
                    blocks += Block.Quote(parseWithSpans(inner.toString()).blocks)
                    lineStarts += startLine
                    i = j
                }

                listMarker != null -> {
                    val ordered = listMarker.first
                    val startNum = listMarker.second
                    val items = mutableListOf<List<Inline>>()
                    var j = i
                    while (j < lines.size) {
                        val t = lines[j].trimStart()
                        val marker = listMarkerOf(t)
                        if (marker != null && marker.first == ordered) {
                            items += InlineParser.parse(marker.third)
                            j++
                        } else if (t.isNotEmpty() && marker == null && !isBlockStart(t) && items.isNotEmpty()) {
                            // Continuation line -> append to the last item.
                            val last = items.removeAt(items.lastIndex)
                            items += last + Inline.Plain(" " + t.trim())
                            j++
                        } else {
                            break
                        }
                    }
                    blocks += if (ordered) Block.OrderedList(startNum, items)
                              else Block.UnorderedList(items)
                    lineStarts += startLine
                    i = j
                }

                isTableStart(lines, i) -> {
                    val header = splitTableRow(lines[i]).map { InlineParser.parse(it) }
                    val sepCells = splitTableRow(lines[i + 1])
                    val aligns = sepCells.map { cell ->
                        val c = cell.trim()
                        when {
                            c.startsWith(":") && c.endsWith(":") -> TableAlign.CENTER
                            c.endsWith(":") -> TableAlign.RIGHT
                            else -> TableAlign.LEFT
                        }
                    }
                    val rows = mutableListOf<List<List<Inline>>>()
                    var j = i + 2
                    while (j < lines.size && lines[j].trim().isNotEmpty() && lines[j].contains('|')) {
                        rows += splitTableRow(lines[j]).map { InlineParser.parse(it) }
                        j++
                    }
                    blocks += Block.Table(header, rows, aligns)
                    lineStarts += startLine
                    i = j
                }

                else -> {
                    // Paragraph: consume until a blank line or another block start.
                    val para = StringBuilder()
                    var j = i
                    while (j < lines.size) {
                        val t = lines[j].trim()
                        if (t.isEmpty()) break
                        if (j > i && (isBlockStart(lines[j].trimStart()) || isTableStart(lines, j))) break
                        if (para.isNotEmpty()) para.append('\n')
                        para.append(lines[j].trimEnd())
                        j++
                    }
                    blocks += Block.Paragraph(InlineParser.parse(para.toString()))
                    lineStarts += startLine
                    i = j
                }
            }
        }
        return ParseResult(blocks, lineStarts)
    }

    // -- line classifiers --------------------------------------------------

    private fun isFence(t: String): Boolean =
        (t.startsWith("```") || t.startsWith("~~~"))

    private fun isHeading(t: String): Boolean {
        val n = t.takeWhile { it == '#' }.length
        return n in 1..6 && (t.length == n || t[n] == ' ' || t[n] == '\t')
    }

    private fun isHorizontalRule(t: String): Boolean {
        if (t.length < 3) return false
        val c = t[0]
        if (c != '-' && c != '*' && c != '_') return false
        return t.all { it == c || it == ' ' } && t.count { it == c } >= 3
    }

    /**
     * null for non-list lines; else (ordered, startNumberOrZero, contentAfterMarker).
     * The content is taken after the marker PLUS at most one following space.
     */
    private fun listMarkerOf(t: String): Triple<Boolean, Int, String>? {
        if (t.isEmpty()) return null
        val c0 = t[0]
        if (c0 == '-' || c0 == '*' || c0 == '+') {
            // "- item" (require whitespace or end after the marker)
            if (t.length == 1 || t[1] == ' ' || t[1] == '\t') {
                return Triple(false, 0, t.drop(1).trimStart())
            }
            return null
        }
        if (c0.isDigit()) {
            var n = 0
            while (n < t.length && t[n].isDigit() && n < 9) n++
            if (n < t.length && (t[n] == '.' || t[n] == ')') &&
                (n + 1 >= t.length || t[n + 1] == ' ' || t[n + 1] == '\t')) {
                return Triple(true, t.substring(0, n).toInt(), t.drop(n + 1).trimStart())
            }
        }
        return null
    }

    /** True when the line starts a non-paragraph block (used for stopping paragraphs/lists). */
    private fun isBlockStart(t: String): Boolean =
        isFence(t) || isHeading(t) || isHorizontalRule(t) ||
            t.startsWith(">") || listMarkerOf(t) != null

    private fun isTableStart(lines: List<String>, i: Int): Boolean {
        if (i + 1 >= lines.size) return false
        val header = lines[i]
        if (!header.contains('|')) return false
        val sep = lines[i + 1].trim()
        if (!sep.contains('-') || !sep.contains('|') && !sep.startsWith("-")) return false
        val cells = splitTableRow(lines[i + 1])
        if (cells.isEmpty()) return false
        return cells.all { TABLE_SEP_CELL.matches(it.trim()) }
    }

    private fun splitTableRow(line: String): List<String> {
        var t = line.trim()
        if (t.startsWith("|")) t = t.substring(1)
        if (t.length > 1 && t.endsWith("|")) t = t.substring(0, t.length - 1)
        return t.split('|').map { it.trim() }
    }
}

// ---------------------------------------------------------------------------
// Incremental streaming wrapper (P4: "avoid reparsing the entire response on
// every token")
// ---------------------------------------------------------------------------
//
// Chat text is append-only. Every block type in this parser is decided by the
// lines from its own start onward (there are no lookbehind constructs such as
// setext headings), so when new text arrives we can keep all previously
// parsed blocks and re-parse ONLY from the start line of the last block.
// Cost per update is proportional to the current tail block, not the whole
// response. A non-append-only update (text replaced, e.g. an error overwriting
// the bubble) falls back to a full re-parse.
//
class StreamingMarkdown {

    private var source: String = ""
    private var blocks: List<Block> = emptyList()
    private var lineStarts: List<Int> = emptyList()

    val current: List<Block> get() = blocks

    fun update(text: String): List<Block> {
        if (text == source) return blocks

        if (blocks.isEmpty() || !text.startsWith(source)) {
            val r = MarkdownParser.parseWithSpans(text)
            blocks = r.blocks
            lineStarts = r.lineStarts
            source = text
            return blocks
        }

        // Append-only fast path: re-parse the tail from the last block's start.
        val lastStart = lineStarts[blocks.lastIndex]
        val oldLines = source.split('\n').size
        val newLines = text.split('\n')
        if (lastStart >= newLines.size || lastStart >= oldLines) {
            // Defensive: bookkeeping mismatch -> full re-parse.
            val r = MarkdownParser.parseWithSpans(text)
            blocks = r.blocks
            lineStarts = r.lineStarts
            source = text
            return blocks
        }

        val tail = newLines.subList(lastStart, newLines.size).joinToString("\n")
        val r = MarkdownParser.parseWithSpans(tail)
        val kept = blocks.size - 1
        blocks = blocks.subList(0, kept) + r.blocks
        lineStarts = lineStarts.subList(0, kept) + r.lineStarts.map { it + lastStart }
        source = text
        return blocks
    }
}