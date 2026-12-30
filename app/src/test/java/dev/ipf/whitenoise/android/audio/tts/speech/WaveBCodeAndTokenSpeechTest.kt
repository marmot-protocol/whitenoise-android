package dev.ipf.whitenoise.android.audio.tts.speech

import dev.ipf.whitenoise.android.audio.tts.TtsTextRange
import dev.ipf.whitenoise.android.ui.MARKDOWN_SPEAKABLE_MAX_LENGTH
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/** Regression tests for Wave B code lexing, opaque token summaries, tech units, clocks, and segmentation. */
class WaveBCodeAndTokenSpeechTest {
    /** Verifies attached tech units, hex literals, 4K, scaled currency, and two-part versions in SpokenForms. */
    @Test
    fun spokenFormsNormalizesTechUnitsScaledCurrencyVersionsAndProtectsHex() {
        assertEquals("fifty milliseconds", spoken("50ms"))
        assertEquals("sixteen gigabytes", spoken("16GB"))
        assertEquals("4K", spoken("4K"))
        assertEquals("10am", spoken("10am"))
        assertEquals("64bit", spoken("64bit"))
        assertEquals("1080p", spoken("1080p"))
        assertEquals("\$50bn", spoken("\$50bn"))
        assertEquals("0x1A", spoken("0x1A"))
        assertEquals("fifty thousand dollars", spoken("\$50k"))
        assertEquals("two point five million dollars", spoken("\$2.5M"))
        assertEquals("v two point zero", spoken("v2.0"))
        assertEquals("one nine two point one six eight point one point one", spoken("192.168.1.1"))
        assertEquals("one seven two point one six point two five four point one", spoken("172.16.254.1"))
        assertEquals("two five five point two five five point two five five point zero", spoken("255.255.255.0"))
        assertEquals("one nine two point one six eight point one zero point one", spoken("192.168.10.1"))
        assertEquals("one two zero point zero point six zero nine nine point one zero nine", spoken("120.0.6099.109"))
        assertEquals("one hundred microseconds", spoken("100µs"))
        assertEquals("one hundred microseconds", spoken("100 µs"))
        assertEquals("one hundred microseconds", spoken("100 μs"))
        assertEquals("fifty microseconds", spoken("50us"))
        assertEquals("Book two us a room", spoken("Book 2 us a room"))
        assertEquals("for two us", spoken("for 2 us"))
        assertEquals("two hundred fifty nanoseconds", spoken("250ns"))
        assertEquals("five hundred twelve kibibytes", spoken("512KiB"))
        assertEquals("one hundred megabits per second", spoken("100Mbps"))
        assertEquals("two point four gigahertz", spoken("2.4GHz"))
        assertEquals("sixteen d p", spoken("16dp"))
        assertEquals("fourteen s p", spoken("14sp"))
        assertEquals("sixty frames per second", spoken("60fps"))
        assertEquals("twelve pixels", spoken("12px"))
        assertEquals("seven thousand two hundred r p m", spoken("7200rpm"))
    }

    /** Verifies whole-hour clock readings omit awkward "oh zero" while preserving noon, midnight, and oh-minutes. */
    @Test
    fun clockSpeechSpeaksWholeHoursNaturally() {
        assertEquals("five P M", spoken("5:00 PM"))
        assertEquals("nine A M", spoken("9:00 AM"))
        assertEquals("five P M", spoken("5:00 p.m."))
        assertEquals("five o'clock", spoken("5:00"))
        assertEquals("fourteen hundred", spoken("14:00"))
        assertEquals("noon", spoken("12:00 p.m."))
        assertEquals("midnight", spoken("12:00 a.m."))
        assertEquals("seven oh five A M", spoken("7:05 a.m."))
    }

