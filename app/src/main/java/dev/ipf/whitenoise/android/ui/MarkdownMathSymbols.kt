package dev.ipf.whitenoise.android.ui

/** Supported display-math LaTeX symbol, operator, blackboard, and environment tables (#5164). */
internal object MarkdownMathSymbols {
    val SUPPORTED_ENVIRONMENTS: Set<String> =
        setOf("aligned", "align", "align*", "gathered", "gather", "gather*", "cases")

    val LARGE_OPERATORS: Map<String, String> =
        mapOf(
            "sum" to "∑",
            "prod" to "∏",
            "int" to "∫",
            "iint" to "∬",
            "iiint" to "∭",
            "oint" to "∮",
            "bigcup" to "⋃",
            "bigcap" to "⋂",
        )

    val NAMED_OPERATORS: Set<String> =
        setOf(
            "sin",
            "cos",
            "tan",
            "cot",
            "sec",
            "csc",
            "log",
            "ln",
            "exp",
            "lim",
            "max",
            "min",
            "sup",
            "inf",
            "det",
            "mod",
        )

    val TEXT_STYLE_COMMANDS: Set<String> = setOf("text", "mathrm", "operatorname", "mathbf", "boldsymbol")

    val SPACING_COMMANDS: Map<String, String> =
        mapOf(
            "," to " ",
            ";" to " ",
            ":" to " ",
            "!" to "",
            " " to " ",
            "quad" to "  ",
            "qquad" to "    ",
        )

    val BLACKBOARD_CHARS: Map<Char, String> =
        mapOf(
            'C' to "ℂ",
            'H' to "ℍ",
            'N' to "ℕ",
            'P' to "ℙ",
            'Q' to "ℚ",
            'R' to "ℝ",
            'Z' to "ℤ",
        )

    val SYMBOLS: Map<String, String> =
        mapOf(
            // Greek lowercase
            "alpha" to "α",
            "beta" to "β",
            "gamma" to "γ",
            "delta" to "δ",
            "epsilon" to "ϵ",
            "varepsilon" to "ε",
            "zeta" to "ζ",
            "eta" to "η",
            "theta" to "θ",
            "vartheta" to "ϑ",
            "iota" to "ι",
            "kappa" to "κ",
            "lambda" to "λ",
            "mu" to "μ",
            "nu" to "ν",
            "xi" to "ξ",
            "pi" to "π",
            "rho" to "ρ",
            "sigma" to "σ",
            "tau" to "τ",
            "upsilon" to "υ",
            "phi" to "ϕ",
            "varphi" to "φ",
            "chi" to "χ",
            "psi" to "ψ",
            "omega" to "ω",
            // Greek uppercase
            "Gamma" to "Γ",
            "Delta" to "Δ",
            "Theta" to "Θ",
            "Lambda" to "Λ",
            "Xi" to "Ξ",
            "Pi" to "Π",
            "Sigma" to "Σ",
            "Upsilon" to "Υ",
            "Phi" to "Φ",
            "Psi" to "Ψ",
            "Omega" to "Ω",
            // Relations, arithmetic, logic, sets, arrows, misc
            "pm" to "±",
            "mp" to "∓",
            "times" to "×",
            "cdot" to "·",
            "div" to "÷",
            "ast" to "∗",
            "star" to "⋆",
            "circ" to "∘",
            "bullet" to "•",
            "leq" to "≤",
            "le" to "≤",
            "geq" to "≥",
            "ge" to "≥",
            "neq" to "≠",
            "ne" to "≠",
            "approx" to "≈",
            "equiv" to "≡",
            "sim" to "∼",
            "simeq" to "≃",
            "cong" to "≅",
            "propto" to "∝",
            "ll" to "≪",
            "gg" to "≫",
            "to" to "→",
            "rightarrow" to "→",
            "leftarrow" to "←",
            "leftrightarrow" to "↔",
            "Rightarrow" to "⇒",
            "Leftarrow" to "⇐",
            "Leftrightarrow" to "⇔",
            "iff" to "⇔",
            "implies" to "⇒",
            "mapsto" to "↦",
            "in" to "∈",
            "notin" to "∉",
            "ni" to "∋",
            "subset" to "⊂",
            "subseteq" to "⊆",
            "supset" to "⊃",
            "supseteq" to "⊇",
            "cup" to "∪",
            "cap" to "∩",
            "emptyset" to "∅",
            "varnothing" to "∅",
            "forall" to "∀",
            "exists" to "∃",
            "neg" to "¬",
            "land" to "∧",
            "lor" to "∨",
            "infty" to "∞",
            "partial" to "∂",
            "nabla" to "∇",
            "degree" to "°",
            "prime" to "′",
            "dots" to "…",
            "ldots" to "…",
            "cdots" to "⋯",
            "vdots" to "⋮",
            "ddots" to "⋱",
            "langle" to "⟨",
            "rangle" to "⟩",
            "lceil" to "⌈",
            "rceil" to "⌉",
            "lfloor" to "⌊",
            "rfloor" to "⌋",
            "mid" to "∣",
            "parallel" to "∥",
            "perp" to "⊥",
            "{" to "{",
            "}" to "}",
            "%" to "%",
            "&" to "&",
            "$" to "$",
            "#" to "#",
            "_" to "_",
            "|" to "‖",
        )
}

