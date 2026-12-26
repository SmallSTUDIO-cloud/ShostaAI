package ai.shosta.app.ui.markdown

/** Style classification for rendered segments (see [MathText.renderSegmented]). */
enum class MathStyle {
    /** Normal body text (no math styling). */
    Prose,
    /** Variables/letters inside a math run: serif italic (the TeX convention). */
    MathItalic,
    /** Digits, operators, superscripts, spaces inside a math run: upright serif. */
    MathUpright,
}

data class MathSegment(val text: String, val style: MathStyle)

/**
 * Best-effort LaTeX-lite → Unicode renderer for inline math text.
 *
 * Design goals (Master Optimization 002 - math rendering):
 *  - Linear (single-line) rendering only: what a Compose text run can
 *    display. No stacked fractions or 2-D layout; `\frac{a}{b}` prints as
 *    "a⁄b". True typeset math would need a WebView/JS engine and is
 *    deliberately out of scope for a 4 GB device.
 *  - TOTAL and CONSERVATIVE: any construct that does not parse is left
 *    exactly as-is. Never throws, never produces tofu for valid input.
 *  - Unicode-native output: precomposed super/subscripts, Greek letters and
 *    math symbols, which the platform fonts already render on Android.
 *  - Code spans are NEVER passed through this function (the inline parser
 *    routes Inline.Code elsewhere), so `x^2` in code stays `x^2`.
 *
 * Two strictness modes:
 *  - default (prose): an underscore between two letters stays literal, so
 *    snake_case identifiers in prose are never mangled. Super/subscripts
 *    with digits and all other math transforms still apply.
 *  - strict ($...$ math runs): all transforms apply, including intraword
 *    subscripts (\sum_{i=1}), because the $...$ delimiters already
 *    disambiguate math from identifiers.
 *
 * Supported: $...$ inline math (paired dollars render even without operators,
 * while currency like "$5 and $10" survives), \( ... \) inline math,
 * $$ ... $$ and \[ ... \] display math (multi-line), \frac/\dfrac, \sqrt,
 * ^{}/^x, _{}/_x, common Greek and symbols (\pi \theta \sum \int \infty
 * \neq \le \ge \approx \times \cdot \pm \alpha..\omega \Delta \Sigma
 * \Pi \Omega), \begin{bmatrix}…\end{bmatrix} (single line), \text{},
 * spacing escapes, \\{ \\} \\% \\& \\ \\. Escaped dollars (\$) never
 * start a math run. Nested \frac{}{} and matrices are not supported
 * (left as literal LaTeX, never corrupted).
 */

object MathText {

    private val SUPERSCRIPT = mapOf(
        '0' to '⁰', '1' to '¹', '2' to '²', '3' to '³', '4' to '⁴',
        '5' to '⁵', '6' to '⁶', '7' to '⁷', '8' to '⁸', '9' to '⁹',
        '+' to '⁺', '-' to '⁻', '=' to '⁼', '(' to '⁽', ')' to '⁾',
        'n' to 'ⁿ', 'i' to 'ⁱ',
        'a' to 'ᵃ', 'b' to 'ᵇ', 'c' to 'ᶜ', 'd' to 'ᵈ', 'e' to 'ᵉ',
        'f' to 'ᶠ', 'g' to 'ᵍ', 'h' to 'ʰ', 'j' to 'ʲ', 'k' to 'ᵏ',
        'l' to 'ˡ', 'm' to 'ᵐ', 'o' to 'ᵒ', 'p' to 'ᵖ', 'r' to 'ʳ',
        's' to 'ˢ', 't' to 'ᵗ', 'u' to 'ᵘ', 'v' to 'ᵛ', 'w' to 'ʷ',
        'x' to 'ˣ', 'y' to 'ʸ', 'z' to 'ᶻ',
    )

    private val SUBSCRIPT = mapOf(
        '0' to '₀', '1' to '₁', '2' to '₂', '3' to '₃', '4' to '₄',
        '5' to '₅', '6' to '₆', '7' to '₇', '8' to '₈', '9' to '₉',
        '+' to '₊', '-' to '₋', '=' to '₌', '(' to '₍', ')' to '₎',
        'a' to 'ₐ', 'e' to 'ₑ', 'h' to 'ₕ', 'i' to 'ᵢ', 'j' to 'ⱼ',
        'k' to 'ₖ', 'l' to 'ₗ', 'm' to 'ₘ', 'n' to 'ₙ', 'o' to 'ₒ',
        'p' to 'ₚ', 'r' to 'ᵣ', 's' to 'ₛ', 't' to 'ₜ', 'u' to 'ᵤ',
        'v' to 'ᵥ', 'x' to 'ₓ',
    )