    /** Verifies multi-line doc comments strip leading asterisks and never read slash-double-star as "slash power". */
    @Test
    fun multilineBlockCommentReadsNaturallyWithoutSlashPower() {
        val source = "/**\n * Computes the sum.\n * Returns total.\n */\nfun add(a: Int, b: Int) = a + b"
        val narrated = narrateCode(source, "kotlin")

        assertTrue(narrated.text.contains("comment"))
        assertTrue(narrated.text.contains("Computes the sum."))
        assertTrue(narrated.text.contains("Returns total."))
        assertFalse(narrated.text.contains("slash power", ignoreCase = true))
        assertFalse(narrated.text.contains("asterisk", ignoreCase = true))
    }

    /** Verifies Python triple-quoted docstrings narrate prose naturally instead of repeating "quote". */
    @Test
    fun pythonDocstringsNarrateAsProseWithoutRepeatedQuotes() {
        val source = "def greet():\n    \"\"\"\n    Greets the user, politely!\n    \"\"\"\n    return 1"
        val narrated = narrateCode(source, "python")

        assertTrue(narrated.text.contains("docstring"))
        assertTrue(narrated.text.contains("Greets the user, politely!"))
        assertFalse(narrated.text.contains("quote quote quote", ignoreCase = true))
        assertFalse(narrated.text.contains("exclamation mark", ignoreCase = true))
    }

    /** Verifies multi-line JS/TS template strings shield comment markers across lines until closing backtick. */
    @Test
    fun multilineTemplateStringPreventsFalseCommentsUntilClosed() {
        val source = "const msg = `hello\n// not a comment\n# also not` // real note"
        val narrated = narrateCode(source, "ts")

        assertTrue(narrated.text.contains("comment, real note"))
        assertTrue(narrated.text.contains("slash slash"))
        assertTrue(narrated.text.contains("hash"))
        assertEquals(1, Regex("\\bcomment,").findAll(narrated.text).count())
    }

    /** Verifies natural quoted strings in code read cleanly in Default mode and spell literally in LiteralCode mode. */
    @Test
    fun quotedNaturalStringReadsCleanlyInDefaultModeAndLiterallyInLiteralMode() {
        val source = "println(\"Hello, world!\")"
        val defaultText = narrateCode(source, "kotlin").text
        val literalText =
            CodeSpeech
                .narrate(
                    source,
                    CORPUS_LEAF_ID,
                    "kotlin",
                    SpeechRole.CodeBlock,
                    SpeechContext(Locale.US, mode = SpeechMode.LiteralCode),
                ).text

        assertTrue(defaultText.contains("Hello, world!"))
        assertFalse(defaultText.contains("comma", ignoreCase = true))
        assertFalse(defaultText.contains("exclamation mark", ignoreCase = true))
        assertTrue(literalText.contains("comma", ignoreCase = true))
        assertTrue(literalText.contains("exclamation mark", ignoreCase = true))
    }

    /** Verifies Rust lifetimes keep trailing comments audible while JS single-quoted strings stay protected. */
    @Test
    fun rustLifetimesAndJsSingleQuotedStringsRespectLanguageGrammar() {
        val rust = narrateCode("fn f<T: 'static>() {} // don't drop", "rust")
        assertTrue("expected comment in '${rust.text}'", rust.text.contains("comment, don't drop"))

        val js = narrateCode("a<'//not a comment'", "js")
        assertTrue("JS single-quoted string should read slash slash: '${js.text}'", js.text.contains("slash slash"))
        assertFalse("JS single-quoted string must not start a comment: '${js.text}'", js.text.contains("comment,"))
    }

