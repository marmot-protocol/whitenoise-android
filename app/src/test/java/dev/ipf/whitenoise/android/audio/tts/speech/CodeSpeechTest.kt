package dev.ipf.whitenoise.android.audio.tts.speech

import dev.ipf.whitenoise.android.appModuleFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * Code has its own speech role: prose date/money rules never apply, and no
 * code block is silently skipped.
 */
class CodeSpeechTest {
    @Test
    fun identifierBoundariesAndAssignmentAreAudibleWithoutInventingCurrency() {
        val narration = narrate("val totalPrice = 12.50")

        assertTrue(narration.text.contains("total", ignoreCase = true))
        assertTrue(narration.text.contains("price", ignoreCase = true))
        assertTrue(narration.text.contains("equals", ignoreCase = true))
        assertTrue(narration.text.contains("twelve point five zero", ignoreCase = true))
        assertFalse(narration.text.contains("dollars", ignoreCase = true))
    }

    @Test
    fun snakeCaseAndMemberAccessKeepTheirBoundaries() {
        val narration = narrate("client.sendMessage(user_id)", role = SpeechRole.InlineCode)

        listOf("client", "dot", "send", "message", "user", "id").forEach { fragment ->
            assertTrue("expected '$fragment' in '${narration.text}'", narration.text.contains(fragment, true))
        }
        assertTrue(narration.text.contains("parenthes", ignoreCase = true))
    }

    @Test
    fun aDollarLiteralInCodeIsNotProse() {
        val narration = narrate("echo \"\$5\"")

        assertTrue(narration.text.contains("dollar", ignoreCase = true))
        assertTrue(narration.text.contains("five", ignoreCase = true))
        assertFalse(narration.text.contains("five dollars", ignoreCase = true))
    }

    @Test
    fun aDateShapedExpressionInCodeReadsItsOperators() {
        val narration = narrate("2026-05-09", role = SpeechRole.InlineCode)

        assertEquals(2, Regex("minus", RegexOption.IGNORE_CASE).findAll(narration.text).count())
        assertFalse(narration.text.contains("May", ignoreCase = true))
    }

    @Test
    fun aDateShapedStringLiteralStaysAQuotedLiteral() {
        val narration = narrate("date = \"2026-09-08\"")

        assertTrue(narration.text.contains("string", ignoreCase = true) || narration.text.contains("quote", true))
        assertFalse(narration.text.contains("September", ignoreCase = true))
    }

    @Test
    fun longestOperatorMatchWinsAndNoSyntaxIsDropped() {
        val narration = narrate("if (x != 0 && y <= 10) { y++; }")

        listOf("not equal", "and", "less than or equal", "increment").forEach { fragment ->
            assertTrue("expected '$fragment' in '${narration.text}'", narration.text.contains(fragment, true))
        }
        assertFalse(
            "'!=' must not degrade into a bare equality",
            narration.text.contains("equals zero", ignoreCase = true),
        )
    }

    @Test
    fun hexAndBinaryLiteralsKeepTheirBaseLabelAndLeadingZeros() {
        val narration = narrate("0x0F + 0b01")

        assertTrue(narration.text.contains("hex", ignoreCase = true))
        assertTrue(narration.text.contains("binary", ignoreCase = true))
        assertTrue(narration.text.contains("zero", ignoreCase = true))
        assertTrue(narration.text.contains("plus", ignoreCase = true))
    }

    @Test
    fun lineBoundariesAndIndentChangesAreAnnouncedWithoutVoicingEverySpace() {
        val narration = narrate("if ready:\n    send()\nstop()")

        assertTrue(narration.text.contains("indent", ignoreCase = true))
        assertTrue(narration.text.contains("dedent", ignoreCase = true) || narration.text.contains("outdent", true))
        assertFalse(narration.text.contains("space space", ignoreCase = true))
    }

    @Test
    fun everyCodeLineIsANavigableUnitWithProvenance() {
        val source = "if ready:\n    send()\nstop()"

        val narration = narrate(source)

        assertEquals(
            "every narrated character must trace back to code or be explicitly synthetic",
            emptyList<SpokenOriginRun>(),
            narration.runs.filter { it.kind != SpeechMappingKind.Synthetic && it.sources.isEmpty() },
        )
        val covered = narration.identitySourceOffsets(CORPUS_LEAF_ID) + narration.replacementOffsets()
        assertTrue(
            "the final line must be narrated",
            covered.containsAll((source.indexOf("stop") until source.length).toList()),
        )
    }

