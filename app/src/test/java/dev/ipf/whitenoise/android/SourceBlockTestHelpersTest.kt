package dev.ipf.whitenoise.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceBlockTestHelpersTest {
    @Test
    fun functionBodySkipsBracesInsideTriviaAfterParameters() {
        val source =
            """
            fun sample() /* { ignored } */
                // { also ignored }
                @Suppress("{ ignored in string }")
                { return "body" }
            """.trimIndent()

        assertEquals("{ return \"body\" }", source.functionBody("sample"))
    }

    /** Braces inside nested comments, raw strings, char and escaped string literals must not end or extend the body. */
    @Test
    fun functionBodyHandlesNestedCommentsTripleStringsAndCharLiterals() {
        val source =
            """
            fun Owner.nested(brace: Char = '}') {
                /* outer /* { inner } */ } */
                val raw = ${"\"\"\""}} not closing ${"\"\"\""}
                val ch = '}'
                val escaped = "\"}\""
                return raw + ch + escaped
            }
            fun trailing() = Unit
            """.trimIndent()

        val body = source.functionBody("nested")
        assertTrue(body.contains("return raw + ch + escaped"))
        assertTrue("trailing" !in body)
    }

    /**
     * A missing function, an expression body and an unterminated body each throw instead of returning a partial
     * slice.
     */
    @Test
    fun functionBodyFailsClosedOnMissingOrBrokenDeclarations() {
        assertThrows(IllegalStateException::class.java) {
            "fun other() { return Unit }".functionBody("moved")
        }
        assertThrows(IllegalArgumentException::class.java) {
            "fun expressionOnly(x: Int) = x + 1".functionBody("expressionOnly")
        }
        assertThrows(IllegalStateException::class.java) {
            "fun unterminated() { val x = 1".functionBody("unterminated")
        }
    }

    /** Ensures a property helper excludes declarations following the initializer call. */
    @Test
    fun propertyInitializerCallStopsAtItsBalancedArgumentList() {
        val source =
            """
            private val recovery =
                Coordinator(
                    shouldContinue = { value != ")" },
                    note = "ignored ) in string",
                )
            private val unrelated = true
            """.trimIndent()

        assertEquals(
            """
            (
                    shouldContinue = { value != ")" },
                    note = "ignored ) in string",
                )
            """.trimIndent(),
            source.propertyInitializerCall("recovery"),
        )
    }

    /** A missing property, an initializer without a call and an unbalanced argument list each throw. */
    @Test
    fun propertyInitializerCallFailsClosedOnMissingOrUnbalancedProperty() {
        assertThrows(IllegalStateException::class.java) {
            "private val other = Factory(1)".propertyInitializerCall("missing")
        }
        assertThrows(IllegalArgumentException::class.java) {
            "private val noCall = 42".propertyInitializerCall("noCall")
        }
        assertThrows(IllegalStateException::class.java) {
            "private val broken = Factory(1, 2".propertyInitializerCall("broken")
        }
    }

    /** Picks the requested occurrence, and absent, out-of-range, negative or empty markers throw. */
    @Test
    fun requiredSectionExtractsOccurrenceAndFailsClosedOnMissingMarkers() {
        val source = "alpha [first] end alpha [second] end"

        assertEquals("alpha [first] ", source.requiredSection("alpha", "end"))
        assertEquals("alpha [second] ", source.requiredSection("alpha", "end", occurrence = 1))

        assertThrows(IllegalArgumentException::class.java) {
            source.requiredSection("missing", "end")
        }
        assertThrows(IllegalArgumentException::class.java) {
            source.requiredSection("alpha", "missingEnd")
        }
        assertThrows(IllegalArgumentException::class.java) {
            source.requiredSection("alpha", "end", occurrence = 2)
        }
        assertThrows(IllegalArgumentException::class.java) {
            source.requiredSection("alpha", "end", occurrence = -1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            source.requiredSection("", "end")
        }
    }

    /**
     * Braces in comments and strings are skipped, a brace-ending marker is handled, and a missing marker,
     * unbalanced block or empty marker throws.
     */
    @Test
    fun bracedBlockAfterRespectsTriviaAndFailsClosed() {
        val source =
            """
            gate.read /* { fake } */ {
                val literal = "}"
                runWork()
            }
            afterGate()
            """.trimIndent()

        val body = source.bracedBlockAfter("gate.read")
        assertTrue(body.startsWith("{") && body.endsWith("}"))
        assertTrue("runWork()" in body && "afterGate()" !in body)

        val withHeader = source.bracedBlockAfter("gate.read", includeMarker = true)
        assertTrue(withHeader.startsWith("gate.read") && "runWork()" in withHeader && "afterGate()" !in withHeader)

        val braceMarker = "synchronized(lock) { val x = \"}\" }\noutside()"
        assertEquals("{ val x = \"}\" }", braceMarker.bracedBlockAfter("synchronized(lock) {"))
        assertEquals(
            "synchronized(lock) { val x = \"}\" }",
            braceMarker.bracedBlockAfter("synchronized(lock) {", includeMarker = true),
        )

        assertThrows(IllegalArgumentException::class.java) {
            source.bracedBlockAfter("missingGate {")
        }
        assertThrows(IllegalStateException::class.java) {
            "gate.read { unbalanced()".bracedBlockAfter("gate.read {")
        }
        assertThrows(IllegalArgumentException::class.java) {
            source.bracedBlockAfter("")
        }
    }

    /** Resolvers find real main files and throw for a missing source or repository path rather than reading nothing. */
    @Test
    fun sourceResolversFindMainFilesAndFailClosedWhenMissing() {
        assertTrue(mainSourceFile("MainActivity.kt").isFile)
        assertTrue(mainKotlinFiles("state").any { it.name == "AppState.kt" })
        assertTrue(repositoryFile(INVARIANT_GATE_REGISTRY_PATH).isFile)

        assertThrows(IllegalStateException::class.java) {
            mainSourceFile("does/not/Exist.kt")
        }
        assertThrows(IllegalStateException::class.java) {
            repositoryFile("does/not/exist.txt")
        }
    }

    /**
     * Keeps `ConversationController.kt` from growing back. New conversation work belongs in the matching
     * `ConversationController<Topic>.kt` extension file, or a new one for a new topic. Lower
     * [CONVERSATION_CONTROLLER_MAX_LINES] when a change shrinks the file.
     */
    @Test
    fun conversationControllerClassFileDoesNotGrow() {
        val classFile = conversationControllerFiles().first()
        assertEquals("ConversationController.kt", classFile.name)
        assertTrue("Expected ConversationController topic files", conversationControllerFiles().size > 1)
        val lines =
            classFile
                .readText()
                .trimEnd()
                .lines()
                .size
        assertTrue(
            "ConversationController.kt has $lines lines (limit $CONVERSATION_CONTROLLER_MAX_LINES). Move new " +
                "work into a ConversationController<Topic>.kt extension file instead of growing the class.",
            lines <= CONVERSATION_CONTROLLER_MAX_LINES,
        )
    }

    private companion object {
        const val CONVERSATION_CONTROLLER_MAX_LINES = 4_073
    }
}