    /** Verifies spaceless comments, shebangs, SQL comments, CLI flags, diffs, underscores, and plural acronyms. */
    @Test
    fun languageConstructsFlagsDiffsUnderscoresAndPluralAcronymsReadNaturally() {
        val spacelessSlash = narrateCode("x = 1 //TODO fix", "kotlin")
        assertTrue(spacelessSlash.text.contains("comment, TODO fix"))

        val spacelessHash = narrateCode("x = 1 #TODO fix", "python")
        assertTrue(spacelessHash.text.contains("comment, TODO fix"))

        val rustAttr = narrateCode("#[derive(Debug)]", "rust")
        assertFalse(rustAttr.text.contains("comment"))

        val cInclude = narrateCode("#include <stdio.h>", "c")
        assertFalse(cInclude.text.contains("comment"))

        val shebang = narrateCode("#!/usr/bin/env bash", "bash")
        assertTrue(shebang.text.contains("shebang"))

        val sql = narrateCode("SELECT * FROM users -- active only", "sql")
        assertTrue(sql.text.contains("comment, active only"))

        val cliFlag = narrateCode("git commit --amend --no-edit", "bash")
        assertTrue(cliFlag.text.contains("dash dash amend"))
        assertTrue(cliFlag.text.contains("dash dash no edit"))
        assertFalse(cliFlag.text.contains("decrement"))

        val diffSource = "--- a/Foo.kt\n+++ b/Foo.kt\n@@ -10,2 +12,3 @@\n-val x = 1\n+val x = 2"
        val diff = narrateCode(diffSource, "diff")
        assertTrue(diff.text.contains("old file"))
        assertTrue(diff.text.contains("new file"))
        assertTrue(diff.text.contains("hunk, line twelve"))
        assertTrue(diff.text.contains("removed"))
        assertTrue(diff.text.contains("added"))

        val numeric = narrateCode("val n = 1_000_000 + 0xFF_00", "kotlin")
        assertTrue(numeric.text.contains("one million"))
        assertTrue(numeric.text.contains("hex F F zero zero"))
        assertFalse(numeric.text.contains("underscore"))

        val acronyms = narrateCode("val userIDs = fetchURLs(HTTPServer)", "kotlin")
        assertTrue(acronyms.text.contains("user IDs"))
        assertTrue(acronyms.text.contains("fetch URLs"))
        assertTrue(acronyms.text.contains("HTTP Server"))
        assertFalse(acronyms.text.contains("UR Ls"))
        assertFalse(acronyms.text.contains("I Ds"))
    }

    /** Verifies opaque token summarizer covers Nostr bech32, UUID, long hex, and JWT/base64 only in Default mode. */
    @Test
    fun tokenSpeechSummarizerCondensesOpaqueTokensInDefaultModeOnly() {
        val defaultCtx = SpeechContext(Locale.US)
        val literalCtx = SpeechContext(Locale.US, mode = SpeechMode.LiteralCode)
        val fakeNpub = "npub1" + "q".repeat(54) + "a2c4"
        val uuid = "550e8400-e29b-41d4-a716-446655440000"
        val hexHash = "0xdeadbeef1234567890abcdef"
        val jwt =
            "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9." +
                "eyJzdWIiOiIxMjM0NTY3ODkwIn0." +
                "SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c"

        val npubSpoken = SpokenForms.verbalize("Key $fakeNpub ready.", CORPUS_LEAF_ID, defaultCtx)
        assertTrue(npubSpoken.text.contains("Nostr key ending in a two c four"))
        assertEquals(
            listOf(SpeechSourceSpan(CORPUS_LEAF_ID, 4, 4 + fakeNpub.length)),
            npubSpoken.replacementSourceSpans(CORPUS_LEAF_ID),
        )

        val uuidSpoken = SpokenForms.verbalize("Id $uuid ok.", CORPUS_LEAF_ID, defaultCtx)
        assertTrue(uuidSpoken.text.contains("U U I D ending in zero zero zero zero"))
        assertFalse(uuidSpoken.text.contains("billion"))

        val hexSpoken = narrateCode("val h = $hexHash", "kotlin")
        assertTrue(hexSpoken.text.contains("hex d e a d to c d e f"))

        val quotedHex = narrateCode("val hash = \"deadbeef1234567890abcdef\"", "kotlin")
        assertTrue(quotedHex.text.contains("hex d e a d to c d e f"))
        assertFalse(quotedHex.text.contains("deadbeef1234567890abcdef"))

        val jwtSpoken = SpokenForms.verbalize("Bearer $jwt", CORPUS_LEAF_ID, defaultCtx)
        assertTrue(jwtSpoken.text.contains("encoded token"))

        val paddedBase64 = SpokenForms.verbalize("Data SGVsbG8gd29ybGQgZnJvbSBiYXNlNjQ= ok", CORPUS_LEAF_ID, defaultCtx)
        assertTrue(paddedBase64.text.contains("encoded token"))

        val upperNpub = "NPUB1" + "Q".repeat(54) + "A2C4"
        val upperSpoken = SpokenForms.verbalize("Key $upperNpub ready.", CORPUS_LEAF_ID, defaultCtx)
        assertTrue(upperSpoken.text.contains("Nostr key ending in A two C four"))

        val camelCase = TokenSpeechSummarizer.summarize("MessageBubbleReplyPreviewMentionResolver1", defaultCtx)
        assertEquals(null, camelCase)
        assertEquals(null, TokenSpeechSummarizer.summarize(uuid, literalCtx))
        assertEquals(null, TokenSpeechSummarizer.summarize(fakeNpub, literalCtx))
    }

