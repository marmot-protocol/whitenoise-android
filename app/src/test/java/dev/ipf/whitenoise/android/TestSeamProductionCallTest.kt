package dev.ipf.whitenoise.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Test seams named `*ForTest`, `*ForTests` or `*ForTesting`, such as `NotificationPostPacer.setUnpacedForTests`,
 * change behavior for tests only. No production source set calls or references one; a seam may only delegate to
 * another seam from its own body.
 */
class TestSeamProductionCallTest {
    /** Every Kotlin file in every source set that ships in a build is free of seam calls and references. */
    @Test
    fun productionNeverCallsATestSeam() {
        val src = appModuleFile("src")
        val productionSets = src.listFiles().orEmpty().filter { it.isDirectory && it.name !in TEST_SOURCE_SETS }
        assertTrue("main is scanned", productionSets.any { it.name == "main" })
        val calls =
            productionSets
                .asSequence()
                .flatMap { it.walkTopDown() }
                .filter { it.isFile && it.extension == "kt" }
                .sortedBy { it.path }
                .flatMap { file -> seamUsesIn(file.readText()).map { "${file.relativeTo(src)}: $it" } }
                .toList()
        assertTrue("Production code uses a test-only seam:\n" + calls.joinToString("\n"), calls.isEmpty())
    }

    /** The scan reports calls and references, but not declarations, seam bodies, annotations or comments. */
    @Test
    fun scanFlagsSeamUsesOutsideSeamBodies() {
        val source =
            """
            internal fun resetForTest() {
                other.resetForTest()
            }
            internal fun sizeForTests(): Int = pool.sizeForTests()
            internal fun countForTest(): Int =
                pool.countForTest()
            // setUnpacedForTests(true) in a comment is fine.
            @VisibleForTesting(otherwise = PRIVATE)
            fun post() {
                pacer.setUnpacedForTests(true)
                run(::resetForTest)
                clock.advanceForTesting(1)
            }
            """.trimIndent()
        assertEquals(
            listOf("setUnpacedForTests(", "::resetForTest", "advanceForTesting("),
            seamUsesIn(source),
        )
    }

    /** A comment opener inside a string or character literal does not hide a seam call after it. */
    @Test
    fun commentMarkersInsideStringsDoNotHideSeamCalls() {
        val source =
            """
            fun open() {
                val url = "https://example.org"; pacer.setUnpacedForTests(true)
                val type = "image/*"; pool.resetForTest()
                val raw = ${"\"\"\""}a // b${"\"\"\""}; pool.sizeForTests()
                val quote = '"'; pool.countForTest()
            }
            /* outer /* nested */ still a comment: pool.hiddenForTest() */
            fun later() = pool.clearForTest()
            """.trimIndent()
        assertEquals(
            listOf("setUnpacedForTests(", "resetForTest(", "sizeForTests(", "countForTest(", "clearForTest("),
            seamUsesIn(source),
        )
    }

    /** A seam call inside a string template expression is code, not string text. */
    @Test
    fun templateExpressionsInStringsAreScannedAsCode() {
        val dollar = "$"
        val source =
            """
            val text = "$dollar{pacer.setUnpacedForTests(true)} and resetForTest()"
            val nested = "$dollar{if (on) "$dollar{pool.sizeForTests()}" else "{"} countForTest()"
            val raw = ${"\"\"\""}$dollar{mapOf(1 to 2).let { pool.clearForTest() }}${"\"\"\""}; pool.drainForTests()
            """.trimIndent()
        assertEquals(
            listOf("setUnpacedForTests(", "sizeForTests(", "clearForTest(", "drainForTests("),
            seamUsesIn(source),
        )
    }

    /** The seam calls and references in [source], ignoring comments, string contents and seam bodies. */
    private fun seamUsesIn(source: String): List<String> {
        val code = source.withoutCommentsAndStrings()
        val seamBodies = SEAM_DECLARATION.findAll(code).map { seamBodyRange(code, it) }.toList()
        return SEAM_USE
            .findAll(code)
            .filter { use -> seamBodies.none { use.range.first in it } }
            .map { it.value }
            .toList()
    }

    /** The declaration through the end of its body; an expression body ends with its first non-blank line. */
    private fun seamBodyRange(
        code: String,
        declaration: MatchResult,
    ): IntRange {
        val open = declaration.range.last
        val parameters = code.kotlinBlockFrom(open, "seam parameters", opening = '(', closing = ')')
        val afterParameters = open + parameters.length
        val headerEnd = code.lineEndFrom(afterParameters)
        val header = code.substring(afterParameters, headerEnd)
        val brace = header.indexOf('{')
        val equals = header.indexOf('=')
        val end =
            when {
                brace >= 0 && (equals < 0 || brace < equals) -> {
                    val bodyStart = afterParameters + brace
                    bodyStart + code.kotlinBlockFrom(bodyStart, "seam body").length
                }
                equals >= 0 && header.substring(equals + 1).isBlank() -> code.lineEndFrom(headerEnd + 1)
                else -> headerEnd
            }
        return declaration.range.first until end
    }

