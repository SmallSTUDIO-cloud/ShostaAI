package ai.shosta.app.ui.markdown

/**
 * Regex-based syntax highlighting for fenced code blocks (Master
 * Optimization 002 - "properly formatted code blocks with syntax
 * highlighting").
 *
 * Deliberately small: no grammar, no AST. Token kinds are just enough to
 * make code scannable on a low-end device (keywords / strings / comments /
 * numbers). Unknown languages degrade to strings+numbers only.
 *
 * PRIORITY ORDER of what wins when patterns overlap:
 *   string > comment > number > keyword
 * (keywords inside strings or comments are therefore never tagged).
 *
 * The returned token list is non-overlapping and sorted by [CodeToken.start].
 * Coverage of the input is not guaranteed - gaps are plain text.
 */
object CodeHighlighter {

    enum class Kind { KEYWORD, STRING, COMMENT, NUMBER }

    data class Token(val start: Int, val end: Int, val kind: Kind)

    private val NUMBER = Regex("""\b0[xX][0-9a-fA-F_]+\b|\b\d[\d_]*(\.[\d_]+)?([eE][+-]?\d+)?\b""")
    private val STRING = Regex(""""(\\.|[^"\\\n])*"|'(\\.|[^'\\\n])*'""")
    private val C_COMMENT = Regex("""//[^\n]*|/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL)
    private val HASH_COMMENT = Regex("""#[^\n]*""")
    private val SQL_COMMENT = Regex("""--[^\n]*""")

    private val C_LIKE = setOf(
        "kotlin", "kt", "java", "cpp", "c++", "cc", "cxx", "c", "h", "hpp",
        "javascript", "js", "typescript", "ts", "tsx", "jsx", "go", "rust", "rs",
        "swift", "dart", "scala", "php", "groovy", "cs", "csharp",
    )
    private val HASH_LINE = setOf(
        "python", "py", "sh", "bash", "shell", "zsh", "yaml", "yml", "ruby", "rb",
        "perl", "pl", "r", "toml", "ini", "cfg", "dockerfile", "makefile", "make",
        "cmake", "lua", "conf", "properties",
    )
    private val SQL_LIKE = setOf("sql", "pgsql", "mysql", "sqlite")
    private val JSON_LIKE = setOf("json", "jsonc", "json5")

    private val C_LIKE_KEYWORDS = setOf(
        "fun", "val", "var", "if", "else", "when", "while", "for", "return",
        "object", "class", "interface", "override", "companion", "data", "sealed",
        "private", "public", "protected", "internal", "import", "package", "as",
        "is", "in", "by", "this", "super", "null", "true", "false", "new",
        "void", "int", "long", "float", "double", "boolean", "char", "byte",
        "short", "String", "Unit", "try", "catch", "finally", "throw", "throws",
        "static", "final", "const", "enum", "struct", "enum", "typedef", "namespace",
        "using", "template", "typename", "virtual", "constexpr", "sizeof", "delete",
        "async", "await", "suspend", "go", "defer", "chan", "select", "range",
        "fn", "let", "match", "mut", "impl", "trait", "pub", "crate", "mod",
        "func", "type", "package", "fallthrough", "switch", "case", "default",
        "break", "continue", "do", "goto", "extern", "register", "volatile",
    )
    private val HASH_LINE_KEYWORDS = setOf(
        "def", "return", "if", "elif", "else", "for", "while", "import", "from",
        "as", "with", "lambda", "None", "True", "False", "class", "try", "except",
        "finally", "in", "is", "not", "and", "or", "pass", "raise", "yield",
        "global", "nonlocal", "del", "assert", "async", "await", "print",
        "then", "fi", "done", "esac", "function", "local", "export", "readonly",
        "exit", "source", "set", "do", "esac", "case", "echo",
    )
    private val SQL_KEYWORDS = setOf(
        "select", "from", "where", "insert", "into", "values", "update", "delete",
        "table", "join", "left", "right", "inner", "outer", "full", "on", "group",
        "by", "order", "having", "limit", "offset", "and", "or", "not", "null",
        "primary", "key", "foreign", "references", "create", "alter", "drop",
        "index", "view", "as", "distinct", "with", "union", "all", "case",
        "when", "then", "end", "like", "in", "is", "asc", "desc", "between",
    )
    private val JSON_KEYWORDS = setOf("true", "false", "null")

    // Keyword regexes are built once per language group (they were rebuilt on
    // every highlight() call during streaming re-renders). Declared AFTER the
    // keyword sets - initialization order is declaration order.
    private val C_LIKE_KEYWORD_REGEX = Regex(
        "\\b(" + C_LIKE_KEYWORDS.joinToString("|") { Regex.escape(it) } + ")\\b",
    )
    private val HASH_LINE_KEYWORD_REGEX = Regex(
        "\\b(" + HASH_LINE_KEYWORDS.joinToString("|") { Regex.escape(it) } + ")\\b",
    )
    private val SQL_KEYWORD_REGEX = Regex(
        "\\b(" + SQL_KEYWORDS.joinToString("|") { Regex.escape(it) } + ")\\b",
        RegexOption.IGNORE_CASE,
    )
    private val JSON_KEYWORD_REGEX = Regex(
        "\\b(" + JSON_KEYWORDS.joinToString("|") { Regex.escape(it) } + ")\\b",
    )

    /**
     * Tokenize [code] according to [language] (case-insensitive; leading
     * whitespace/common fence annotations are tolerated).
     */
    fun highlight(code: String, language: String): List<Token> {
        val lang = language.trim().lowercase()
            .removePrefix("```").substringBefore(' ').substringBefore(',')
        val commentRegex = when {
            lang in C_LIKE -> C_COMMENT
            lang in HASH_LINE -> HASH_COMMENT
            lang in SQL_LIKE -> SQL_COMMENT
            else -> null
        }
        val keywords = when {
            lang in C_LIKE -> C_LIKE_KEYWORD_REGEX
            lang in HASH_LINE -> HASH_LINE_KEYWORD_REGEX
            lang in SQL_LIKE -> SQL_KEYWORD_REGEX
            lang in JSON_LIKE -> JSON_KEYWORD_REGEX
            else -> null
        }

        val tokens = ArrayList<Token>()

        // Pass 1: strings (highest priority).
        val covered = ArrayList<IntRange>()
        for (m in STRING.findAll(code)) {
            tokens += Token(m.range.first, m.range.last + 1, Kind.STRING)
            covered += m.range
        }
        fun overlapsRange(start: Int, end: Int): Boolean =
            covered.any { it.first <= end && start <= it.last }

        // Pass 2: comments (skipped when they overlap any string range, in
        // either direction).
        if (commentRegex != null) {
            for (m in commentRegex.findAll(code)) {
                if (overlapsRange(m.range.first, m.range.last)) continue
                tokens += Token(m.range.first, m.range.last + 1, Kind.COMMENT)
                covered += m.range
            }
        }
        // Pass 3: numbers (outside strings/comments).
        for (m in NUMBER.findAll(code)) {
            if (!overlapsRange(m.range.first, m.range.last)) tokens += Token(m.range.first, m.range.last + 1, Kind.NUMBER)
        }

        // Pass 4: keywords (outside everything already claimed, word-bounded).
        if (keywords != null) {
            for (m in keywords.findAll(code)) {
                if (!overlapsRange(m.range.first, m.range.last)) tokens += Token(m.range.first, m.range.last + 1, Kind.KEYWORD)
            }
        }

        return tokens.sortedBy { it.start }
    }
}