    /** Verifies dotted paths, camelCase identifiers, and operators are never misclassified as JWT or base64. */
    @Test
    fun dottedIdentifiersCamelCaseAndOperatorsAreNeverSummarizedAsEncodedTokens() {
        val ctx = SpeechContext(Locale.US)
        val dotted =
            listOf(
                "androidx.lifecycle.ViewModel",
                "activity.resources.configuration",
                "downloads.whitenoise.messenger",
            )
        dotted.forEach { symbol ->
            assertEquals("must not summarize $symbol", null, TokenSpeechSummarizer.summarize(symbol, ctx))
            val prose = SpokenForms.verbalize("See $symbol here.", CORPUS_LEAF_ID, ctx)
            assertFalse("prose must keep $symbol intact", prose.text.contains("encoded token"))
            assertTrue(prose.text.contains(symbol))
        }

        val assign = narrateCode("myV2ConfigurationSettings= \"ok\"", "kotlin")
        assertFalse(assign.text.contains("encoded token"))
        assertTrue(assign.text.contains("equals"))

        val equality = narrateCode("http2ConnectionPoolSizeMax== 0", "kotlin")
        assertFalse(equality.text.contains("encoded token"))
        assertTrue(equality.text.contains("equal to"))

        val camel = narrateCode("val m = Http2JsonRpcApiV2UrlMapId", "kotlin")
        assertFalse(camel.text.contains("encoded token"))
        assertTrue(camel.text.contains("Json"))

        val subtract = narrateCode("val diff = paymentAmount123-offsetValue1", "kotlin")
        assertFalse(subtract.text.contains("encoded token"))
        assertTrue(subtract.text.contains("minus"))

        val acronymCompare = narrateCode("if (getHTTP2UserURLMapById== 0)", "kotlin")
        assertFalse(acronymCompare.text.contains("encoded token"))
        assertTrue(acronymCompare.text.contains("get HTTP 2 User URL Map By Id"))
        assertTrue(acronymCompare.text.contains("equal to zero"))

        val acronymAssign = narrateCode("val x = getHTTP2UserURLMapById", "kotlin")
        assertFalse(acronymAssign.text.contains("encoded token"))
        assertTrue(acronymAssign.text.contains("get HTTP 2 User URL Map By Id"))
        assertEquals(null, TokenSpeechSummarizer.summarize("getHTTP2UserURLMapById==", ctx))
    }