    private val SYMBOLS = mapOf(
        "alpha" to "α", "beta" to "β", "gamma" to "γ", "delta" to "δ",
        "epsilon" to "ε", "zeta" to "ζ", "eta" to "η", "theta" to "θ",
        "iota" to "ι", "kappa" to "κ", "lambda" to "λ", "mu" to "μ",
        "nu" to "ν", "xi" to "ξ", "pi" to "π", "rho" to "ρ",
        "sigma" to "σ", "tau" to "τ", "phi" to "φ", "chi" to "χ",
        "psi" to "ψ", "omega" to "ω",
        "Gamma" to "Γ", "Delta" to "Δ", "Theta" to "Θ", "Lambda" to "Λ",
        "Xi" to "Ξ", "Pi" to "Π", "Sigma" to "Σ", "Phi" to "Φ",
        "Psi" to "Ψ", "Omega" to "Ω",
        "infty" to "∞", "neq" to "≠", "ne" to "≠", "le" to "≤", "leq" to "≤",
        "ge" to "≥", "geq" to "≥", "approx" to "≈", "times" to "×",
        "cdot" to "·", "pm" to "±", "mp" to "∓", "div" to "÷",
        "rightarrow" to "→", "to" to "→", "leftarrow" to "←",
        "Rightarrow" to "⇒", "Leftarrow" to "⇐", "leftrightarrow" to "↔",
        "sum" to "∑", "int" to "∫", "oint" to "∮", "prod" to "∏",
        "partial" to "∂", "nabla" to "∇", "in" to "∈", "notin" to "∉",
        "subset" to "⊂", "supset" to "⊃", "subseteq" to "⊆", "supseteq" to "⊇",
        "cup" to "∪", "cap" to "∩", "emptyset" to "∅", "varnothing" to "∅",
        "forall" to "∀", "exists" to "∃", "perp" to "⊥", "parallel" to "∥",
        "oplus" to "⊕", "otimes" to "⊗", "circ" to "∘", "degree" to "°",
        "langle" to "⟨", "rangle" to "⟩", "lfloor" to "⌊", "rfloor" to "⌋",
        "lceil" to "⌈", "rceil" to "⌉", "ldots" to "…", "cdots" to "⋯",
        "hbar" to "ℏ", "ell" to "ℓ", "Re" to "ℜ", "Im" to "ℑ",
        "propto" to "∝", "sim" to "∼", "simeq" to "≃", "equiv" to "≡",
        "Leftrightarrow" to "⇔", "iff" to "⇔", "mid" to "|",
        "wedge" to "∧", "vee" to "∨", "neg" to "¬", "angle" to "∠",
    )

    private val ESCAPES = mapOf(
        "\\{" to "{", "\\}" to "}", "\\%" to "%", "\\&" to "&", "\\_" to "_",
        "\\#" to "#", "\\$" to "$", "\\^" to "^", "\\~" to "~",
    )

    /** Characters that, inside $...$, mark the run as math (not currency). */
    private val MATH_INDICATORS = Regex("""[\\^_=<>+*×÷√∑∫π≠≤≥±→−-]""")

    private val INLINE_MATH = Regex("""\$([^$\n]{1,300})\$""")

    private val DISPLAY_MATH_DOLLAR = Regex("""\$\$([^$]{1,8000})\$\$""", setOf(RegexOption.DOT_MATCHES_ALL))

    private val DISPLAY_MATH_BRACKET = Regex("""\\\[([^\]]{1,4000})\\\]""", setOf(RegexOption.DOT_MATCHES_ALL))

    private val INLINE_MATH_PAREN = Regex("""\\\(([^)]{1,1000})\\\)""")