    /** The index of the line break ending the line at [index], or the end of the text. */
    private fun String.lineEndFrom(index: Int): Int = indexOf('\n', index).let { if (it < 0) length else it }

    /**
     * Blanks comments (nested block comments included) and the literal text of string and character literals,
     * keeping quotes, newlines, offsets and `${…}` template expressions, so only code is matched.
     */
    private fun String.withoutCommentsAndStrings(): String {
        val out = StringBuilder(this)
        blankCode(out, start = 0, nested = false)
        return out.toString()
    }

    /**
     * Blanks the comments and literal text in the code from [start] and returns the index where it ends. Code
     * [nested] in a template expression ends at its unmatched closing brace; otherwise it runs to the end.
     */
    private fun String.blankCode(
        out: StringBuilder,
        start: Int,
        nested: Boolean,
    ): Int {
        var index = start
        var depth = 0
        while (index < length) {
            if (nested && depth == 0 && this[index] == '}') return index
            depth += braceDepthChange(this[index])
            index = blankTokenAt(out, index)
        }
        return length
    }

    /** One for an opening brace, minus one for a closing brace, otherwise zero. */
    private fun braceDepthChange(char: Char): Int =
        when (char) {
            '{' -> 1
            '}' -> -1
            else -> 0
        }

    /** Blanks the comment or literal that opens at [index], if any, and returns the index after it. */
    private fun String.blankTokenAt(
        out: StringBuilder,
        index: Int,
    ): Int =
        when {
            startsWith("//", index) -> lineEndFrom(index).also { out.blank(index until it) }
            startsWith("/*", index) -> blockCommentEnd(index).also { out.blank(index until it) }
            this[index] == '"' -> blankString(out, index)
            this[index] == '\'' -> quotedEnd(index).also { out.blank(index + 1 until it - 1) }
            else -> index + 1
        }

    /**
     * Blanks the literal text of the string literal opening at [start], plain or raw, and returns the index after
     * its closing quotes. Each `${…}` template expression inside stays code.
     */
    private fun String.blankString(
        out: StringBuilder,
        start: Int,
    ): Int {
        val raw = startsWith(RAW_QUOTE, start)
        val quote = if (raw) RAW_QUOTE.length else 1
        var index = start + quote
        while (index < length && !stringClosesAt(index, raw)) {
            index =
                if (startsWith(TEMPLATE_OPEN, index)) {
                    blankCode(out, index + TEMPLATE_OPEN.length, nested = true) + 1
                } else {
                    val next = if (!raw && this[index] == '\\') minOf(length, index + 2) else index + 1
                    next.also { out.blank(index until it) }
                }
        }
        return minOf(length, index + quote)
    }

    /** Whether a raw string's closing quotes, or a plain string's closing quote or line break, sit at [index]. */
    private fun String.stringClosesAt(
        index: Int,
        raw: Boolean,
    ): Boolean = if (raw) startsWith(RAW_QUOTE, index) else this[index] == '"' || this[index] == '\n'

    /** The index after the block comment opening at [start], counting nested block comments. */
    private fun String.blockCommentEnd(start: Int): Int {
        var depth = 0
        var index = start
        while (index < length) {
            when {
                startsWith("/*", index) -> {
                    depth += 1
                    index += 2
                }
                startsWith("*/", index) -> {
                    depth -= 1
                    index += 2
                    if (depth == 0) return index
                }
                else -> index += 1
            }
        }
        return length
    }

    /** The index after the character literal opening at [start], skipping escapes; a line break ends it. */
    private fun String.quotedEnd(start: Int): Int {
        val quote = this[start]
        var index = start + 1
        while (index < length && this[index] != quote && this[index] != '\n') {
            index += if (this[index] == '\\') 2 else 1
        }
        return minOf(length, index + 1)
    }

    /** Replaces every character in [range] except line breaks with a space. */
    private fun StringBuilder.blank(range: IntRange) = range.forEach { if (this[it] != '\n') setCharAt(it, ' ') }

    private companion object {
        const val RAW_QUOTE = "\"\"\""
        const val TEMPLATE_OPEN = "\${"
        val TEST_SOURCE_SETS = setOf("test", "testSupport", "testZapstore", "androidTest")
        val SEAM_DECLARATION = Regex("""\bfun\s+(?:<[^>]*>\s*)?(?:[\w.<>?]+\.)?\w+ForTest(?:s|ing)?\s*\(""")
        val SEAM_USE = Regex("""::\w+ForTest(?:s|ing)?\b|(?<!@)\b\w+ForTest(?:s|ing)?\s*[({]""")
    }
}