    /** Verifies embedded-digit identifiers, genuine Base64 counterexamples, and late-failure backtracking safety. */
    @Test
    fun embeddedDigitIdentifiersGenuineBase64AndBacktrackingProbeClassifySafely() {
        val ctx = SpeechContext(Locale.US)
        val base64UrlCompare = narrateCode("if (base64urlTokenByUserId== 0)", "kotlin")
        assertFalse(base64UrlCompare.text.contains("encoded token"))
        assertTrue(base64UrlCompare.text.contains("equal to zero"))

        val utf8Assign = narrateCode("utf8bytesToHexUpperCase= \"ok\"", "kotlin")
        assertFalse(utf8Assign.text.contains("encoded token"))
        assertTrue(utf8Assign.text.contains("equals"))

        val genuinePadded = SpokenForms.verbalize("File c2FtcGxlIHRlc3QgZmlsZQ== ok", CORPUS_LEAF_ID, ctx)
        assertTrue("genuine padded Base64 must summarize", genuinePadded.text.contains("encoded token"))

        val genuineUnpadded = SpokenForms.verbalize("Key dvpov2IgzxcHgL7PcjyPcTXY ok", CORPUS_LEAF_ID, ctx)
        assertTrue("genuine unpadded Base64 must summarize", genuineUnpadded.text.contains("encoded token"))

        val probe = "a1" + "ABCsDef".repeat(14) + "X"
        assertEquals("encoded token", TokenSpeechSummarizer.summarize(probe, ctx))
        assertTrue(SpokenForms.verbalize(probe, CORPUS_LEAF_ID, ctx).text.contains("encoded token"))
        assertTrue(narrateCode(probe, "kotlin").text.isNotEmpty())

        val longIdentifier = "alpha1" + "ABCsDef".repeat(14) + "Word"
        assertEquals(null, TokenSpeechSummarizer.summarize(longIdentifier, ctx))
        assertTrue(SpokenForms.verbalize(longIdentifier, CORPUS_LEAF_ID, ctx).text.contains(longIdentifier))
    }

    /** Verifies a padded base64 token is a whole base64-alphabet run, at any length up to the spoken-text cap. */
    @Test
    fun paddedBase64TokensSpanWholeBase64AlphabetRuns() {
        val ctx = SpeechContext(Locale.US)
        val longToken = "aB1+".repeat(MARKDOWN_SPEAKABLE_MAX_LENGTH / 4 - 1) + "aB=="
        assertEquals("encoded token", SpokenForms.verbalize(longToken, CORPUS_LEAF_ID, ctx).text)
        assertEquals("encoded token", narrateCode(longToken, "kotlin").text)
        assertEquals("see encoded token now", spoken("see x+QUJDREVGR0hJSktMTU5PUFFS== now"))

        // The whole run is not a padded token, so its tail is not one either: the word rules read the base64 body and
        // the padding is spoken as written, where a match used to start after the slash and swallow it.
        assertEquals("see note/encoded token= now", spoken("see note/QUJDREVGR0hJSktMTU5PUFFSU1Q= now"))
        assertEquals(
            "see note slash encoded token equals now",
            narrateCode("see note/QUJDREVGR0hJSktMTU5PUFFSU1Q= now", "kotlin").text,
        )
    }

    /** Verifies a long base64-alphabet run is verbalized in linear time, so an attachment reads at once (#6384). */
    @Test
    fun base64AlphabetRunsVerbalizeInLinearTime() {
        val ctx = SpeechContext(Locale.US)
        val short = "aB1+".repeat(SHORT_RUN_CHARS / 4)
        val long = "aB1+".repeat(LONG_RUN_CHARS / 4)
        val verbalizeBoth = { source: String ->
            SpokenForms.verbalize(source, CORPUS_LEAF_ID, ctx)
            narrateCode(source, "kotlin")
        }
        val shortNanos = fastestNanos(SHORT_RUN_REPEATS) { verbalizeBoth(short) }
        val longNanos = fastestNanos(LONG_RUN_REPEATS) { verbalizeBoth(long) }
        val growth = longNanos.toDouble() / shortNanos

        assertTrue(
            "a ${LONG_RUN_CHARS / SHORT_RUN_CHARS}x longer run took ${"%.1f".format(growth)}x as long; " +
                "linear growth stays near ${LONG_RUN_CHARS / SHORT_RUN_CHARS}x, quadratic nears " +
                "${(LONG_RUN_CHARS / SHORT_RUN_CHARS).let { it * it }}x",
            growth < MAX_LINEAR_GROWTH,
        )
    }

