package ai.shosta.app.data.archive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CodeBlockTrackerTest {

    private fun feedAll(chunks: List<String>): List<CodeBlockTracker.Block> {
        val t = CodeBlockTracker()
        val out = mutableListOf<CodeBlockTracker.Block>()
        chunks.forEach { out += t.feed(it) }
        t.finish()?.let { out += it }
        return out
    }

    @Test
    fun singleClosedBlock() {
        val out = feedAll(listOf("Here:\n```html\n<html>\n</html>\n```\nDone."))
        assertEquals(1, out.size)
        assertEquals("html", out[0].language)
        assertEquals("<html>\n</html>", out[0].code)
        assertTrue(out[0].closed)
    }

    @Test
    fun blockSplitAcrossChunks() {
        val chunks = listOf("text\n``", "`ht", "ml\n<body>\n", "line2\n```\nafter")
        val out = feedAll(chunks)
        assertEquals(1, out.size)
        assertEquals("html", out[0].language)
        assertEquals("<body>\nline2", out[0].code)
        assertTrue(out[0].closed)
    }

    @Test
    fun fenceMarkerSplitCharByChar() {
        val text = "```python\nprint('hi')\n```\n"
        val out = feedAll(text.map { it.toString() })
        assertEquals(1, out.size)
        assertEquals("python", out[0].language)
        assertEquals("print('hi')", out[0].code)
    }

    @Test
    fun unterminatedBlockReturnedByFinish() {
        val out = feedAll(listOf("before\n```js\nconst a = 1;\nconst b ="))
        assertEquals(1, out.size)
        assertEquals("js", out[0].language)
        assertEquals("const a = 1;\nconst b =", out[0].code)
        assertTrue(!out[0].closed)
    }

    @Test
    fun multipleBlocksInOneStream() {
        val out = feedAll(listOf("a\n```py\nx=1\n```\nmid\n```sh\necho hi\n```\nz"))
        assertEquals(2, out.size)
        assertEquals("py", out[0].language)
        assertEquals("x=1", out[0].code)
        assertEquals("sh", out[1].language)
        assertEquals("echo hi", out[1].code)
    }

    @Test
    fun blockWithBlankLinesInside() {
        val out = feedAll(listOf("```\na\n\nb\n```\n"))
        assertEquals(1, out.size)
        assertEquals("a\n\nb", out[0].code)
    }

    @Test
    fun longerClosingFenceAllowed() {
        val out = feedAll(listOf("````\ncode\n`````\n"))
        assertEquals(1, out.size)
        assertEquals("code", out[0].code)
    }

    @Test
    fun shorterClosingFenceDoesNotClose() {
        val out = feedAll(listOf("````\ncode\n```\nmore\n````\n"))
        assertEquals(1, out.size)
        assertEquals("code\n```\nmore", out[0].code)
    }

    @Test
    fun noLanguageDefaultsToText() {
        val out = feedAll(listOf("```\nplain\n```\n"))
        assertEquals("text", out[0].language)
    }

    @Test
    fun tildesAreNotFences() {
        val out = feedAll(listOf("~~~\nnot code\n~~~\n"))
        assertEquals(0, out.size)
    }

    @Test
    fun indentedFenceUpToThreeSpacesOpens() {
        val out = feedAll(listOf("   ```kotlin\nval x = 1\n   ```\n"))
        assertEquals(1, out.size)
        assertEquals("kotlin", out[0].language)
    }

    @Test
    fun proseWithTripleBacktickMidLineIsNotAFence() {
        val out = feedAll(listOf("use ``` like this in prose\n"))
        assertEquals(0, out.size)
    }
}