    @Test
    fun literalModeSpellsExactCharactersAndDefaultModeDoesNot() {
        val source = "y++;"

        val default = narrate(source)
        val literal =
            CodeSpeech.narrate(
                source = source,
                leafId = CORPUS_LEAF_ID,
                languageTag = null,
                role = SpeechRole.CodeBlock,
                context = SpeechContext(voiceLocale = Locale.US, mode = SpeechMode.LiteralCode),
            )

        assertTrue(literal.text.contains("semicolon", ignoreCase = true))
        assertFalse(
            "literal mode must not be the default reading",
            default.text == literal.text,
        )
    }

    @Test
    fun anUnknownLanguageUsesTheGenericLexerInSourceOrder() {
        val narration =
            CodeSpeech.narrate(
                source = "fn main() { 42 }",
                leafId = CORPUS_LEAF_ID,
                languageTag = "some-unknown-language",
                role = SpeechRole.CodeBlock,
                context = SpeechContext(voiceLocale = Locale.US),
            )

        assertTrue(narration.text.contains("main", ignoreCase = true))
        assertTrue(narration.text.contains("forty-two", ignoreCase = true))
    }

    @Test
    fun compoundOperatorsCommentsDigitIdentifiersAndTrailingSemicolonsReadNaturally() {
        val operators = narrate("const ok = a === b && c !== d && user?.name ?? x;")
        assertTrue(operators.text.contains("strictly equal", ignoreCase = true))
        assertTrue(operators.text.contains("strictly not equal", ignoreCase = true))
        assertTrue(operators.text.contains("safe dot", ignoreCase = true))
        assertTrue(operators.text.contains("null coalesce", ignoreCase = true))
        assertFalse(operators.text.contains("equal to equals", ignoreCase = true))
        assertFalse(operators.text.contains("semicolon", ignoreCase = true))

        val commented = narrate("// Check user2Id readiness\nval out = base64Decode(http2Client);")
        assertTrue(commented.text.contains("comment, Check user2Id readiness"))
        assertFalse(commented.text.contains("slash slash", ignoreCase = true))
        assertTrue(commented.text.contains("base 64 Decode"))
        assertTrue(commented.text.contains("http 2 Client"))

        val urlLine = narrate("curl -s https://api.example.com/v2/status")
        assertFalse("URL double slash must not become a comment", urlLine.text.contains("comment", ignoreCase = true))
    }

    @Test
    fun blockCommentsHashCommentsPythonDivisionAndBlankLinesPreserveProvenance() {
        val block = narrate("val x = 1 /* keep */")
        assertTrue(block.text.contains("comment, keep"))
        val closeStart = "val x = 1 /* keep */".indexOf("*/")
        val covered = block.identitySourceOffsets(CORPUS_LEAF_ID) + block.replacementOffsets()
        assertTrue("closing */ must retain provenance", covered.containsAll(listOf(closeStart, closeStart + 1)))

        val pythonDiv = narrate("mid = (lo + hi) // 2", languageTag = "python")
        assertFalse("Python floor division is not a comment", pythonDiv.text.contains("comment", ignoreCase = true))

        val hashComment = narrate("x = 1 # note", languageTag = "python")
        assertTrue(hashComment.text.contains("comment, note"))

        val backtick = narrate("const s = `a\\` // literal text`", languageTag = "ts")
        assertFalse(backtick.text.contains("comment", ignoreCase = true))
        assertTrue(backtick.text.contains("slash slash", ignoreCase = true))

        val rustLifetime = narrate("fn f(x: &'static str, y: &'static str) {} // note", languageTag = "rust")
        assertTrue(rustLifetime.text.contains("comment, note"))

        val blankInsideIndent = narrate("if ready:\n    a()\n\n    b()\nstop()")
        assertEquals(1, Regex("\\bIndent\\b").findAll(blankInsideIndent.text).count())
        assertEquals(1, Regex("\\bDedent\\b").findAll(blankInsideIndent.text).count())

        assertEquals(4, CodeSpeech.indentWidth("  \t"))
    }

