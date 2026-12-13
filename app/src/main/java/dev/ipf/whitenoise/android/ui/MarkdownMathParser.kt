package dev.ipf.whitenoise.android.ui

private const val MAX_MATH_SOURCE_CHARS = 2_048
private const val MAX_MATH_DEPTH = 8
private const val MAX_MATH_NODES = 256
private const val MAX_MATH_LINES = 16
private const val MAX_MATH_CELLS = 64
private const val BEGIN_PREFIX = "\\begin{"
private const val END_PREFIX = "\\end{"

/** Bounded AST nodes for offline display-math typesetting (#5164). */
internal sealed interface MathNode {
    data class Text(
        val text: String,
        val italic: Boolean = false,
        val bold: Boolean = false,
    ) : MathNode

    data class Operator(
        val text: String,
        val large: Boolean = false,
    ) : MathNode

    data class Fraction(
        val numerator: List<MathNode>,
        val denominator: List<MathNode>,
    ) : MathNode

    data class Root(
        val radicand: List<MathNode>,
        val index: List<MathNode>? = null,
    ) : MathNode

    data class Script(
        val base: MathNode,
        val superscript: List<MathNode>? = null,
        val subscript: List<MathNode>? = null,
    ) : MathNode

    data class Delimited(
        val open: String,
        val close: String,
        val body: List<MathNode>,
    ) : MathNode
}

/** One visual equation row, optionally split into alignment cells via `&`. */
internal data class DisplayMathLine(
    val cells: List<List<MathNode>>,
)

/** Parsed, bounded offline display-math document with an accessible spoken equivalent. */
internal data class DisplayMathDocument(
    val lines: List<DisplayMathLine>,
    val casesBrace: Boolean,
    val hasTypesetStructure: Boolean,
    val accessibleText: String,
)

/**
 * Parses a TeX display-math expression under strict input, depth, node, and line caps.
 * Returns null on any malformed, oversized, or unsupported construct so callers fall back to raw source.
 */
internal fun parseDisplayMath(raw: String): DisplayMathDocument? {
    val trimmed = raw.trim()
    val unwrapped =
        if (trimmed.isNotEmpty() && trimmed.length <= MAX_MATH_SOURCE_CHARS) {
            unwrapEnvironment(trimmed)
        } else {
            null
        }
    return unwrapped?.let { env ->
        val state = MathParserState(MathTokenCursor(env.body))
        val lines = state.parseLines()
        val nonEmpty =
            lines != null &&
                lines.isNotEmpty() &&
                lines.size <= MAX_MATH_LINES &&
                lines.any { it.cells.any(List<*>::isNotEmpty) }
        if (nonEmpty && state.eof && lines != null) {
            DisplayMathDocument(
                lines = lines,
                casesBrace = env.casesBrace,
                hasTypesetStructure = state.hasTypesetStructure || env.hasEnvironment || lines.size > 1,
                accessibleText = formatAccessibleMath(lines),
            )
        } else {
            null
        }
    }
}

private data class UnwrappedEnvironment(
    val body: String,
    val casesBrace: Boolean,
    val hasEnvironment: Boolean,
)

private fun unwrapEnvironment(source: String): UnwrappedEnvironment? {
    if (!source.startsWith(BEGIN_PREFIX)) {
        return UnwrappedEnvironment(body = source, casesBrace = false, hasEnvironment = false)
    }
    val closeBrace = source.indexOf('}', BEGIN_PREFIX.length)
    val envName = if (closeBrace > BEGIN_PREFIX.length) source.substring(BEGIN_PREFIX.length, closeBrace) else null
    val endTag = envName?.let { "$END_PREFIX$it}" }
    val valid = envName in MarkdownMathSymbols.SUPPORTED_ENVIRONMENTS && endTag != null && source.endsWith(endTag)
    return if (valid && endTag != null) {
        val inner = source.substring(closeBrace + 1, source.length - endTag.length).trim()
        UnwrappedEnvironment(body = inner, casesBrace = envName == "cases", hasEnvironment = true)
    } else {
        null
    }
}

