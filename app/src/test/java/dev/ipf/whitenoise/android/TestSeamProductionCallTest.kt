package dev.ipf.whitenoise.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Test seams named `*ForTest` or `*ForTests`, such as `NotificationPostPacer.setUnpacedForTests`, change behavior for
 * tests only. Production code under `src/main` never calls or references one; a seam may only delegate to another
 * seam from its own body.
 */
class TestSeamProductionCallTest {
    @Test
    fun productionNeverCallsATestSeam() {
        val main = appModuleFile("src/main")
        val calls =
            main
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .sortedBy { it.path }
                .flatMap { file -> seamUsesIn(file.readText()).map { "${file.relativeTo(main)}: $it" } }
                .toList()
        assertTrue("Production code uses a test-only seam:\n" + calls.joinToString("\n"), calls.isEmpty())
    }

    /** The scan reports calls and references, but not declarations, seam bodies or comments. */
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
            fun post() {
                pacer.setUnpacedForTests(true)
                run(::resetForTest)
            }
            """.trimIndent()
        assertEquals(listOf("setUnpacedForTests(", "::resetForTest"), seamUsesIn(source))
    }

    private fun seamUsesIn(source: String): List<String> {
        val code = source.replace(COMMENT, " ")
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

    private companion object {
        val COMMENT = Regex("""/\*[\s\S]*?\*/|//[^\n]*""")
        val SEAM_DECLARATION = Regex("""\bfun\s+(?:<[^>]*>\s*)?(?:[\w.<>?]+\.)?\w+ForTests?\s*\(""")
        val SEAM_USE = Regex("""::\w+ForTests?\b|\b\w+ForTests?\s*[({]""")
    }
}
