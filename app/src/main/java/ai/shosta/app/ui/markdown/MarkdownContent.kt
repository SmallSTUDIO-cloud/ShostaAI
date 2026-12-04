package ai.shosta.app.ui.markdown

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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.ClickableText
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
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
        blocks.forEach { block ->
            MarkdownBlock(block, contentColor)
        }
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
            if (block.language.isNotEmpty()) {
                Text(
                    block.language,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(4.dp))
            }
            Text(
                block.code,
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodyMedium,
                color = onSurface,
                modifier = Modifier.horizontalScroll(rememberScrollState()),
            )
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
            TableRow(block.header, colCount, color, cellStyle, bold = true)
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(color.copy(alpha = 0.2f))
            )
            block.rows.forEachIndexed { idx, row ->
                TableRow(row, colCount, color, cellStyle, bold = false)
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
) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp)) {
        repeat(colCount) { c ->
            val inlines = cells.getOrNull(c).orEmpty()
            val effective = if (bold) {
                inlines.map { it.toBold() }
            } else {
                inlines
            }
            MarkdownInlineText(
                effective,
                color,
                style,
                Modifier.weight(1f),
            )
        }
    }
}

private fun Inline.toBold(): Inline = when (this) {
    is Inline.Bold -> this
    else -> Inline.Bold(listOf(this))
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
                        runCatching {
                            context.startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse(ann.item))
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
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
            is Inline.Plain -> append(inline.text)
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