    // Hoisted from hot paths (they were re-compiled per call during streaming).
    private val INLINE_SINGLE_IDENT = Regex("""^[A-Za-z][A-Za-z0-9_]*$""")
    private val INLINE_NUMBER = Regex("""^-?\d+(\.\d+)?([eE][+-]?\d+)?$""")
    private val INLINE_ALNUM_MIX = Regex("""^(?=.*[A-Za-z])(?=.*\d)[A-Za-z0-9_^]+$""")
    private val OPERATOR_CHARS = Regex("""[()+*/-]""")
    private val ALNUM_CHAR = Regex("""[A-Za-z0-9]""")
    private val TEXT_CMD = Regex("""\\(?:text|mathrm|mathbf|mathit|operatorname)\{([^{}]*)\}""")
    private val SQRT_BRACE = Regex("""\\sqrt\{([^{}]*)\}""")
    private val SQRT_BARE = Regex("""\\sqrt\s+([A-Za-z0-9])""")
    private val SUP_BRACE = Regex("""(?<!\\)\^\{([^{}]*)\}""")
    private val SUP_BARE = Regex("""(?<!\\)\^([A-Za-z0-9+\-=()])""")
    private val SUB_BRACE = Regex("""(?<!\\)_\{([^{}]*)\}""")
    private val SUB_BARE = Regex("""(?<!\\)_([A-Za-z0-9+\-=()ij])""")
    private val SUB_BRACE_GUARD = Regex("""(?<![A-Za-zÀ-ɏ])_\{([^{}]*)\}""")
    private val SUB_BARE_GUARD = Regex("""(?<![A-Za-zÀ-ɏ])_([A-Za-z0-9+\-=()])""")
    private val SUB_DIGIT_AFTER_LETTER = Regex("""(?<=[A-Za-zÀ-ɏ])_([0-9])""")
    private val SYMBOL_CMD = Regex("""\\([A-Za-z]+)""")
    private val FRAC_HAS_OP = Regex(""".*[+\-=*/<>^_].*""")

    /**
     * Is the body of a paired $...$ run math (not currency)?
     * Rules (first match wins):
     *  1. contains a math indicator (operators, relations, \ commands...)
     *  2. is a single identifier token (x, n, alpha) - variables
     *  3. is a pure number - matches the pair "$2$" the product requires
     *  4. contains NO whitespace and mixes alphanumerics with a math
     *     operator (( ) + - * /) - compact expressions like $2*x$ without indicators
     *
     * Currency like "$5 and $10" has whitespace in the paired body and never
     * matches rule 1-4, so it stays literal.
     */
    private fun isInlineMathBody(body: String): Boolean {
        if (MATH_INDICATORS.containsMatchIn(body)) return true
        val b = body.trim()
        if (b.isEmpty() || b.length > 120) return false
        if (INLINE_SINGLE_IDENT.matches(b)) return true
        if (INLINE_NUMBER.matches(b)) return true
        if (b.none { it == ' ' || it == '\n' || it == '\t' } &&
            INLINE_ALNUM_MIX.matches(b)
        ) {
            return true // compact alphanumeric math like $2x$, $x2$
        }
        if (b.none { it == ' ' || it == '\n' || it == '\t' } &&
            ALNUM_CHAR.containsMatchIn(b) &&
            OPERATOR_CHARS.containsMatchIn(b)
        ) {
            return true
        }
        return false
    }

    /**
     * Render a (possibly multi-line) display-math body: strict.
     * Bodies containing a matrix/environment are rendered as one block so
     * the (DOT_MATCHES_ALL) matrix regex still applies; simple line-based
     * equations render per line to keep multi-line equations readable.
     */
    private fun renderDisplayMath(body: String): String {
        val trimmed = body.trim('\n')
        return if (trimmed.contains("\\begin{")) {
            renderInternal(trimmed, strict = true)
        } else {
            trimmed
                .split('\n')
                .joinToString("\n") { line ->
                    val t = line.trim()
                    if (t.isEmpty()) "" else renderInternal(t, strict = true)
                }
        }
    }

    /** Public entry point: prose-mode rendering. */
    fun render(text: String): String = renderInternal(text, strict = false)

    // ------------------------------------------------------------------
    // Styled segmentation (math runs carry serif + italic-variable styling
    // so rendered math is visually distinct from body text - the closest
    // thing to typeset math a Compose Text run can do without a WebView).
    // ------------------------------------------------------------------

    private data class MathSpan(val start: Int, val end: Int, val body: String, val display: Boolean)

