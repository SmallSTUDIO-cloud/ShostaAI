package ai.shosta.app.ui.markdown

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P4 tests for the hand-rolled Markdown parser: structure coverage plus the
 * Unicode / streaming requirements from Prototype 002.
 *
 * Pure JVM (no Android deps) -> runs in :app:testDebugUnitTest.
 */
class MarkdownParserTest {

    private fun parse(text: String) = MarkdownParser.parse(text)

    // ------------------------------------------------------------------
    // Blocks
    // ------------------------------------------------------------------

    @Test
    fun plainParagraph() {
        val blocks = parse("hello world")
        assertEquals(1, blocks.size)
        val p = blocks[0] as Block.Paragraph
        assertEquals(listOf(Inline.Plain("hello world")), p.children)
    }

    @Test
    fun heading() {
        val b = parse("## Title")[0] as Block.Heading
        assertEquals(2, b.level)
        assertEquals(listOf(Inline.Plain("Title")), b.children)
    }

    @Test
    fun headingWithoutSpaceIsLiteral() {
        // "##Foo" is not a heading in CommonMark; must not corrupt.
        val b = parse("##Foo")[0]
        assertTrue(b is Block.Paragraph)
    }

    @Test
    fun boldItalicAndCode() {
        val p = parse("**bold** and *it* and `c`")[0] as Block.Paragraph
        val kinds = p.children.map { it::class.simpleName }
        assertEquals(listOf("Bold", "Plain", "Italic", "Plain", "Code"), kinds)
        val bold = p.children[0] as Inline.Bold
        assertEquals(listOf(Inline.Plain("bold")), bold.children)
    }

    @Test
    fun boldItalicCombined() {
        val p = parse("***bi***")[0] as Block.Paragraph
        val outer = p.children[0] as Inline.Bold
        val inner = outer.children[0] as Inline.Italic
        assertEquals(listOf(Inline.Plain("bi")), inner.children)
    }

    @Test
    fun unmatchedDelimiterStaysLiteral() {
        val p = parse("2 * 3 * 4 = **24")[0] as Block.Paragraph
        // No crash, no lost text.
        val flat = flatten(p.children)
        assertTrue(flat.contains("*"))
        assertTrue(flat.contains("24"))
    }

    @Test
    fun snakeCaseIsUntouched() {
        val p = parse("call my_func_now")[0] as Block.Paragraph
        assertEquals(listOf(Inline.Plain("call my_func_now")), p.children)
    }

    @Test
    fun fencedCodeBlockWithLanguage() {
        val b = parse("```python\nprint(1)\nprint(2)\n```")[0] as Block.Code
        assertEquals("python", b.language)
        assertEquals("print(1)\nprint(2)", b.code)
    }

    @Test
    fun unclosedFenceStillRenders() {
        // Streaming mid-fence: everything after the marker is code.
        val b = parse("```\nx = 1\ny = 2")[0] as Block.Code
        assertEquals("x = 1\ny = 2", b.code)
    }

    @Test
    fun codeFenceContentIsNotParsed() {
        val b = parse("```\n**not bold** # not a heading\n```")[0] as Block.Code
        assertTrue(b.code.contains("**not bold**"))
    }

    @Test
    fun unorderedList() {
        val b = parse("- one\n- two\n- three")[0] as Block.UnorderedList
        assertEquals(3, b.items.size)
        assertEquals(listOf(Inline.Plain("one")), b.items[0])
        assertEquals(listOf(Inline.Plain("two")), b.items[1])
    }

    @Test
    fun orderedListKeepsStartNumber() {
        val b = parse("3. first\n4. second")[0] as Block.OrderedList
        assertEquals(3, b.start)
        assertEquals(2, b.items.size)
        assertEquals(listOf(Inline.Plain("first")), b.items[0])
    }

    @Test
    fun orderedListWithBoldItem() {
        val b = parse("1. **important** step")[0] as Block.OrderedList
        val first = b.items[0][0] as Inline.Bold
        assertEquals("important", flatten(first.children))
    }

    @Test
    fun listMarkerDoesNotEatDigits() {
        val b = parse("1. 100伏特")[0] as Block.OrderedList
        // "100" must survive as item text.
        assertTrue(flatten(b.items[0]).contains("100"))
    }

    @Test
    fun listContinuationLine() {
        val b = parse("- one more text\n  continued here")[0] as Block.UnorderedList
        assertEquals(1, b.items.size)
        assertTrue(flatten(b.items[0]).contains("one more text continued here"))
    }

