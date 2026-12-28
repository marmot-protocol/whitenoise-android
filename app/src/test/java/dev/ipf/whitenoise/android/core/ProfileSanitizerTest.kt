package dev.ipf.whitenoise.android.core

import dev.ipf.whitenoise.android.ui.isOpenableMarkdownLink
import dev.ipf.whitenoise.android.ui.markdownSafeDisplayText
import dev.ipf.whitenoise.android.ui.previewTake
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import kotlin.random.Random

class ProfileSanitizerTest {
    @Test
    fun displayNamesCollapseWhitespaceAndStripUnsafeCharacters() {
        val raw = " Alice\n\u202E Admin \u200B "

        assertEquals("Alice Admin", ProfileSanitizer.displayName(raw))
    }

    @Test
    fun displayNamesFoldFullwidthAndCompatibilityHomoglyphs() {
        // NFKC folds fullwidth/compatibility look-alikes so a spoofed
        // "Ａdmin" / "ﬁnance" can't masquerade as the canonical form.
        assertEquals("Admin", ProfileSanitizer.displayName("Ａｄｍｉｎ")) // fullwidth "Admin"
        assertEquals("finance", ProfileSanitizer.displayName("ﬁnance")) // ﬁ ligature
    }

    /** Keeps picker emoji intact while folding the surrounding text and explicit text forms. */
    @Test
    fun displayNamesPreserveEmojiThatHaveCompatibilityMappings() {
        val emoji = "‼️ ⁉️ ™️ ℹ️ Ⓜ️ ㊗️ ㊙️ 🈂️ 🈷️ 🈁 🈚 🈯 🈲 🈳 🈴 🈵 🈶 🈸 🈹 🈺 🉐 🉑"
        for (glyph in emoji.split(' ')) {
            assertEquals(glyph, ProfileSanitizer.displayName(glyph))
            assertEquals("Alex $glyph Office", ProfileSanitizer.displayName("Ａlex $glyph Ｏﬃce"))
        }
        assertEquals("Ⓜ️🉐", ProfileSanitizer.displayName(" \u202EⓂ️🉐\u200B "))
        assertEquals("TM M i", ProfileSanitizer.displayName("™ Ⓜ ℹ"))
    }

    /** Keeps save and read consistent when filtering exposes an explicit text selector. */
    @Test
    fun displayNamesFoldTextPresentationAfterFiltering() {
        for (raw in listOf("🈚\uFE0E", "🈚\u200B\uFE0E", "🈚\u2800\uFE0E")) {
            val saved = ProfileSanitizer.displayName(raw)
            assertEquals("無\uFE0E", saved)
            assertEquals(saved, ProfileSanitizer.displayName(saved))
        }
    }

    /** Truncates without splitting an emoji or leaving a trailing space that the next read will remove. */
    @Test
    fun displayNameLimitKeepsCompatibilityEmojiWhole() {
        val prefix = "A".repeat(79)
        assertEquals(prefix, ProfileSanitizer.displayName(prefix + "Ⓜ️"))
        assertEquals(prefix, ProfileSanitizer.displayName(prefix + "🈂️"))
        assertEquals(prefix + "🉐", ProfileSanitizer.displayName(prefix + "🉐"))

        val separatedPrefix = "A".repeat(78)
        for (glyph in listOf("Ⓜ️", "🈂️")) {
            val saved = ProfileSanitizer.displayName("$separatedPrefix $glyph")
            assertEquals(separatedPrefix, saved)
            assertEquals(saved, ProfileSanitizer.displayName(saved))
        }
        val savedAtSpace = ProfileSanitizer.displayName("$separatedPrefix🈁 X")
        assertEquals("$separatedPrefix🈁", savedAtSpace)
        assertEquals(savedAtSpace, ProfileSanitizer.displayName(savedAtSpace))
    }

    @Test
    fun displayNamesStripExtraInvisibleFormatCharsButKeepEmojiJoiners() {
        // Soft hyphen / word joiner / invisible operators are spoofing noise.
        assertEquals("Alice", ProfileSanitizer.displayName("Al­i⁠ce"))
        // ZWJ emoji sequence (man + ZWJ + laptop) must survive intact.
        val zwjEmoji = "👨‍💻"
        assertEquals(zwjEmoji, ProfileSanitizer.displayName(zwjEmoji))
    }