    /**
     * Like [render] but preserves math extents: delimited math runs
     * ($...$, \(...\), $$...$$, \[...\]) come out as serif segments
     * (variables italic, digits/operators upright); everything else comes
     * out as [MathStyle.Prose]. Never throws; unterminated or non-math
     * dollar pairs come out as prose, byte-for-byte.
     */
    fun renderSegmented(text: String): List<MathSegment> {
        if (text.isEmpty()) return emptyList()
        val protected = text.replace("\\$", "\uE000")

        // 1) Collect every math-span candidate from every delimiter style,
        //    then greedily accept left-to-right without overlaps.
        val cand = ArrayList<MathSpan>()
        DISPLAY_MATH_DOLLAR.findAll(protected).forEach { m ->
            cand += MathSpan(m.range.first, m.range.last + 1, m.groupValues[1], display = true)
        }
        DISPLAY_MATH_BRACKET.findAll(protected).forEach { m ->
            cand += MathSpan(m.range.first, m.range.last + 1, m.groupValues[1], display = true)
        }
        INLINE_MATH_PAREN.findAll(protected).forEach { m ->
            cand += MathSpan(m.range.first, m.range.last + 1, m.groupValues[1].trim(), display = false)
        }
        INLINE_MATH.findAll(protected).forEach { m ->
            if (isInlineMathBody(m.groupValues[1])) {
                cand += MathSpan(m.range.first, m.range.last + 1, m.groupValues[1], display = false)
            }
        }
        cand.sortWith(compareBy({ it.start }, { -(it.end - it.start) }))

        val accepted = ArrayList<MathSpan>()
        var lastEnd = 0
        for (c in cand) {
            if (c.start < lastEnd) continue
            accepted += c
            lastEnd = c.end
        }

        // 2) Emit segments: prose between math spans; math bodies strict-rendered.
        val out = ArrayList<MathSegment>()
        var cursor = 0
        for (span in accepted) {
            if (span.start > cursor) {
                val prose = renderInternal(protected.substring(cursor, span.start), strict = false)
                if (prose.isNotEmpty()) out += MathSegment(prose, MathStyle.Prose)
            }
            val rendered = if (span.display) {
                renderDisplayMath(span.body)
            } else {
                renderInternal(span.body, strict = true)
            }
            appendMath(out, rendered)
            cursor = span.end
        }
        if (cursor < protected.length) {
            val prose = renderInternal(protected.substring(cursor), strict = false)
            if (prose.isNotEmpty()) out += MathSegment(prose, MathStyle.Prose)
        }
        return out
    }

    /** Split an already-rendered math body into serif-italic letter runs and serif-upright runs. */
    private fun appendMath(out: MutableList<MathSegment>, rendered: String) {
        if (rendered.isEmpty()) return
        val buf = StringBuilder()
        var italic = MathChar.isVariableChar(rendered[0])
        for (c in rendered) {
            val isVar = MathChar.isVariableChar(c)
            if (isVar != italic) {
                out += MathSegment(buf.toString(), if (italic) MathStyle.MathItalic else MathStyle.MathUpright)
                buf.setLength(0)
                italic = isVar
            }
            buf.append(c)
        }
        if (buf.isNotEmpty()) {
            out += MathSegment(buf.toString(), if (italic) MathStyle.MathItalic else MathStyle.MathUpright)
        }
    }