/** Low-level character cursor and literal readers for [parseDisplayMath]. */
internal class MathTokenCursor(
    val input: String,
) {
    var pos: Int = 0

    fun skipSpaces() {
        while (pos < input.length && input[pos].isWhitespace()) pos++
    }

    fun isEof(): Boolean {
        skipSpaces()
        return pos >= input.length
    }

    fun peek(): Char? = if (pos < input.length) input[pos] else null

    fun consume(expected: Char): Boolean {
        val matched = pos < input.length && input[pos] == expected
        if (matched) pos++
        return matched
    }

    fun consumeLiteral(expected: String): Boolean {
        val matched = input.startsWith(expected, pos)
        if (matched) pos += expected.length
        return matched
    }

    fun readCommandName(): String? {
        val ch = peek()
        return when {
            ch == null -> null
            ch.isLetter() -> {
                val start = pos
                while (pos < input.length && input[pos].isLetter()) pos++
                input.substring(start, pos)
            }
            else -> {
                pos++
                ch.toString()
            }
        }
    }

    fun readBracedLiteral(): String? {
        skipSpaces()
        var text: String? = null
        if (consume('{')) {
            val start = pos
            var invalid = false
            while (pos < input.length && input[pos] != '}') {
                if (input[pos] == '{' || input[pos] == '\\' || input[pos] == '%') {
                    invalid = true
                    break
                }
                pos++
            }
            if (!invalid && pos < input.length) {
                val slice = input.substring(start, pos)
                if (consume('}')) text = slice
            }
        }
        return text
    }

    fun readDelimiter(): String? {
        skipSpaces()
        val ch = peek()
        return when {
            ch == null -> null
            ch == '.' -> {
                pos++
                ""
            }
            ch in setOf('(', ')', '[', ']', '|') -> {
                pos++
                ch.toString()
            }
            ch == '\\' -> {
                pos++
                readCommandName()?.let { MarkdownMathSymbols.SYMBOLS[it] }
            }
            else -> null
        }
    }

    fun isSequenceTerminator(
        stopAtCellOrLine: Boolean,
        stopAtChar: Char?,
        stopAtRight: Boolean,
    ): Boolean {
        val ch = peek()
        return ch == null ||
            (stopAtChar != null && ch == stopAtChar) ||
            (stopAtRight && input.startsWith("\\right", pos)) ||
            (stopAtCellOrLine && (ch == '&' || input.startsWith("\\\\", pos)))
    }
}
