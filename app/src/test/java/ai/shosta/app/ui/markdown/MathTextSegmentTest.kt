package ai.shosta.app.ui.markdown

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MathTextSegmentTest {

    private fun joined(segs: List<MathSegment>): String = segs.joinToString("") { it.text }

    @Test
    fun plainProseIsProseOnly() {
        val segs = MathText.renderSegmented("just some prose, nothing else")
        assertEquals(listOf(MathStyle.Prose), segs.map { it.style })
        assertEquals("just some prose, nothing else", joined(segs))
    }

    @Test
    fun inlineMathGetsSerifAndVariablesItalicDigitsUpright() {
        val segs = MathText.renderSegmented("\$x^2\$")
        assertEquals(listOf(MathStyle.MathItalic, MathStyle.MathUpright), segs.map { it.style })
        assertEquals("x²", joined(segs))
    }

    @Test
    fun pureNumberMathIsUpright() {
        val segs = MathText.renderSegmented("\$2\$")
        assertEquals(listOf(MathSegment("2", MathStyle.MathUpright)), segs)
    }

    @Test
    fun proseAroundMathIsPreserved() {
        val segs = MathText.renderSegmented("let \$n\$ be positive")
        assertEquals(
            listOf(MathStyle.Prose, MathStyle.MathItalic, MathStyle.Prose),
            segs.map { it.style },
        )
        assertEquals("let n be positive", joined(segs))
    }

    @Test
    fun currencyPairsStayProse() {
        val segs = MathText.renderSegmented("Pay \$5 for \$10 today")
        assertEquals(listOf(MathStyle.Prose), segs.map { it.style })
        assertEquals("Pay \$5 for \$10 today", joined(segs))
    }

    @Test
    fun escapedDollarsNeverOpenMath() {
        val segs = MathText.renderSegmented("price \\\$2\\\$ here")
        assertEquals(listOf(MathStyle.Prose), segs.map { it.style })
        assertEquals("price \$2\$ here", joined(segs))
    }

    @Test
    fun displayMathIsStyled() {
        val segs = MathText.renderSegmented("\$\$x^2\$\$")
        assertTrue(segs.all { it.style != MathStyle.Prose })
        assertEquals("x²", joined(segs))
    }

    @Test
    fun mixedContentsOfInlineRun() {
        val segs = MathText.renderSegmented("\$2x + 3\$")
        assertEquals("2x + 3", joined(segs))
        // '2' upright, 'x' italic, " + " upright, '3' upright
        assertEquals(MathStyle.MathUpright, segs[0].style)
        assertEquals(MathStyle.MathItalic, segs[1].style)
        assertEquals("x", segs[1].text)
    }

    @Test
    fun segmentedRenderMatchesProseRenderForText() {
        val samples = listOf(
            "plain text",
            "\$x^2 + y^2 = z^2\$",
            "Pay \\\$20 then \\\$30",
            "area = \\pi r^2",
            "\\frac{a}{b} and \$\\frac{c}{d}\$",
        )
        for (s in samples) {
            assertEquals("render mismatch for: $s", MathText.render(s), joined(MathText.renderSegmented(s)))
        }
    }
}
