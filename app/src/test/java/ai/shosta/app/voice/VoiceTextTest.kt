package ai.shosta.app.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceTextTest {

    @Test
    fun fencedCodeBlocksAreOmittedEntirely() {
        val out = VoiceText.speakable("Here is code:\n```kotlin\nval x = 1\n```\nDone.")
        assertFalse(out.contains("val x"))
        assertTrue(out.contains("Done."))
        assertTrue(out.contains("Code omitted."))
    }

    @Test
    fun inlineCodeKeepsTheWordsButDropsTheBackticks() {
        val out = VoiceText.speakable("Use `adb logcat` to read logs.")
        assertTrue(out.contains("adb logcat"))
        assertFalse(out.contains("`"))
    }

    @Test
    fun linksBecomeAnchorTextAndBareUrlsDisappear() {
        val out = VoiceText.speakable("See [the docs](https://example.com/a) or https://example.com/b now")
        assertTrue(out.contains("the docs"))
        assertFalse(out.contains("example.com"))
    }

    @Test
    fun headingsAndBulletsAndEmphasisAreFlattened() {
        val out = VoiceText.speakable("# Title\n- **bold** item\n1. ordered *em*\n> quote")
        assertFalse(out.contains("#"))
        assertFalse(out.contains("**"))
        assertTrue(out.contains("bold item"))
        assertTrue(out.contains("ordered em"))
        assertTrue(out.contains("quote"))
    }

    @Test
    fun whitespaceCollapsesAndBlankInputStaysBlank() {
        assertEquals("", VoiceText.speakable(""))
        assertEquals("", VoiceText.speakable("   \n\t  "))
        assertEquals("a b", VoiceText.speakable("a\n\n   b"))
    }

    @Test
    fun longRepliesAreCutAtASentenceBoundary() {
        val sentence = "This is a perfectly normal sentence for testing. "
        val raw = sentence.repeat(40) // ~1920 chars
        val out = VoiceText.speakable(raw, maxChars = 600)
        assertTrue(out.length <= 600)
        assertTrue("must end at sentence boundary", out.endsWith("."))
    }

    @Test
    fun bengaliSentenceTerminatorIsRespected() {
        val sentence = "এটা একটি সাধারণ বাক্য। "
        val raw = sentence.repeat(60)
        val out = VoiceText.speakable(raw, maxChars = 400)
        assertTrue(out.length <= 400)
        assertTrue(out.endsWith("।"))
    }
}