private class MathParserState(
    private val cursor: MathTokenCursor,
) {
    private var nodes: Int = 0
    var hasTypesetStructure: Boolean = false

    val eof: Boolean
        get() = cursor.isEof()

    fun parseLines(): List<DisplayMathLine>? {
        val result = mutableListOf<DisplayMathLine>()
        var currentCells = mutableListOf<List<MathNode>>()
        var totalCells = 0
        var failed = false
        while (!failed && cursor.pos <= cursor.input.length) {
            val segment = parseSequence(depth = 0, stopAtCellOrLine = true)
            if (segment == null || ++totalCells > MAX_MATH_CELLS) {
                failed = true
            } else {
                currentCells.add(segment)
                when {
                    cursor.consumeLiteral("\\\\") -> {
                        result.add(DisplayMathLine(currentCells))
                        currentCells = mutableListOf()
                        failed = result.size > MAX_MATH_LINES
                    }
                    cursor.consume('&') -> hasTypesetStructure = true
                    else -> {
                        result.add(DisplayMathLine(currentCells))
                        break
                    }
                }
            }
        }
        return if (failed) null else result
    }

    private fun parseSequence(
        depth: Int,
        stopAtCellOrLine: Boolean = false,
        stopAtChar: Char? = null,
        stopAtRight: Boolean = false,
    ): List<MathNode>? {
        var failed = depth > MAX_MATH_DEPTH
        val list = mutableListOf<MathNode>()
        while (!failed) {
            cursor.skipSpaces()
            if (cursor.isSequenceTerminator(stopAtCellOrLine, stopAtChar, stopAtRight)) break
            val atom = parseAtomWithScripts(depth)
            if (atom == null) {
                failed = true
            } else {
                list.addAll(atom)
            }
        }
        return if (failed) null else list
    }

    private fun parseAtomWithScripts(depth: Int): List<MathNode>? {
        val baseNodes = parseAtom(depth) ?: return null
        var sup: List<MathNode>? = null
        var sub: List<MathNode>? = null
        var failed = false
        while (!failed && baseNodes.isNotEmpty()) {
            cursor.skipSpaces()
            val marker = cursor.peek()
            if (marker == '^' && sup == null) {
                cursor.pos++
                hasTypesetStructure = true
                sup = parseRequiredArg(depth + 1)
                failed = sup == null
            } else if (marker == '_' && sub == null) {
                cursor.pos++
                hasTypesetStructure = true
                sub = parseRequiredArg(depth + 1)
                failed = sub == null
            } else {
                break
            }
        }
        return when {
            failed -> null
            sup == null && sub == null -> baseNodes
            else ->
                registerNode(MathNode.Script(base = baseNodes.last(), superscript = sup, subscript = sub))
                    ?.let { scriptNode -> baseNodes.dropLast(1) + scriptNode }
        }
    }

    private fun parseAtom(depth: Int): List<MathNode>? {
        if (depth > MAX_MATH_DEPTH) return null
        cursor.skipSpaces()
        val ch = cursor.peek()
        return when (ch) {
            null, '}', '^', '_', '%' -> null
            '{' -> parseRequiredArg(depth + 1)
            '\\' -> parseCommand(depth)
            else -> {
                cursor.pos++
                val node =
                    when {
                        ch.isLetter() -> MathNode.Text(ch.toString(), italic = true)
                        ch == '-' -> MathNode.Operator("−")
                        ch in setOf('+', '=', '<', '>', ',', ';', ':') -> MathNode.Operator(ch.toString())
                        else -> MathNode.Text(ch.toString())
                    }
                registerNode(node)?.let(::listOf)
            }
        }
    }

    private fun parseRequiredArg(depth: Int): List<MathNode>? {
        if (depth > MAX_MATH_DEPTH) return null
        cursor.skipSpaces()
        return if (cursor.consume('{')) {
            val content = parseSequence(depth = depth, stopAtChar = '}')
            if (content != null && cursor.consume('}')) content else null
        } else {
            parseAtom(depth)
        }
    }

    private fun parseCommand(depth: Int): List<MathNode>? {
        cursor.pos++
        val name = cursor.readCommandName() ?: return null
        hasTypesetStructure = true
        return when (name) {
            "frac", "dfrac", "tfrac" -> parseFraction(depth)
            "sqrt" -> parseRoot(depth)
            "left" -> parseDelimited(depth)
            "mathbb" -> parseLiteralStyledCommand(depth, blackboard = true, bold = false)
            in MarkdownMathSymbols.TEXT_STYLE_COMMANDS ->
                parseLiteralStyledCommand(depth, blackboard = false, bold = name == "mathbf" || name == "boldsymbol")
            in MarkdownMathSymbols.LARGE_OPERATORS ->
                registerNode(MathNode.Operator(MarkdownMathSymbols.LARGE_OPERATORS.getValue(name), large = true))
                    ?.let(::listOf)
            in MarkdownMathSymbols.NAMED_OPERATORS ->
                registerNode(MathNode.Operator(name))?.let(::listOf)
            in MarkdownMathSymbols.SPACING_COMMANDS -> {
                val space = MarkdownMathSymbols.SPACING_COMMANDS.getValue(name)
                if (space.isEmpty()) emptyList() else registerNode(MathNode.Text(space))?.let(::listOf)
            }
            in MarkdownMathSymbols.SYMBOLS ->
                registerNode(MathNode.Text(MarkdownMathSymbols.SYMBOLS.getValue(name)))?.let(::listOf)
            else -> null
        }
    }

    private fun parseFraction(depth: Int): List<MathNode>? {
        val num = parseRequiredArg(depth + 1)
        val den = if (num != null) parseRequiredArg(depth + 1) else null
        return if (num != null && den != null) {
            registerNode(MathNode.Fraction(numerator = num, denominator = den))?.let(::listOf)
        } else {
            null
        }
    }

    private fun parseRoot(depth: Int): List<MathNode>? {
        cursor.skipSpaces()
        var indexValid = true
        var index: List<MathNode>? = null
        if (cursor.consume('[')) {
            val parsed = parseSequence(depth = depth + 1, stopAtChar = ']')
            if (parsed != null && cursor.consume(']')) {
                index = parsed
            } else {
                indexValid = false
            }
        }
        val radicand = if (indexValid) parseRequiredArg(depth + 1) else null
        return radicand?.let { registerNode(MathNode.Root(radicand = it, index = index))?.let(::listOf) }
    }

    private fun parseDelimited(depth: Int): List<MathNode>? {
        val open = cursor.readDelimiter()
        val body = if (open != null) parseSequence(depth = depth + 1, stopAtRight = true) else null
        val close = if (body != null && cursor.consumeLiteral("\\right")) cursor.readDelimiter() else null
        return if (open != null && body != null && close != null) {
            registerNode(MathNode.Delimited(open = open, close = close, body = body))?.let(::listOf)
        } else {
            null
        }
    }

    private fun parseLiteralStyledCommand(
        depth: Int,
        blackboard: Boolean,
        bold: Boolean,
    ): List<MathNode>? {
        val rawText = if (depth <= MAX_MATH_DEPTH) cursor.readBracedLiteral() else null
        return rawText?.let { text ->
            val rendered =
                if (blackboard) {
                    text.map { MarkdownMathSymbols.BLACKBOARD_CHARS[it] ?: it.toString() }.joinToString("")
                } else {
                    text
                }
            registerNode(MathNode.Text(rendered, italic = false, bold = bold))?.let(::listOf)
        }
    }

    private fun <T : MathNode> registerNode(node: T): T? {
        nodes++
        return if (nodes <= MAX_MATH_NODES) node else null
    }
}

