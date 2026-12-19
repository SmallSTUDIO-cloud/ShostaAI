package ai.shosta.app.ui.markdown

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CodeHighlighterTest {

    @Test
    fun kotlinKeywordsAndNumbers() {
        val code = "fun main() { val x = 42 }"
        val tokens = CodeHighlighter.highlight(code, "kotlin")
        val kindsByText = tokens.map { code.substring(it.start, it.end) to it.kind }
        assertTrue(kindsByText.contains("fun" to CodeHighlighter.Kind.KEYWORD))
        assertTrue(kindsByText.contains("val" to CodeHighlighter.Kind.KEYWORD))
        assertTrue(kindsByText.contains("42" to CodeHighlighter.Kind.NUMBER))
    }

    @Test
    fun keywordInsideStringIsNotTagged() {
        val code = "val s = \"fun if val\""
        val tokens = CodeHighlighter.highlight(code, "kotlin")
        // exactly one KEYWORD: the leading val
        assertEquals(listOf(CodeHighlighter.Kind.STRING),
            tokens.filter { it.kind == CodeHighlighter.Kind.STRING }.map { it.kind })
        assertEquals(1, tokens.count { it.kind == CodeHighlighter.Kind.KEYWORD })
        assertEquals("val", code.substring(
            tokens.first { it.kind == CodeHighlighter.Kind.KEYWORD }.start,
            tokens.first { it.kind == CodeHighlighter.Kind.KEYWORD }.end))
    }

    @Test
    fun keywordInsideCommentIsNotTagged() {
        val code = "val x = 1 // return if while"
        val tokens = CodeHighlighter.highlight(code, "kotlin")
        assertEquals(1, tokens.count { it.kind == CodeHighlighter.Kind.KEYWORD }) // val
        assertEquals(1, tokens.count { it.kind == CodeHighlighter.Kind.COMMENT })
        assertEquals(1, tokens.count { it.kind == CodeHighlighter.Kind.NUMBER })
    }

    @Test
    fun pythonHashComment() {
        val code = "def f():\n    return 7  # if for"
        val tokens = CodeHighlighter.highlight(code, "python")
        assertTrue(tokens.any { code.substring(it.start, it.end) == "def" && it.kind == CodeHighlighter.Kind.KEYWORD })
        assertTrue(tokens.any { it.kind == CodeHighlighter.Kind.COMMENT })
        // def + return are both keywords; the comment suppresses "if"/"for"
        assertEquals(2, tokens.count { it.kind == CodeHighlighter.Kind.KEYWORD })
    }

    @Test
    fun tokensDoNotOverlap() {
        val code = "int n = 0xFF; /* comment with 42 */ char* s = \"abc 123\";"
        val tokens = CodeHighlighter.highlight(code, "cpp")
        var prevEnd = -1
        for (t in tokens) {
            assertTrue("overlap at ${t.start}", t.start >= prevEnd)
            prevEnd = t.end
        }
    }

    @Test
    fun unknownLanguageStillHighlightsStringsAndNumbers() {
        val code = "zzz \"hello\" 999 zzz"
        val tokens = CodeHighlighter.highlight(code, "brainfuck")
        assertTrue(tokens.any { it.kind == CodeHighlighter.Kind.STRING })
        assertTrue(tokens.any { it.kind == CodeHighlighter.Kind.NUMBER })
        assertTrue(tokens.none { it.kind == CodeHighlighter.Kind.KEYWORD })
    }

    @Test
    fun sqlCaseInsensitiveKeywords() {
        val code = "SELECT name FROM users WHERE id = 7"
        val tokens = CodeHighlighter.highlight(code, "sql")
        assertEquals(3, tokens.count { it.kind == CodeHighlighter.Kind.KEYWORD })
        assertTrue(tokens.any { it.kind == CodeHighlighter.Kind.NUMBER })
    }

    @Test
    fun tokensSortedAndInRange() {
        val code = "fun a() = if (true) 1 else 0"
        val tokens = CodeHighlighter.highlight(code, "kotlin")
        assertEquals(tokens.sortedBy { it.start }, tokens)
        for (t in tokens) {
            assertTrue(t.start >= 0 && t.end <= code.length && t.start < t.end)
        }
    }
}