    private fun renderInternal(text: String, strict: Boolean): String {
        if (text.isEmpty()) return text
        var s = text
        // Protect escaped dollars so they can never open a math run.
        s = s.replace("\\$", "\uE000")

        // 1a) Display math first (before inline rules can eat half of it).
        s = DISPLAY_MATH_DOLLAR.replace(s) { m -> renderDisplayMath(m.groupValues[1]) }
        s = DISPLAY_MATH_BRACKET.replace(s) { m -> renderDisplayMath(m.groupValues[1]) }
        s = INLINE_MATH_PAREN.replace(s) { m -> renderInternal(m.groupValues[1].trim(), strict = true) }

        // 1b) $...$ inline math: recursively render STRICT and drop the
        //    delimiters when the body looks like math; currency text is left
        //    byte-for-byte untouched.
        s = INLINE_MATH.replace(s) { m ->
            val body = m.groupValues[1]
            if (isInlineMathBody(body)) renderInternal(body, strict = true) else m.value
        }

        // 2) Matrices -> single line: \begin{bmatrix} a & b \\ c & d \end{bmatrix}
        s = MATRIX.replace(s) { m -> renderMatrix(m.groupValues[1], m.groupValues[2]) }

        // 3) \text{...} / \mathrm{...} / \mathbf{...} -> inner text
        s = TEXT_CMD.replace(s) { it.groupValues[1] }

        // 4) Fractions (non-nested): \frac{a}{b} -> a⁄b, operands with a
        //    binary operator get parenthesised for unambiguous reading.
        s = FRACTION.replace(s) { m ->
            val a = m.groupValues[1].trim()
            val b = m.groupValues[2].trim()
            fracOperand(a) + "⁄" + fracOperand(b)
        }

        // 5) Square root
        s = SQRT_BRACE.replace(s) { "√(" + it.groupValues[1] + ")" }
        s = SQRT_BARE.replace(s) { "√" + it.groupValues[1] }

        // 6) Super / subscripts (runs in braces or a single bare char).
        s = SUP_BRACE.replace(s) { m -> superRun(m.groupValues[1]) ?: m.value }
        s = SUP_BARE.replace(s) { m -> superRun(m.groupValues[1]) ?: m.value }
        if (strict) {
            s = SUB_BRACE.replace(s) { m -> subRun(m.groupValues[1]) ?: m.value }
            s = SUB_BARE.replace(s) { m -> subRun(m.groupValues[1]) ?: m.value }
        } else {
            // Subscript guard (prose): an underscore between two letters
            // stays literal so snake_case identifiers are never mangled.
            s = SUB_BRACE_GUARD.replace(s) { m -> subRun(m.groupValues[1]) ?: m.value }
            s = SUB_BARE_GUARD.replace(s) { m -> subRun(m.groupValues[1]) ?: m.value }
            s = SUB_DIGIT_AFTER_LETTER.replace(s) { m -> subRun(m.groupValues[1]) ?: m.value }
        }

        // 7) Symbols (Greek + relations + operators).
        s = SYMBOL_CMD.replace(s) { m -> SYMBOLS[m.groupValues[1]] ?: m.value }

        // 8) Spacing escapes and two-char escapes (matrices consumed already).
        s = s.replace("\\left", "").replace("\\right", "")
        s = s.replace("\\,", " ").replace("\\;", " ").replace("\\:", " ").replace("\\!", "")
        for ((k, v) in ESCAPES) s = s.replace(k, v)
        s = s.replace("\\\\", "\\") // remaining double backslash -> single
        s = s.replace("\uE000", "$")     // restore escaped dollars as literal $

        return s
    }

    // ------------------------------------------------------------------

    private object MathChar {
        fun isVariableChar(c: Char): Boolean =
            (c in 'A'..'Z') || (c in 'a'..'z') ||
                (c in '\u00C0'..'\u024F') ||   // Latin-1 Supplement + Latin Extended-A/B
                (c in '\u0370'..'\u03FF')       // Greek and Coptic
    }

    private val MATRIX = Regex(
        """\\begin\{(matrix|pmatrix|bmatrix|vmatrix)\}(.*?)\\end\{\1\}""",
        setOf(RegexOption.DOT_MATCHES_ALL),
    )

    private val FRACTION = Regex("""\\d?frac\{([^{}]*)\}\{([^{}]*)\}""")

    private fun fracOperand(x: String): String =
        if (FRAC_HAS_OP.matches(x)) "($x)" else x

    private fun superRun(run: String): String? {
        val out = StringBuilder()
        for (c in run) {
            val mapped = SUPERSCRIPT[c] ?: return null
            out.append(mapped)
        }
        return out.toString()
    }

    private fun subRun(run: String): String? {
        val out = StringBuilder()
        for (c in run) {
            val mapped = SUBSCRIPT[c] ?: return null
            out.append(mapped)
        }
        return out.toString()
    }

    private fun renderMatrix(kind: String, body: String): String {
        val open = if (kind == "bmatrix" || kind == "vmatrix") "[" else "("
        val close = if (kind == "bmatrix" || kind == "vmatrix") "]" else ")"
        val rows = body.split("\\\\").map { it.trim() }.filter { it.isNotEmpty() }
        val renderedRows = rows.map { row ->
            row.split('&').joinToString("  ") { cell -> renderInternal(cell.trim(), strict = true) }
        }
        return open + renderedRows.joinToString(" ; ") + close
    }
}