    @Test
    fun blockquote() {
        val b = parse("> quoted **text**")[0] as Block.Quote
        assertEquals(1, b.children.size)
        val p = b.children[0] as Block.Paragraph
        assertTrue(p.children.any { it is Inline.Bold })
    }

    @Test
    fun horizontalRule() {
        val b = parse("---")[0]
        assertEquals(Block.HorizontalRule, b)
    }

    @Test
    fun mixedDocument() {
        val text = """
            # Title

            Intro **text** here.

            - a
            - b

            > note

            ```js
            let x = 1
            ```

            Done.
        """.trimIndent()
        val kinds = parse(text).map { it::class.simpleName }
        assertEquals(
            listOf("Heading", "Paragraph", "UnorderedList", "Quote", "Code", "Paragraph"),
            kinds
        )
    }

    @Test
    fun tableWithAlignment() {
        val text = """
            | Col A | Col B | Col C |
            |-------|:-----:|------:|
            | 1     | 2     | 3     |
            | 4     | 5     | 6     |
        """.trimIndent()
        val b = parse(text)[0] as Block.Table
        assertEquals(3, b.header.size)
        assertEquals(2, b.rows.size)
        assertEquals(
            listOf(TableAlign.LEFT, TableAlign.CENTER, TableAlign.RIGHT),
            b.aligns
        )
        assertEquals("Col A", flatten(b.header[0]))
        assertEquals("5", flatten(b.rows[1][1]))
    }

    @Test
    fun links() {
        val p = parse("[Shosta](https://example.com) ok")[0] as Block.Paragraph
        val link = p.children.first { it is Inline.Link } as Inline.Link
        assertEquals("https://example.com", link.url)
        assertEquals("Shosta", flatten(link.children))
    }

    @Test
    fun bareUrl() {
        val p = parse("see https://example.com/x?y=1 now")[0] as Block.Paragraph
        val link = p.children.filterIsInstance<Inline.Link>().first()
        assertEquals("https://example.com/x?y=1", link.url)
    }

    @Test
    fun backslashEscape() {
        val p = parse("not \\*\\*bold\\*\\*")[0] as Block.Paragraph
        assertEquals(listOf(Inline.Plain("not **bold**")), p.children)
    }

    // ------------------------------------------------------------------
    // Unicode (P4 requirement)
    // ------------------------------------------------------------------

    @Test
    fun bengaliTextWithBold() {
        val p = parse("**নমস্কার** বিশ্ব")[0] as Block.Paragraph
        val bold = p.children[0] as Inline.Bold
        assertEquals("নমস্কার", flatten(bold.children))
        assertEquals(" বিশ্ব", flatten(listOf(p.children[1])))
    }

    @Test
    fun arabicWithCode() {
        val p = parse("مرحبا `كود` عالم")[0] as Block.Paragraph
        val code = p.children.filterIsInstance<Inline.Code>().first()
        assertEquals("كود", code.text)
        assertTrue(p.children.first() is Inline.Plain)
    }

    @Test
    fun emojiSurviveIntact() {
        val src = "Hello 🎉🚀👨‍👩‍👧‍👦 world"
        val b = parse("**$src**")[0] as Block.Paragraph
        val bold = b.children[0] as Inline.Bold
        assertEquals(src, flatten(bold.children))
    }

    @Test
    fun mixedScriptMathAndPunctuation() {
        val src = "সমীকরণ: ১২ + 34 = ৪৬, معادلة, x², ½"
        val b = parse("Text **$src** tail")[0] as Block.Paragraph
        val bold = b.children[1] as Inline.Bold
        assertEquals(src, flatten(bold.children))
    }

    @Test
    fun listWithMixedScripts() {
        val b = parse("- বাংলা item\n- English\n- العربية")[0] as Block.UnorderedList
        assertEquals(3, b.items.size)
        assertEquals("العربية", flatten(b.items[2]))
    }

    // ------------------------------------------------------------------
    // Streaming (P4 requirement)
    // ------------------------------------------------------------------

    @Test
    fun streamingAppendOnlyMatchesFullParse() {
        // Simulate token-by-token generation of a mixed document.
        val full = """
            # Report

            Some **bold** text with `code`.

            - item one
            - item **two**

            > a quote

            ```python
            x = 1
            ```

            Final paragraph.
        """.trimIndent() + "\n"

        val streamer = StreamingMarkdown()
        var acc = StringBuilder()
        var last: List<Block> = emptyList()
        for (ch in full) {
            acc.append(ch)
            last = streamer.update(acc.toString())
        }
        // Streaming result must equal a full parse of the same text.
        assertEquals(MarkdownParser.parse(full), last)
    }