    @Test
    fun displayNamesStripCombiningJoinerAndInvisibleMathChars() {
        // Combining grapheme joiner (U+034F), Mongolian vowel separator
        // (U+180E), and the invisible math operators (U+2061..U+2064) are all
        // default-ignorable padding the sanitizer must remove.
        assertEquals("Alice", ProfileSanitizer.displayName("A͏l᠎i⁡c⁤e"))
    }

    @Test
    fun displayNamesCapCombiningMarksPerBaseCharacter() {
        // One base letter plus a long run of Mn accents is 80 code points and
        // passes safeTake, but must not render as an unbounded Zalgo cluster.
        val combiningAcute = "\u0301"
        val zalgo = "A" + combiningAcute.repeat(79)
        val cappedStripUnsafe = "A" + combiningAcute.repeat(4)
        // displayName applies NFKC first, folding A+acute to Á before capping.
        val cappedDisplayName = "\u00C1" + combiningAcute.repeat(4)

        assertEquals(cappedDisplayName, ProfileSanitizer.displayName(zalgo))
        assertEquals(cappedStripUnsafe, ProfileSanitizer.stripUnsafe(zalgo))

        // Enclosing marks (Me) are also combining marks; cap them the same way.
        val enclosingCircle = "\u20DD"
        val enclosingZalgo = "A" + enclosingCircle.repeat(79)
        val cappedEnclosing = "A" + enclosingCircle.repeat(4)
        assertEquals(cappedEnclosing, ProfileSanitizer.displayName(enclosingZalgo))
        assertEquals(cappedEnclosing, ProfileSanitizer.stripUnsafe(enclosingZalgo))

        // ZWJ/ZWNJ are preserved for emoji and script shaping, but they are not
        // visual base characters and must not reset the mark budget.
        val joinerBypass = "A" + combiningAcute.repeat(4) + "\u200D" + combiningAcute.repeat(4)
        assertEquals(cappedStripUnsafe + "\u200D", ProfileSanitizer.stripUnsafe(joinerBypass))
    }

    @Test
    fun stripUnsafeRemovesSupplementaryPlaneFormatCharacters() {
        val tagSmallA = String(Character.toChars(0xE0061))
        val variationSelector = String(Character.toChars(0xE0101))

        assertEquals("Alice", ProfileSanitizer.displayName("A${tagSmallA}li${variationSelector}ce"))
    }

    @Test
    fun displayNamesMadeOnlyOfInvisibleFillersAreNull() {
        listOf("\u115F", "\u1160", "\u3164", "\uFFA0", "\u2800").forEach {
            assertNull(ProfileSanitizer.displayName(it))
            assertNull(ProfileSanitizer.displayName(it.repeat(5)))
        }
        assertNull(ProfileSanitizer.displayName(" \u3164\u2800 \uFFA0\u115F\u1160 "))
    }

    @Test
    fun displayNamesDropInvisibleFillersFromMixedNames() {
        assertEquals("Alice", ProfileSanitizer.displayName("Al\u3164ice\u2800"))
        assertEquals("Alice Bob", ProfileSanitizer.displayName("Alice \u3164 \u2800Bob\uFFA0"))
        assertEquals("Ab", ProfileSanitizer.displayName("A\u115F\u1160b"))
    }

    @Test
    fun messageTextKeepsBrailleAndJamo() {
        val text = "\u2800 \u115F\u1160 \u3164\uFFA0 \u2801 \u1100\u1161"
        assertEquals(text, ProfileSanitizer.stripUnsafe(text))
        assertEquals(text, ProfileSanitizer.messageBody(text))
    }

    @Test
    fun androidOwnedImageUrlsOnlyAllowPublicHttpsUrlsWithHosts() {
        assertEquals(
            "https://example.com/avatar.png",
            ProfileSanitizer.androidOwnedHttpsImageUrl(" https://example.com/avatar.png "),
        )
        assertNull(ProfileSanitizer.androidOwnedHttpsImageUrl("http://example.com/avatar.png"))
        assertNull(ProfileSanitizer.androidOwnedHttpsImageUrl("data:image/png;base64,abc"))
        assertNull(ProfileSanitizer.androidOwnedHttpsImageUrl("file:///tmp/avatar.png"))
        assertNull(ProfileSanitizer.androidOwnedHttpsImageUrl("https:///missing-host.png"))
        assertNull(ProfileSanitizer.androidOwnedHttpsImageUrl("https://127.0.0.1/avatar.png"))
        assertNull(ProfileSanitizer.androidOwnedHttpsImageUrl("https://192.168.1.1/avatar.png"))
        assertNull(ProfileSanitizer.androidOwnedHttpsImageUrl("https://localhost/avatar.png"))
    }

