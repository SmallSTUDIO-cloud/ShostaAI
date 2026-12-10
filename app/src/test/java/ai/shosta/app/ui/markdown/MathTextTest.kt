package ai.shosta.app.ui.markdown

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * LaTeX-lite → Unicode math rendering (Master Optimization 002).
 * Golden-string tests: every expectation is the exact literal output.
 */
class MathTextTest {

    @Test
    fun superscriptSingleChar() {
        assertEquals("E = mc²", MathText.render("E = mc^2"))
        assertEquals("x² + y² = z²", MathText.render("x^2 + y^2 = z^2"))
    }

    @Test
    fun superscriptBracedRun() {
        assertEquals("x¹⁰", MathText.render("x^{10}"))
        assertEquals("2ⁿ", MathText.render("2^{n}"))
    }

    @Test
    fun subscriptDigits() {
        assertEquals("H₂O", MathText.render("H_2O"))
        assertEquals("loss₁", MathText.render("loss_1"))
    }

    @Test
    fun snakeCaseIdentifiersUntouched() {
        assertEquals("snake_case_name stays", "snake_case_name stays",
            MathText.render("snake_case_name stays"))
        assertEquals("my_var_name", "my_var_name", MathText.render("my_var_name"))
    }

    @Test
    fun fractions() {
        assertEquals("1⁄2", MathText.render("\\frac{1}{2}"))
        assertEquals("(a+b)⁄(c+d)", MathText.render("\\frac{a+b}{c+d}"))
        assertEquals("x⁄y", MathText.render("\\frac{x}{y}"))
    }

    @Test
    fun squareRoot() {
        assertEquals("√(x+1)", MathText.render("\\sqrt{x+1}"))
        assertEquals("√(2)", MathText.render("\\sqrt{2}"))
    }

    @Test
    fun greekAndSymbols() {
        assertEquals("π r²", MathText.render("\\pi r^2"))
        assertEquals("θ = 45°", MathText.render("\\theta = 45°"))
        assertEquals("∑", MathText.render("\\sum"))
        assertEquals("∫", MathText.render("\\int"))
        assertEquals("∞", MathText.render("\\infty"))
        assertEquals("a ≠ b", MathText.render("a \\neq b"))
        assertEquals("1 ≤ 2 ≥ 0", MathText.render("1 \\le 2 \\ge 0"))
        assertEquals("≈ 3.14159", MathText.render("\\approx 3.14159"))
        assertEquals("2 × 3 = 6", MathText.render("2 \\times 3 = 6"))
        assertEquals("a → b", MathText.render("a \\rightarrow b"))
    }

    @Test
    fun strictInlineMathDropsDollars() {
        assertEquals("x² + y² = z²", MathText.render("\$x^2 + y^2 = z^2\$"))
        // Strict mode allows intraword subscripts like \sum_{i=1}
        assertEquals("∑ᵢ₌₁ⁿ i = (n(n+1))⁄2", MathText.render(
            "\$\\sum_{i=1}^{n} i = \\frac{n(n+1)}{2}\$"))
    }

    @Test
    fun currencySurvives() {
        assertEquals("I have \$5 and \$10", "I have \$5 and \$10",
            MathText.render("I have \$5 and \$10"))
    }

    @Test
    fun matrixSingleLine() {
        assertEquals("[a  b ; c  d]",
            MathText.render("\\begin{bmatrix} a & b \\\\ c & d \\end{bmatrix}"))
        assertEquals("(1  0 ; 0  1)",
            MathText.render("\\begin{pmatrix} 1 & 0 \\\\ 0 & 1 \\end{pmatrix}"))
    }

    @Test
    fun bengaliAndUnicodePassThrough() {
        assertEquals("বাংলা x² রকেট", MathText.render("বাংলা x^2 রকেট"))
        assertEquals("π ≈ 3.14159 · ∑", MathText.render("π ≈ 3.14159 · ∑"))
        // Bengali digits and text have no math-marker collisions
        assertEquals("১২৩ = ১২৩", MathText.render("১২৩ = ১২৩"))
    }

    @Test
    fun mixedProseAndMath() {
        assertEquals("area = π r² ≈ 78.5 cm²",
            MathText.render("area = \\pi r^2 \\approx 78.5 cm^2"))
    }

    @Test
    fun malformedInputNeverCrashes() {
        val nasty = listOf(
            "", "\\frac{", "\\frac{1}{", "x^{", "_{}^{", "\\sqrt{}",
            "\\begin{bmatrix} no end", "\$unmatched", "\\", "^", "_",
            "\\frac{a}{b", "{{{", "}}}", "\\text{unclosed",
        )
        for (s in nasty) {
            // must not throw; output must not be empty if input wasn't
            val out = MathText.render(s)
            assertTrue("empty output for: $s", s.isEmpty() || out.isNotEmpty())
        }
    }

    @Test
    fun escapes() {
        assertEquals("{50}%", MathText.render("\\{50\\}\\%"))
        assertEquals("a & b", MathText.render("a \\& b"))
    }

    @Test
    fun scientificNotationAndPercentUnchanged() {
        assertEquals("rate is 42.5% and 6.02e23 molecules",
            "rate is 42.5% and 6.02e23 molecules",
            MathText.render("rate is 42.5% and 6.02e23 molecules"))
    }
}
