package ai.shosta.app.ui.markdown

import ai.shosta.app.ui.CopyIconButton
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.ClickableText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp

/**
 * Renders [MarkdownParser] output as Jetpack Compose UI (Prototype 002, P4).
 *
 * Parsing is incremental: [StreamingMarkdown] is remembered per message id and
 * only the tail of an append-only stream is re-parsed when new tokens land,
 * so a 10 Hz token storm never reparses the whole response.
 *
 * The streaming cursor ("▌") is appended here at RENDER time only - the
 * underlying ChatMessage.text never contains it, so saved/exported/history
 * content is always cursor-free.
 */
private const val CURSOR = "\u258C"
private const val URL_TAG = "shosta-url"

@Composable
fun MarkdownContent(
    messageId: Long,
    text: String,
    streaming: Boolean,
    contentColor: Color,
    modifier: Modifier = Modifier,
) {
    val streamer = remember(messageId) { StreamingMarkdown() }
    val blocks = remember(messageId, text, streaming) {
        val parsed = streamer.update(text)
        if (streaming && parsed.isNotEmpty()) withCursor(parsed) else parsed
    }

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        // Selection strategy: contiguous prose blocks share ONE
        // SelectionContainer (select across paragraphs); every code block is
        // standalone - its header row (copy button) lives OUTSIDE any
        // selection container so taps reach it even while a selection is
        // active, and only the code text itself is selectable.
        var proseRun = mutableListOf<Block>()
        @Composable
        fun flushProseRun() {
            if (proseRun.isEmpty()) return
            val run = proseRun
            proseRun = mutableListOf()
            SelectionContainer {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    run.forEach { MarkdownBlock(it, contentColor) }
                }
            }
        }
        for (block in blocks) {
            if (block is Block.Code) {
                flushProseRun()
                CodeBlockView(block)
            } else {
                proseRun += block
            }
        }
        flushProseRun()
    }
}

/** Render-time cursor appended to the last text-bearing block. */
private fun withCursor(blocks: List<Block>): List<Block> {
    val out = blocks.toMutableList()
    val last = out[out.lastIndex]
    out[out.lastIndex] = when (last) {
        is Block.Paragraph -> last.copy(children = last.children + Inline.Plain(CURSOR))
        is Block.Heading -> last.copy(children = last.children + Inline.Plain(CURSOR))
        is Block.Code -> last.copy(code = last.code + CURSOR)
        is Block.UnorderedList -> {
            val items = last.items.toMutableList()
            val li = items[items.lastIndex].toMutableList()
            li += Inline.Plain(CURSOR)
            items[items.lastIndex] = li
            last.copy(items = items)
        }
        is Block.OrderedList -> {
            val items = last.items.toMutableList()
            val li = items[items.lastIndex].toMutableList()
            li += Inline.Plain(CURSOR)
            items[items.lastIndex] = li
            last.copy(items = items)
        }
        else -> last // Quote/Table/HR: cursor renders on its own line below.
    }
    return if (last is Block.Quote || last is Block.Table || last is Block.HorizontalRule) {
        out + Block.Paragraph(listOf(Inline.Plain(CURSOR)))
    } else {
        out
    }
}

@Composable
private fun MarkdownBlock(block: Block, color: Color) {
    val bodyStyle = MaterialTheme.typography.bodyLarge
    when (block) {
        is Block.Paragraph ->
            MarkdownInlineText(block.children, color, bodyStyle)

        is Block.Heading -> {
            val style = when (block.level) {
                1 -> MaterialTheme.typography.headlineSmall
                2 -> MaterialTheme.typography.titleLarge
                3 -> MaterialTheme.typography.titleMedium
                4 -> MaterialTheme.typography.titleSmall
                else -> bodyStyle
            }
            MarkdownInlineText(
                block.children,
                color,
                style.merge(TextStyle(fontWeight = FontWeight.Bold)),
                modifier = Modifier.padding(top = 2.dp, bottom = 2.dp),
            )
        }

        is Block.UnorderedList -> Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            block.items.forEach { item ->
                ListRow("•", item, color, bodyStyle)
            }
        }

        is Block.OrderedList -> Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            block.items.forEachIndexed { idx, item ->
                ListRow("${block.start + idx}.", item, color, bodyStyle)
            }
        }

        is Block.Code -> CodeBlockView(block)

        is Block.Quote -> Row(Modifier.fillMaxWidth()) {
            Box(
                Modifier
                    .width(3.dp)
                    .height(IntrinsicSize.Min)
                    .background(color.copy(alpha = 0.35f), RoundedCornerShape(2.dp))
            )
            Column(Modifier.padding(start = 10.dp)) {
                block.children.forEach { MarkdownBlock(it, color) }
            }
        }

        is Block.Table -> TableBlockView(block, color)

        Block.HorizontalRule -> Box(
            Modifier
                .fillMaxWidth()
                .padding(vertical = 6.dp)
                .height(1.dp)
                .background(color.copy(alpha = 0.25f))
        )
    }
}

