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

    private fun String.lineEndFrom(index: Int): Int = indexOf('\n', index).let { if (it < 0) length else it }

    /**
     * Blanks comments (nested block comments included) and the contents of string and character literals, keeping
     * quotes, newlines and offsets, so only code is matched.
     */
    private fun String.withoutCommentsAndStrings(): String {
        val out = StringBuilder(this)
        var index = 0
        while (index < length) {
            val (blanked, next) = skippedAt(index) ?: (IntRange.EMPTY to index + 1)
            blanked.forEach { if (out[it] != '\n') out.setCharAt(it, ' ') }
            index = next
        }
        return out.toString()
    }

    /** The span to blank and the index after the comment or literal starting at [index], or null for code. */
    private fun String.skippedAt(index: Int): Pair<IntRange, Int>? =
        when {
            startsWith("//", index) -> lineEndFrom(index).let { (index until it) to it }
            startsWith("/*", index) -> blockCommentEnd(index).let { (index until it) to it }
            startsWith(RAW_QUOTE, index) -> rawStringEnd(index).let { (index + 3 until it - 3) to it }
            this[index] == '"' || this[index] == '\'' -> quotedEnd(index).let { (index + 1 until it - 1) to it }
            else -> null
        }

    private fun String.rawStringEnd(start: Int): Int {
        val close = indexOf(RAW_QUOTE, start + 3)
        return if (close < 0) length else close + 3
    }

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

    private fun String.quotedEnd(start: Int): Int {
        val quote = this[start]
        var index = start + 1
        while (index < length && this[index] != quote && this[index] != '\n') {
            index += if (this[index] == '\\') 2 else 1
        }
        return minOf(length, index + 1)
    }

    private companion object {
        const val RAW_QUOTE = "\"\"\""
        val TEST_SOURCE_SETS = setOf("test", "testSupport", "testZapstore", "androidTest")
        val SEAM_DECLARATION = Regex("""\bfun\s+(?:<[^>]*>\s*)?(?:[\w.<>?]+\.)?\w+ForTest(?:s|ing)?\s*\(""")
        val SEAM_USE = Regex("""::\w+ForTest(?:s|ing)?\b|(?<!@)\b\w+ForTest(?:s|ing)?\s*[({]""")
    }
}
