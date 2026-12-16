package dev.ipf.whitenoise.android.core

import dev.ipf.whitenoise.android.core.ChatListIdentifierSearch.Identifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatListIdentifierSearchTest {
    // A bech32-valid-shaped npub: `npub1` + 58 chars from the bech32 alphabet.
    private val sampleNpub = "npub1" + "a".repeat(58)

    @Test
    fun classifiesNpubAndLinkForms() {
        assertEquals(Identifier.Npub(sampleNpub), ChatListIdentifierSearch.classify(sampleNpub))
        assertEquals(Identifier.Npub(sampleNpub), ChatListIdentifierSearch.classify(" $sampleNpub "))
        assertEquals(Identifier.Npub(sampleNpub), ChatListIdentifierSearch.classify("nostr:$sampleNpub"))
        assertEquals(
            Identifier.Npub(sampleNpub),
            ChatListIdentifierSearch.classify("whitenoise://profile/$sampleNpub"),
        )
        assertEquals(
            Identifier.Npub(sampleNpub),
            ChatListIdentifierSearch.classify("whitenoise-staging://profile/$sampleNpub"),
        )
        assertEquals(
            Identifier.Npub(sampleNpub),
            ChatListIdentifierSearch.classify("whitenoise-dev://profile/$sampleNpub"),
        )
    }

    /** Only the exact underscore local part disappears in presentation. */
    @Test
    fun rootDisplayPreservesTheDomainAndOtherLocalParts() {
        assertEquals("Sub.Example.org", Nip05Address.forDisplay("_@Sub.Example.org"))
        listOf("alice@example.com", "_x@example.com", "example.com", "_@a@b.org").forEach {
            assertEquals(it, Nip05Address.forDisplay(it))
        }
    }

    /** Switching to the attachment library cannot disclose a filename via automatic DNS discovery. */
    @Test
    fun attachmentQueriesRequireAnExplicitIdentifier() {
        fun classify(input: String) = ChatListIdentifierSearch.classify(input, allowBareDomain = false)
        assertNull(classify("payroll.zip"))
        assertNull(classify("report.pdf"))
        assertEquals(Identifier.Nip05("_@example.com"), classify("_@example.com"))
        assertEquals(Identifier.Npub(sampleNpub), classify("nostr:$sampleNpub"))
    }

    /** A whole host uses the same root lookup as an explicit underscore address. */
    @Test
    fun classifiesBareDomainsAsRootAddresses() {
        val expected = Identifier.Nip05("_@example.com")
        listOf("example.com", " Example.COM. ", "_@example.com").forEach {
            assertEquals(expected, ChatListIdentifierSearch.classify(it))
        }
        assertEquals(Identifier.Nip05("_@my-site.co.uk"), ChatListIdentifierSearch.classify("my-site.co.uk"))
    }

    /** Ordinary queries, local hosts, URLs and non-DNS input must not trigger HTTPS discovery. */
    @Test
    fun onlyWholePublicHostnamesStartRootLookups() {
        listOf(
            "alice",
            "localhost",
            "host.localhost",
            "printer.local",
            "127.0.0.1",
            "[::1]",
            "example.com:8443",
            "https://example.com",
            "example.com/path",
            "example.com?x",
            "example.com#id",
            "two words.org",
            "a..org",
            "a.org..",
            "-a.org",
            "a-.org",
            "example.12",
            "example.c0m",
            "foo_bar.org",
            "a".repeat(64) + ".org",
        ).forEach { query ->
            assertNull(query, ChatListIdentifierSearch.classify(query))
        }
    }

    @Test
    fun classifiesNip05Addresses() {
        assertEquals(Identifier.Nip05("alice@example.com"), ChatListIdentifierSearch.classify("alice@example.com"))
        assertEquals(
            Identifier.Nip05("bob@relay.sub.domain.io"),
            ChatListIdentifierSearch.classify("  bob@relay.sub.domain.io  "),
        )
        // The original casing is preserved for display; resolution lowercases.
        assertEquals(Identifier.Nip05("Alice@Example.com"), ChatListIdentifierSearch.classify("Alice@Example.com"))
    }

    @Test
    fun treatsPlainTextAsNoIdentifier() {
        assertNull(ChatListIdentifierSearch.classify(""))
        assertNull(ChatListIdentifierSearch.classify("   "))
        assertNull(ChatListIdentifierSearch.classify("alice"))
        assertNull(ChatListIdentifierSearch.classify("work chat"))
        // No dot in the domain -> not a NIP-05, stays a plain query.
        assertNull(ChatListIdentifierSearch.classify("alice@localhost"))
        // Bare '@' / malformed addresses are plain text, not identifiers.
        assertNull(ChatListIdentifierSearch.classify("@"))
        assertNull(ChatListIdentifierSearch.classify("a@b@c.com"))
        // A short npub-prefixed string is not a valid npub and has no '@'.
        assertNull(ChatListIdentifierSearch.classify("npub1abc"))
    }

    @Test
    fun prefersNpubOverNip05WhenBothCouldMatch() {
        // An npub never contains '@', so this only asserts npub wins for a real
        // npub and that a NIP-05-looking npub is impossible — defensive check
        // that the npub branch is evaluated first.
        val result = ChatListIdentifierSearch.classify(sampleNpub)
        assertEquals(Identifier.Npub(sampleNpub), result)
    }
}