@Composable
private fun ListRow(marker: String, inlines: List<Inline>, color: Color, style: TextStyle) {
    Row(Modifier.fillMaxWidth()) {
        Text(
            marker,
            style = style,
            color = color,
            modifier = Modifier.width(22.dp),
        )
        MarkdownInlineText(inlines, color, style, Modifier.weight(1f))
    }
}

@Composable
private fun CodeBlockView(block: Block.Code) {
    // Code cards use surface/onSurface colors (fixed contrast in both themes)
    // instead of inheriting the bubble's content color.
    val onSurface = MaterialTheme.colorScheme.onSurface
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            // Header row: language tag + copy button. The copy lambda strips a
            // trailing render-time cursor (appended only while streaming).
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (block.language.isNotEmpty()) {
                    Text(
                        block.language,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    Spacer(Modifier.weight(1f))
                }
                CopyIconButton(
                    copyText = { block.code.removeSuffix(CURSOR) },
                    contentDescription = "Copy code block",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    showLabel = true,
                )
            }
            Spacer(Modifier.height(4.dp))
            val codeScheme = MaterialTheme.colorScheme
            val highlighted = remember(block.code, block.language, codeScheme) {
                highlightedCode(
                    block.code,
                    block.language,
                    codeScheme.primary,
                    codeScheme.tertiary,
                    codeScheme.secondary,
                    codeScheme.onSurfaceVariant,
                )
            }
            SelectionContainer {
                Text(
                    text = highlighted,
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodyMedium,
                    color = onSurface,
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                )
            }
        }
    }
}

@Composable
private fun TableBlockView(block: Block.Table, color: Color) {
    val colCount = maxOf(
        block.header.size,
        block.aligns.size,
        block.rows.maxOfOrNull { it.size } ?: 0,
    ).coerceAtLeast(1)
    val cellStyle = MaterialTheme.typography.bodySmall

    Surface(
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, color.copy(alpha = 0.2f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(vertical = 2.dp)) {
            TableRow(block.header, colCount, color, cellStyle, bold = true, aligns = block.aligns)
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(color.copy(alpha = 0.2f))
            )
            block.rows.forEachIndexed { idx, row ->
                TableRow(row, colCount, color, cellStyle, bold = false, aligns = block.aligns)
                if (idx < block.rows.lastIndex) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(1.dp)
                            .background(color.copy(alpha = 0.1f))
                    )
                }
            }
        }
    }
}

@Composable
private fun TableRow(
    cells: List<List<Inline>>,
    colCount: Int,
    color: Color,
    style: TextStyle,
    bold: Boolean,
    aligns: List<TableAlign>,
) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp)) {
        repeat(colCount) { c ->
            val inlines = cells.getOrNull(c).orEmpty()
            val effective = if (bold) {
                inlines.map { it.toBold() }
            } else {
                inlines
            }
            val wrap = when (aligns.getOrNull(c)) {
                TableAlign.CENTER -> Alignment.CenterHorizontally
                TableAlign.RIGHT -> Alignment.End
                else -> Alignment.Start
            }
            MarkdownInlineText(
                effective,
                color,
                style,
                Modifier.weight(1f).wrapContentWidth(wrap),
            )
        }
    }
}

private fun Inline.toBold(): Inline = when (this) {
    is Inline.Bold -> this
    else -> Inline.Bold(listOf(this))
}

/**
 * Build the highlighted code AnnotatedString from CodeHighlighter tokens.
 * Code text itself is emitted verbatim (never re-wrapped or normalized),
 * so copying preserves exactly what the model produced.
 */