    /** Verifies diff context block-comment opens, shell globs, Nix comments, and hash-language rules. */
    @Test
    fun diffContextBlockCommentsShellGlobsAndHashLanguageRulesStayHardened() {
        val diffSource = "--- a/Foo.kt\n+++ b/Foo.kt\n@@ -1,4 +1,4 @@\n /*\n-val x = 1\n+val x = 2\n */"
        val diff = narrateCode(diffSource, "diff")
        assertTrue("diff removed cue must survive context /*: '${diff.text}'", diff.text.contains("removed"))
        assertTrue("diff added cue must survive context /*: '${diff.text}'", diff.text.contains("added"))
        assertTrue(diff.text.contains("val x equals one"))
        assertTrue(diff.text.contains("val x equals two"))

        val shellGlob = narrateCode("ls a/* b/*/c", "shell")
        assertFalse("shell glob must not open a block comment: '${shellGlob.text}'", shellGlob.text.contains("comment"))

        val nixExpr = narrateCode("a // b /* merge */", "nix")
        assertTrue("nix // is an update operator, not a line comment", nixExpr.text.contains("slash slash"))
        assertTrue("nix supports /* ... */ block comments", nixExpr.text.contains("comment, merge"))

        val dualSlashLineLanguages = emptySet<String>()
        val unguardedSlashLine =
            CodeSyntaxRules.hashCommentLanguages - CodeSyntaxRules.noSlashLineCommentLanguages - dualSlashLineLanguages
        assertEquals(
            "every hash-comment language must disable // comments unless explicitly dual-comment",
            emptySet<String>(),
            unguardedSlashLine,
        )
        val hashWithBlockComments = setOf("nix")
        val unguardedBlock =
            CodeSyntaxRules.hashCommentLanguages - CodeSyntaxRules.noBlockCommentLanguages - hashWithBlockComments
        assertEquals(
            "every hash-comment language must disable /* */ comments unless explicitly allowed",
            emptySet<String>(),
            unguardedBlock,
        )
    }

    /** Verifies Kotlin raw triple-quoted strings do not trap following lines or open block comments inside them. */
    @Test
    fun kotlinTripleQuotedRawStringDoesNotMisclassifyFollowingCodeAsDocstring() {
        val source = "val query = \"\"\"\nSELECT /* raw */\n\"\"\".trimIndent()\nval count = items.size /* end */"
        val narrated = narrateCode(source, "kotlin")

        assertFalse(narrated.text.contains("docstring"))
        assertTrue(narrated.text.contains("count equals items dot size"))
        assertEquals(1, Regex("\\bcomment,").findAll(narrated.text).count())
    }

    /** Verifies trailing semicolons after prose strings absorb provenance and Python comments stay unfiltered. */
    @Test
    fun trailingSemicolonAfterProseStringIsAbsorbedAndPythonCommentsBypassDirectiveFilters() {
        val statement = "String message = \"Hello\";"
        val narrated = narrateCode(statement, "java")
        assertTrue(narrated.text.contains("String message equals quote, Hello"))
        assertFalse(narrated.text.contains("semicolon", ignoreCase = true))
        val semiOffset = statement.lastIndexOf(';')
        val covered =
            narrated.runs
                .flatMap(SpokenOriginRun::sources)
                .flatMap { it.start until it.end }
                .toSet()
        assertTrue("absorbed semicolon must retain provenance", semiOffset in covered)

        val pyInclude = narrateCode("x = 1 #include me", "python")
        assertTrue(pyInclude.text.contains("comment, include me"))

        val pyHex = narrateCode("color = 0 #ffffff", "py")
        assertTrue(pyHex.text.contains("comment, ffffff"))

        val shellGlob = narrateCode("cp build/* dist/\nnpm publish", null)
        assertFalse("unterminated /* glob must not enter BlockComment", shellGlob.text.contains("comment"))
        assertTrue(shellGlob.text.contains("npm publish"))
    }