    @Test
    fun protocolImageUrlsAreOnlyNormalizedBeforeMdk() {
        // Android must not duplicate MDK's scheme, authority, host, port, DNS,
        // redirect, or size policy for URLs read from protocol state.
        assertEquals(
            "http://user@127.0.0.1:9200/avatar.png",
            ProfileSanitizer.protocolImageUrl(" http://user@127.0.0.1:9200/avatar.png "),
        )
        assertEquals("data:image/png;base64,abc", ProfileSanitizer.protocolImageUrl("data:image/png;base64,abc"))
        assertNull(ProfileSanitizer.protocolImageUrl("  "))
        assertNull(ProfileSanitizer.protocolImageUrl(null))
    }

    @Test
    fun androidOwnedImageUrlsRejectEmbeddedCredentials() {
        assertNull(ProfileSanitizer.androidOwnedHttpsImageUrl("https://user:pass@example.com/avatar.png"))
        assertNull(ProfileSanitizer.androidOwnedHttpsImageUrl("https://user@example.com/avatar.png"))
        // The same host without userinfo still passes.
        assertEquals(
            "https://example.com/avatar.png",
            ProfileSanitizer.androidOwnedHttpsImageUrl("https://example.com/avatar.png"),
        )
    }

    @Test
    fun androidOwnedImageUrlsRejectExplicitNonStandardPorts() {
        assertEquals(
            "https://example.com/avatar.png",
            ProfileSanitizer.androidOwnedHttpsImageUrl("https://example.com/avatar.png"),
        )
        assertEquals(
            "https://example.com:443/avatar.png",
            ProfileSanitizer.androidOwnedHttpsImageUrl("https://example.com:443/avatar.png"),
        )
        assertNull(ProfileSanitizer.androidOwnedHttpsImageUrl("https://example.com:9200/avatar.png"))
    }

    @Test
    fun messageBodyPreservesNormalNewlinesButClampsBlankRuns() {
        assertEquals("one\n\ntwo", ProfileSanitizer.messageBody(" one\n\n\n\ntwo "))
    }

    @Test
    fun displayTextPreservesSupportedSubdivisionFlagsAndPlainBlackFlag() {
        val blackFlag = "\uD83C\uDFF4"
        val england = tagSequence(blackFlag, "gbeng")
        val scotland = tagSequence(blackFlag, "gbsct")
        val wales = tagSequence(blackFlag, "gbwls")

        for (flag in listOf(england, scotland, wales, blackFlag)) {
            assertEquals(flag, ProfileSanitizer.displayName(flag))
            assertEquals(flag, ProfileSanitizer.about(flag))
            assertEquals(flag, ProfileSanitizer.messageBody(flag))
            assertEquals(flag, ProfileSanitizer.stripUnsafeDisplayText(flag))
            assertEquals(flag, markdownSafeDisplayText(flag))
        }
        assertEquals("Alice $scotland", ProfileSanitizer.displayName("Alice $scotland"))
        assertEquals("Hello $england $wales!", ProfileSanitizer.messageBody("Hello $england $wales!"))
    }

    @Test
    fun subdivisionFlagsStillStripMalformedArbitraryTagRunsAndUntrustedLinks() {
        val blackFlag = "\uD83C\uDFF4"
        val scotland = tagSequence(blackFlag, "gbsct")
        val unknownSubdivision = tagSequence(blackFlag, "gbxyz")
        val missingCancel = blackFlag + asciiTags("gbsct")
        val splicedInvisible = blackFlag + "\u200B" + asciiTags("gbsct") + tagCancel()
        val arbitraryTags = asciiTags("hidden") + tagCancel()

        // Arbitrary or malformed tag sequences collapse back to plain text / plain black flag.
        assertEquals(blackFlag, ProfileSanitizer.displayName(unknownSubdivision))
        assertEquals(blackFlag, ProfileSanitizer.displayName(missingCancel))
        assertEquals(blackFlag, ProfileSanitizer.displayName(splicedInvisible))
        assertEquals("Alice", ProfileSanitizer.displayName("Alice$arbitraryTags"))
        assertEquals(scotland, ProfileSanitizer.displayName(scotland + arbitraryTags))
        assertEquals(blackFlag, ProfileSanitizer.messageBody(unknownSubdivision))
        assertEquals(blackFlag, ProfileSanitizer.messageBody(missingCancel))

        // Strict stripUnsafe and untrusted link destination validation continue rejecting tag chars.
        assertEquals(blackFlag, ProfileSanitizer.stripUnsafe(scotland))
        assertFalse(isOpenableMarkdownLink("https://example.com/$scotland"))
    }

