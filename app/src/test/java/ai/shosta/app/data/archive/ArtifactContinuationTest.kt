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