    /** Verifies segmenter handles parenthesized abbreviations, closing parens, ellipses, and protected inline code. */
    @Test
    fun segmenterHandlesParenthesizedAbbreviationsEllipsesAndInlineCode() {
        val ctx = SpeechContext(Locale.US)
        val parenSource = "Use tools (e.g. git) daily. Next."
        val parenAbbrev = SpeechSentenceSegmenter.segment(parenSource, SpeechRole.Prose, ctx, "r1")
        assertEquals(2, parenAbbrev.size)
        assertEquals("Use tools (e.g. git) daily.", parenSource.slice(parenAbbrev[0]))

        val closingSource = "Done (really.) Next."
        val closingParen = SpeechSentenceSegmenter.segment(closingSource, SpeechRole.Prose, ctx, "r1")
        assertEquals(2, closingParen.size)
        assertEquals("Done (really.)", closingSource.slice(closingParen[0]))

        val ellipsisLower = SpeechSentenceSegmenter.segment("Wait... what happened?", SpeechRole.Prose, ctx, "r1")
        assertEquals(1, ellipsisLower.size)
        val ellipsisUpper = SpeechSentenceSegmenter.segment("Wait... Then leave.", SpeechRole.Prose, ctx, "r1")
        assertEquals(2, ellipsisUpper.size)

        val newAbbrevs =
            SpeechSentenceSegmenter.segment(
                "Compare A vs. B in fig. 2, approx. 50ms, apples, etc. are fine.",
                SpeechRole.Prose,
                ctx,
                "r1",
            )
        assertEquals(1, newAbbrevs.size)

        val inlineCodeOnly = SpeechSentenceSegmenter.segment("config.toml", SpeechRole.InlineCode, ctx, "r1")
        assertEquals(1, inlineCodeOnly.size)

        val protectedInGerman =
            SpeechSentenceSegmenter.segment(
                "Bearbeite config.toml jetzt.",
                SpeechRole.Prose,
                SpeechContext(Locale.GERMAN),
                "r1",
                protectedRanges = listOf(TtsTextRange(10, 21)),
            )
        assertEquals(1, protectedInGerman.size)
    }

    private fun spoken(input: String): String {
        val verbalized = SpokenForms.verbalize(input, CORPUS_LEAF_ID, SpeechContext(Locale.US))
        return spokenCoreOf(verbalized.text)
    }

    private fun narrateCode(
        source: String,
        languageTag: String?,
    ): VerbalizedText {
        val ctx = SpeechContext(Locale.US)
        return CodeSpeech.narrate(source, CORPUS_LEAF_ID, languageTag, SpeechRole.CodeBlock, ctx)
    }

    private fun String.slice(sentence: SpeechSentence): String = substring(sentence.source.start, sentence.source.end)

    /** Runs [block] [repeats] times and returns the fastest run, which discards warm-up and pauses. */
    private fun fastestNanos(
        repeats: Int,
        block: () -> Unit,
    ): Long =
        (1..repeats).minOf {
            val started = System.nanoTime()
            block()
            System.nanoTime() - started
        }

    private companion object {
        const val SHORT_RUN_CHARS = 1_000
        const val LONG_RUN_CHARS = 16_000
        const val SHORT_RUN_REPEATS = 5
        const val LONG_RUN_REPEATS = 3

        // A 16x longer run: linear scanning measures about 16x, the old quadratic scan over 200x.
        const val MAX_LINEAR_GROWTH = 64.0
    }
}