    @Test
    fun truncationKeepsOrOmitsCompleteSubdivisionFlagsAtomically() {
        val scotland = tagSequence("\uD83C\uDFF4", "gbsct")
        val prefixed = "AB$scotland"

        // Prefix is 2 code points and the flag is 7 code points (9 total).
        // Any cut inside the flag (3..8 code points) omits the flag rather than emitting a broken sequence.
        for (limit in 2..8) {
            assertEquals("AB", ProfileSanitizer.safeTake(prefixed, limit))
            assertEquals("AB", markdownSafeDisplayText(prefixed, limit))
        }
        assertEquals(prefixed, ProfileSanitizer.safeTake(prefixed, 9))
        assertEquals(prefixed, markdownSafeDisplayText(prefixed, 9))
        assertEquals("", ProfileSanitizer.safeTake(scotland, 6))
        assertEquals(scotland, ProfileSanitizer.safeTake(scotland, 7))
        assertEquals("", ProfileSanitizer.safeTake(scotland, 0))

        // Display name length boundary (80 code points): 75 + 7 = 82 omits the trailing flag cleanly;
        // 73 + 7 = 80 keeps it intact.
        val omittedAtCap = "a".repeat(75) + scotland
        assertEquals("a".repeat(75), ProfileSanitizer.displayName(omittedAtCap))
        val exactAtCap = "a".repeat(73) + scotland
        assertEquals(exactAtCap, ProfileSanitizer.displayName(exactAtCap))

        // UTF-16 preview slicing also never leaves partial tag characters or a dangling black flag.
        for (utf16Limit in 2 until prefixed.length) {
            assertEquals("AB", prefixed.previewTake(utf16Limit))
        }
        assertEquals(prefixed, prefixed.previewTake(prefixed.length))
    }

    private fun tagSequence(
        base: String,
        asciiSubdivision: String,
    ): String = base + asciiTags(asciiSubdivision) + tagCancel()

    private fun asciiTags(ascii: String): String =
        buildString {
            for (ch in ascii) appendCodePoint(0xE0000 + ch.code)
        }

    private fun tagCancel(): String = String(Character.toChars(0xE007F))

    /**
     * Plain ASCII takes a shortcut. A leading zero-width space, which cleaning removes, sends the same text the long
     * way, so both must agree for every mix of printable, blank and control characters and around the length limit.
     */
    @Test
    fun plainTextShortcutsMatchTheFullCleaning() {
        val random = Random(SHORTCUT_SEED)
        val alphabet = "aZ09 .-_~!  \t\n\r\u0000\u001F\u007Fé\u0301".toList()
        val generated = List(4_000) { List(random.nextInt(0, 7)) { alphabet.random(random) }.joinToString("") }
        val lengths =
            listOf(79, 80, 81).flatMap { listOf("a".repeat(it), "a".repeat(it - 1) + " ", "a ".repeat(it / 2)) }
        val named = listOf("", " ", "Alice", "Alice B", " Alice", "Alice ", "A  B", "A\tB", "A\u007FB", "~", "!")
        val everyAscii = (0..127).flatMap { code -> listOf("${code.toChar()}", "a${code.toChar()}b") }
        for (raw in generated + lengths + named + everyAscii) {
            val longWay = "\u200B$raw"
            assertEquals(raw, ProfileSanitizer.displayName(longWay), ProfileSanitizer.displayName(raw))
            assertEquals(raw, ProfileSanitizer.stripUnsafe(longWay), ProfileSanitizer.stripUnsafe(raw))
            assertEquals(
                raw,
                ProfileSanitizer.stripUnsafeDisplayText(longWay),
                ProfileSanitizer.stripUnsafeDisplayText(raw),
            )
        }
    }

    /** The point of the shortcut: text that needs no cleaning is returned as it is, without a copy. */
    @Test
    fun plainTextIsReturnedWithoutACopy() {
        val plain = String("Alice Baker".toCharArray())
        assertSame(plain, ProfileSanitizer.displayName(plain))
        assertSame(plain, ProfileSanitizer.stripUnsafe(plain))
        assertSame(plain, ProfileSanitizer.stripUnsafeDisplayText(plain))
    }

    private companion object {
        const val SHORTCUT_SEED = 6512
    }
}