private fun formatAccessibleMath(lines: List<DisplayMathLine>): String =
    lines
        .joinToString("; ") { line ->
            line.cells.joinToString(" ") { cell -> formatAccessibleNodes(cell) }.trim()
        }.trim()

private fun formatAccessibleNodes(nodes: List<MathNode>): String =
    nodes
        .joinToString("") { node ->
            when (node) {
                is MathNode.Text -> node.text
                is MathNode.Operator -> " ${node.text} "
                is MathNode.Fraction -> {
                    val num = formatAccessibleNodes(node.numerator)
                    val den = formatAccessibleNodes(node.denominator)
                    "($num) / ($den)"
                }
                is MathNode.Root -> {
                    val inner = formatAccessibleNodes(node.radicand)
                    if (node.index != null) "root(${formatAccessibleNodes(node.index)}, $inner)" else "√($inner)"
                }
                is MathNode.Script -> {
                    val base = formatAccessibleNodes(listOf(node.base))
                    val sub = node.subscript?.let { "_(${formatAccessibleNodes(it)})" }.orEmpty()
                    val sup = node.superscript?.let { "^(${formatAccessibleNodes(it)})" }.orEmpty()
                    "$base$sub$sup"
                }
                is MathNode.Delimited -> "${node.open}${formatAccessibleNodes(node.body)}${node.close}"
            }
        }.replace(Regex("\\s+"), " ")
        .trim()