    @Test
    fun unicodeTokensAndCommentsWorkWithoutJvmOnlyRegexFlags() {
        assertNoJvmOnlyRegexFlagsInCompiledSpeechPatterns()
        assertNoJvmOnlyRegexFlagsInProductionSources()

        val source = "val café\u00A0=\u00A0λ\u00A0→\u00A0🔥 // naïve\u00A0café\u00A0λ"
        val narration = narrate(source)

        assertTrue(narration.text.contains("café equals λ → 🔥"))
        assertTrue(narration.text.contains("comment, naïve café λ"))
        assertFalse(narration.text.contains('\u00A0'))

        val identityOffsets = narration.identitySourceOffsets(CORPUS_LEAF_ID)
        val commentNaiveStart = source.indexOf("naïve")
        val commentCafeStart = source.lastIndexOf("café")
        val commentNbsp = commentNaiveStart + "naïve".length
        assertTrue(identityOffsets.containsAll((commentNaiveStart until commentNbsp).toList()))
        assertTrue(identityOffsets.containsAll((commentCafeStart until commentCafeStart + "café".length).toList()))
        assertFalse(identityOffsets.contains(commentNbsp))

        val replacementOffsets = narration.replacementOffsets()
        val arrowIndex = source.indexOf('→')
        val fireIndex = source.indexOf("🔥")
        val codeNbsp = source.indexOf('\u00A0')
        assertTrue(replacementOffsets.contains(arrowIndex))
        assertTrue(replacementOffsets.containsAll((fireIndex until fireIndex + "🔥".length).toList()))
        assertFalse(replacementOffsets.contains(codeNbsp))
    }

    @Test
    fun nonEnglishCodeBlockPreparationPreservesLiteralLocaleSupport() {
        val result =
            SpeechPreparation.prepare(
                SpeechPreparationRequest(
                    messageIdHex = "m1",
                    sourceRevisionId = "rev1",
                    runs = listOf(SpeechSourceRun("b0/code", "if x:\n    run()", SpeechRole.CodeBlock)),
                    context = SpeechContext(voiceLocale = Locale.GERMAN),
                ),
            ) as SpeechPreparationResult.Complete
        assertTrue(
            result.message.sentences.none {
                it.utterance.engineText.contains("Indent", ignoreCase = true)
            },
        )
    }

    private fun assertNoJvmOnlyRegexFlagsInCompiledSpeechPatterns() {
        val speechHolders =
            listOf<Any>(
                CodeSpeech,
                CodeSegmentNarrator,
                CodeBlockLexer,
                CodeSyntaxRules,
                SpokenForms,
                TokenSpeechSummarizer,
                ClockSpeech,
            )
        val regexPatterns =
            speechHolders.flatMap { holder ->
                holder::class.java.declaredFields
                    .filter { Regex::class.java.isAssignableFrom(it.type) }
                    .map { field ->
                        field.isAccessible = true
                        (field.get(holder) as Regex).pattern
                    }
            }
        assertTrue(regexPatterns.isNotEmpty())
        assertTrue(
            "Compiled TTS speech regexes must avoid JVM-only (?U) flag unsupported by Android ICU",
            regexPatterns.none { Regex("\\(\\?[a-zA-Z-]*U").containsMatchIn(it) },
        )
    }

    private fun assertNoJvmOnlyRegexFlagsInProductionSources() {
        val srcRoot = appModuleFile("src")
        val jvmOnlyRegexFlag = Regex("\\(\\?[a-zA-Z-]*U|\\bUNICODE_CHARACTER_CLASS\\b")
        val blockComments = Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL)
        val lineComments = Regex("//[^\\n]*")
        val productionRoots =
            srcRoot
                .listFiles()
                .orEmpty()
                .filter { it.isDirectory && !it.name.contains("test", ignoreCase = true) }
        val kotlinFiles =
            productionRoots.flatMap { root ->
                root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
            }
        assertTrue("expected production Kotlin sources under ${srcRoot.path}", kotlinFiles.isNotEmpty())
        val offenders =
            kotlinFiles.filter { file ->
                val withoutComments = file.readText().replace(blockComments, "").replace(lineComments, "")
                jvmOnlyRegexFlag.containsMatchIn(withoutComments)
            }
        assertEquals(
            "Production Kotlin sources must avoid JVM-only (?U) / UNICODE_CHARACTER_CLASS flags",
            emptyList<String>(),
            offenders.map { it.relativeTo(srcRoot).path },
        )
    }

    private fun narrate(
        source: String,
        role: SpeechRole = SpeechRole.CodeBlock,
        languageTag: String? = null,
    ): VerbalizedText =
        CodeSpeech.narrate(
            source = source,
            leafId = CORPUS_LEAF_ID,
            languageTag = languageTag,
            role = role,
            context = SpeechContext(voiceLocale = Locale.US),
        )

    private fun VerbalizedText.replacementOffsets(): Set<Int> =
        replacementSourceSpans(CORPUS_LEAF_ID)
            .flatMap {
                it.start until
                    it.end
            }.toSet()
}