private fun highlightedCode(
    code: String,
    language: String,
    keyword: Color,
    string: Color,
    number: Color,
    comment: Color,
): AnnotatedString {
    val tokens = CodeHighlighter.highlight(code, language)
    if (tokens.isEmpty()) return AnnotatedString(code)
    return buildAnnotatedString {
        var cursor = 0
        for (t in tokens) {
            if (t.start < cursor) continue // defensive: never emit overlapping output
            if (t.start > cursor) append(code.substring(cursor, t.start))
            withStyle(
                when (t.kind) {
                    CodeHighlighter.Kind.KEYWORD -> SpanStyle(color = keyword, fontWeight = FontWeight.Bold)
                    CodeHighlighter.Kind.STRING -> SpanStyle(color = string)
                    CodeHighlighter.Kind.NUMBER -> SpanStyle(color = number)
                    CodeHighlighter.Kind.COMMENT -> SpanStyle(color = comment, fontStyle = FontStyle.Italic)
                }
            ) {
                append(code.substring(t.start, t.end))
            }
            cursor = t.end
        }
        if (cursor < code.length) append(code.substring(cursor))
    }
}

/**
 * Renders a list of inline nodes as one text run.
 * Links are tappable (opens in the browser); everything else is inert text.
 * Uses BasicText/ClickableText because they accept AnnotatedString + TextStyle
 * (the plain Text(AnnotatedString) overload has no style parameter).
 */
@Composable
private fun MarkdownInlineText(
    inlines: List<Inline>,
    color: Color,
    style: TextStyle,
    modifier: Modifier = Modifier,
) {
    val linkColor = MaterialTheme.colorScheme.primary
    val context = LocalContext.current

    val (annotated, hasLinks) = remember(inlines) {
        val flag = LinkFlag()
        buildInlines(inlines, linkColor, flag) to flag.seen
    }

    val textStyle = style.merge(TextStyle(color = color))
    if (!hasLinks) {
        BasicText(annotated, modifier = modifier, style = textStyle)
    } else {
        ClickableText(
            text = annotated,
            modifier = modifier,
            style = textStyle,
            onClick = { offset ->
                annotated.getStringAnnotations(URL_TAG, offset, offset)
                    .firstOrNull()
                    ?.let { ann ->
                        // Model-generated output is untrusted input: only open
                        // http/https links in a browser; anything else (file://,
                        // intent:, javascript:, ...) stays inert.
                        val uri = runCatching { Uri.parse(ann.item) }.getOrNull()
                        val scheme = uri?.scheme?.lowercase(java.util.Locale.US)
                        if (scheme == "http" || scheme == "https") {
                            runCatching {
                                context.startActivity(
                                    Intent(Intent.ACTION_VIEW, uri)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }
                        }
                    }
            },
        )
    }
}

private class LinkFlag {
    var seen = false
}

private fun buildInlines(
    inlines: List<Inline>,
    linkColor: Color,
    flag: LinkFlag,
): AnnotatedString = buildAnnotatedString {
    appendInlines(inlines, linkColor, flag)
}

private fun AnnotatedString.Builder.appendInlines(
    inlines: List<Inline>,
    linkColor: Color,
    flag: LinkFlag,
) {
    for (inline in inlines) {
        when (inline) {
            // Plain text runs through the LaTeX-lite → Unicode math renderer
            // (x^2 -> x², \frac{a}{b} -> a⁄b, \pi -> π, ...). Code spans
            // (Inline.Code) deliberately bypass it. Math runs additionally
            // get serif styling (variables italic, digits/operators upright)
            // so rendered math reads as math, not as body text.
            is Inline.Plain -> {
                for (seg in MathText.renderSegmented(inline.text)) {
                    when (seg.style) {
                        MathStyle.Prose -> append(seg.text)
                        MathStyle.MathUpright -> withStyle(SpanStyle(fontFamily = FontFamily.Serif)) {
                            append(seg.text)
                        }
                        MathStyle.MathItalic -> withStyle(SpanStyle(fontFamily = FontFamily.Serif, fontStyle = FontStyle.Italic)) {
                            append(seg.text)
                        }
                    }
                }
            }
            is Inline.Code -> withStyle(SpanStyle(fontFamily = FontFamily.Monospace)) {
                append(inline.text)
            }
            is Inline.Bold -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                appendInlines(inline.children, linkColor, flag)
            }
            is Inline.Italic -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                appendInlines(inline.children, linkColor, flag)
            }
            is Inline.Link -> {
                flag.seen = true
                pushStringAnnotation(URL_TAG, inline.url)
                withStyle(SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)) {
                    appendInlines(inline.children, linkColor, flag)
                }
                pop()
            }
        }
    }
}