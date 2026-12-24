package dev.ipf.whitenoise.android.core

import dev.ipf.whitenoise.android.ui.settings.TrustedPersonEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Name searches ignore accents without changing what other scripts match (#6200). */
class AccentFoldingTest {
    /** Composed and decomposed accents both go, and case stays for the caller's own comparison. */
    @Test
    fun accentsAreRemovedAndCaseIsKept() {
        assertEquals("Jose", withoutAccents("José"))
        assertEquals("Jose", withoutAccents("Jose\u0301"))
        assertEquals("Ipek", withoutAccents("\u0130pek"))
        assertEquals("\u0131pek", withoutAccents("\u0131pek"))
        val plain = "Nora 42"
        assertSame(plain, withoutAccents(plain))
    }

    /** Hindi vowel signs, Japanese voicing marks and Korean syllables tell names apart, so they stay. */
    @Test
    fun marksThatChangeAWordInOtherScriptsStay() {
        for (name in listOf("\u0915\u093F\u0930\u0923", "\u304C\u304F", "\uAE40\uBBFC", "\u0E19\u0E34\u0E14")) {
            assertEquals(name, withoutAccents(name))
        }
    }

    /** An accent typed alone does not become an empty needle, which would match everyone. */
    @Test
    fun accentTypedAloneMatchesNobody() {
        assertEquals("Jose", nameSearchNeedle("  José "))
        assertEquals("\u0301", nameSearchNeedle("\u0301"))
        assertFalse(withoutAccents("José").contains(nameSearchNeedle("\u0301")))
    }

    /** Trusted people finds a name typed with or without its accent. */
    @Test
    fun trustedPeopleSearchIgnoresAccents() {
        val jose = TrustedPersonEntry("ab".repeat(32), "José", "npub1ab…cd", "npub1abcd")
        val zoe = TrustedPersonEntry("cd".repeat(32), "Zoe", "npub1cd…ef", "npub1cdef")
        assertTrue(jose.matches("jose"))
        assertTrue(zoe.matches("Zoë"))
        assertFalse(zoe.matches("jose"))
    }
}