    @Test
    fun streamingKeepsEarlierBlocksStable() {
        val streamer = StreamingMarkdown()
        streamer.update("# Title\n\nfirst para")
        val before = streamer.current
        // Append a new paragraph; earlier blocks must be the same objects.
        streamer.update("# Title\n\nfirst para\n\nsecond para")
        val after = streamer.current
        assertEquals(3, after.size)
        // Blocks before the last one are reused by identity (no reparse)...
        assertTrue(before[0] === after[0])
        // ...while the PREVIOUS last block is re-parsed from its start line,
        // so it is a new (but structurally equal) instance.
        assertEquals(before[1], after[1])
        assertTrue(after[2] is Block.Paragraph)
        assertEquals("second para", flatten((after[2] as Block.Paragraph).children))
    }

    @Test
    fun streamingLongGenerationEquivalence() {
        // Simulates a >512-token long-form answer (e.g. a large code file with
        // prose): a ~7 KB markdown document fed in small token-sized chunks
        // must stream to exactly the same block list as a one-shot parse, and
        // no text may be lost along the way.
        val full = buildString {
            append("# Long report\n\n")
            for (section in 1..12) {
                append("## Section $section\n\n")
                append("Paragraph $section: ")
                append("lorem ipsum dolor sit amet, **consectetur adipiscing** elit, ")
                append("`sed do eiusmod tempor` incididunt ut labore et dolore magna aliqua. ")
                append("Unicode: বাংলা আরবি emoji 🎉 math ∑∫√ end of sentence $section.\n\n")
                append("- bullet ${section}a\n- bullet ${section}b with `inline code`\n\n")
            }
            append("```kotlin\n")
            for (i in 1..80) append("fun function$i() = (1..${i + 1}).sum() // line $i\n")
            append("```\n\n")
            append("Final paragraph with [a link](https://example.com) and a trailing sentence.\n")
        }
        assertTrue("document too small to prove long-generation equivalence: ${full.length}", full.length > 6000)

        val streamer = StreamingMarkdown()
        val acc = StringBuilder()
        var last: List<Block> = emptyList()
        var offset = 0
        // Token-ish chunks: 7 chars at a time (comparable to average token length).
        while (offset < full.length) {
            val end = minOf(offset + 7, full.length)
            acc.append(full.substring(offset, end))
            last = streamer.update(acc.toString())
            offset = end
        }
        assertEquals("streaming diverged from one-shot parse", MarkdownParser.parse(full), last)
        // And nothing was lost: the code block and the final paragraph both
        // streamed to completion.
        val code = last.filterIsInstance<Block.Code>().single()
        assertTrue(code.code.contains("fun function80()"))
        val tail = (last.last() as Block.Paragraph).children
        assertTrue(flatten(tail).contains("Final paragraph"))
    }

    @Test
    fun streamingMidBlockTailReparse() {
        // A paragraph arriving across updates must accumulate, not duplicate.
        val streamer = StreamingMarkdown()
        streamer.update("Hello")
        streamer.update("Hello world")
        val blocks = streamer.update("Hello world again")
        assertEquals(1, blocks.size)
        assertEquals("Hello world again", flatten((blocks[0] as Block.Paragraph).children))
    }

    @Test
    fun streamingFenceProgressesFromCodeToClosed() {
        val streamer = StreamingMarkdown()
        val mid = streamer.update("text\n```\ncode so far")
        assertEquals(2, mid.size)
        assertTrue(mid[0] is Block.Paragraph)
        assertTrue(mid[1] is Block.Code)
        val done = streamer.update("text\n```\ncode so far\n```\ntrailing")
        assertEquals(3, done.size)
        assertTrue(done[1] is Block.Code)
        assertTrue(done[2] is Block.Paragraph)
    }

    // ------------------------------------------------------------------

    private fun flatten(inlines: List<Inline>): String =
        inlines.joinToString("") {
            when (it) {
                is Inline.Plain -> it.text
                is Inline.Code -> it.text
                is Inline.Bold -> flatten(it.children)
                is Inline.Italic -> flatten(it.children)
                is Inline.Link -> flatten(it.children)
            }
        }
}