package ai.shosta.app.data.archive

import org.junit.Assert.assertEquals
import org.junit.Test

class ArtifactContinuationTest {

    @Test
    fun passesThroughWhenNoFences() {
        assertEquals("</div>\n</body>\n</html>", ArtifactContinuation.strip("</div>\n</body>\n</html>"))
    }

    @Test
    fun dropsRepeatedOpeningFence() {
        assertEquals("<html>\n", ArtifactContinuation.strip("```html\n<html>\n"))
    }

    @Test
    fun cutsAtClosingFence() {
        assertEquals(
            "</body>\n</html>",
            ArtifactContinuation.strip("</body>\n</html>\n```\nHere is the file…"),
        )
    }

    @Test
    fun openingAndClosingFencesBothHandled() {
        assertEquals(
            "tail bytes",
            ArtifactContinuation.strip("```text\ntail bytes\n```\nunrelated prose"),
        )
    }

    @Test
    fun closingFenceWithTrailingSpaces() {
        assertEquals("abc", ArtifactContinuation.strip("abc\n```   \ntrailing"))
    }

    @Test
    fun inlineBackticksAreNotAClosingFence() {
        assertEquals("use `x = 1` inline", ArtifactContinuation.strip("use `x = 1` inline"))
    }

    @Test
    fun fenceMidLineIsNotAnOpeningFence() {
        assertEquals("say ```hi\nbye", ArtifactContinuation.strip("say ```hi\nbye"))
    }
}

class ArtifactContinuationOverlapTest {

    @Test
    fun stripsExactReEmittedTail() {
        val tail = "def validate_ipv4(value):\n    parts = value.split('.')"
        val cont = "def validate_ipv4(value):\n    parts = value.split('.')\n    if len(parts) != 4:\n        return False"
        assertEquals(
            "\n    if len(parts) != 4:\n        return False",
            ArtifactContinuation.stripOverlap(cont, tail),
        )
    }

    @Test
    fun keepsBytesWhenThereIsNoOverlap() {
        assertEquals("next line\n", ArtifactContinuation.stripOverlap("next line\n", "some tail\n"))
    }

    @Test
    fun aContinuationThatOnlyRepeatsTheTailCollapsesToEmpty() {
        val tail = "closing thoughts here"
        assertEquals("", ArtifactContinuation.stripOverlap("closing thoughts here", tail))
    }

    @Test
    fun picksTheLongestOverlap() {
        val tail = "a b c a b"
        // continuation starts with "a b c a b d" -> overlap is the full "a b c a b"
        assertEquals(" d", ArtifactContinuation.stripOverlap("a b c a b d", tail))
    }

    @Test
    fun midLineContinuationIsPreserved() {
        // The model resumed exactly mid-token; anchor tail ends with "val x ="
        val tail = "val x ="
        assertEquals(" 42", ArtifactContinuation.stripOverlap("val x = 42", tail))
    }

    @Test
    fun emptyArgumentsPassThrough() {
        assertEquals("abc", ArtifactContinuation.stripOverlap("abc", ""))
        assertEquals("", ArtifactContinuation.stripOverlap("", "tail"))
    }
}
