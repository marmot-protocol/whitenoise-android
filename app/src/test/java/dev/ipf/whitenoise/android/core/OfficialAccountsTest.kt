package dev.ipf.whitenoise.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OfficialAccountsTest {
    private val randomHex = "a".repeat(64)

    /** The main White Noise identity is distinct from Support, regardless of the profile name. */
    @Test
    fun mainWhiteNoiseAccountIsRecognizedInBothFormatsAndNamesAloneAreUntrusted() {
        val npub = "npub1whtn0s68y3cs98zysa4nxrfzss5g5snhndv35tk5m2sudsr7ltms48r3ec"
        val hex = "75d737c3472471029c44876b330d2284288a42779b591a2ed4daa1c6c07efaf7"
        assertEquals(OfficialAccountRole.WhiteNoise, OfficialAccounts.officialAccountRole(npub))
        assertEquals(OfficialAccountRole.WhiteNoise, OfficialAccounts.officialAccountRole(hex))
        assertFalse(OfficialAccounts.isSuspectedBrandImpersonator(hex, "White Noise"))
        assertTrue(OfficialAccounts.isSuspectedBrandImpersonator(randomHex, "White Noise"))
        assertFalse(OfficialAccounts.isOfficialAccount(npub.dropLast(1) + "a"))
    }

    @Test
    fun officialSupportKeyRecognizedByNpubAndHex() {
        val hex = requireNotNull(OfficialAccounts.canonicalHexKey(SupportContact.NPUB))
        assertEquals(64, hex.length)
        assertTrue(OfficialAccounts.isOfficialAccount(SupportContact.NPUB))
        assertTrue(OfficialAccounts.isOfficialAccount(SupportContact.NPUB.uppercase()))
        assertTrue(OfficialAccounts.isOfficialAccount("nostr:${SupportContact.NPUB}"))
        assertTrue(OfficialAccounts.isOfficialAccount(hex))
        assertTrue(OfficialAccounts.isOfficialAccount(hex.uppercase()))
        assertEquals(OfficialAccountRole.WhiteNoiseSupport, OfficialAccounts.officialAccountRole(SupportContact.NPUB))
        assertEquals(OfficialAccountRole.WhiteNoiseSupport, OfficialAccounts.officialAccountRole(hex))
    }

    @Test
    fun officialMarmotKeyRecognizedByNpubAndHex() {
        val hex = requireNotNull(OfficialAccounts.canonicalHexKey(OfficialAccounts.MARMOT_PROTOCOL_NPUB))
        assertEquals(64, hex.length)
        assertTrue(OfficialAccounts.isOfficialAccount(OfficialAccounts.MARMOT_PROTOCOL_NPUB))
        assertTrue(OfficialAccounts.isOfficialAccount(hex))
        assertEquals(
            OfficialAccountRole.MarmotProtocol,
            OfficialAccounts.officialAccountRole(OfficialAccounts.MARMOT_PROTOCOL_NPUB),
        )
        assertEquals(OfficialAccountRole.MarmotProtocol, OfficialAccounts.officialAccountRole(hex))
    }

    /** Verifies non-official, blank, malformed, and secret keys are never treated as official accounts. */
    @Test
    fun nonOfficialAndMalformedKeysAreNotOfficial() {
        assertFalse(OfficialAccounts.isOfficialAccount(randomHex))
        assertFalse(OfficialAccounts.isOfficialAccount(null))
        assertFalse(OfficialAccounts.isOfficialAccount(""))
        assertFalse(OfficialAccounts.isOfficialAccount("   "))
        assertFalse(OfficialAccounts.isOfficialAccount("npub1invalidchecksum"))
        assertFalse(OfficialAccounts.isOfficialAccount("1234"))
        assertNull(OfficialAccounts.officialAccountRole(randomHex))
        assertNotNull(OfficialAccounts.canonicalHexKey(randomHex))
        assertNull(OfficialAccounts.canonicalHexKey("not-a-key"))
        assertNull(OfficialAccounts.canonicalHexKey("nostr:$randomHex"))
        assertNull(OfficialAccounts.canonicalHexKey(nip19("nsec", List(32) { 0x55 })))
    }

    /** Verifies an official account encoded as a bare or nostr:-wrapped nprofile resolves via MDK IDENTITY. */
    @Test
    fun officialSupportKeyRecognizedViaNprofileReference() {
        val hex = requireNotNull(OfficialAccounts.canonicalHexKey(SupportContact.NPUB))
        val pubkeyBytes = hex.chunked(2).map { it.toInt(16) }
        val nprofile = nip19("nprofile", nip19Tlv(0, pubkeyBytes) + nip19Tlv(1, "wss://relay.example".utf8Ints()))
        assertEquals(hex, OfficialAccounts.canonicalHexKey(nprofile))
        assertEquals(hex, OfficialAccounts.canonicalHexKey("nostr:$nprofile"))
        assertEquals(OfficialAccountRole.WhiteNoiseSupport, OfficialAccounts.officialAccountRole(nprofile))
        assertTrue(OfficialAccounts.isOfficialAccount("nostr:$nprofile"))
    }

    @Test
    fun officialAccountsAreNeverFlaggedAsImpersonators() {
        val supportHex = requireNotNull(OfficialAccounts.canonicalHexKey(SupportContact.NPUB))
        val marmotHex = requireNotNull(OfficialAccounts.canonicalHexKey(OfficialAccounts.MARMOT_PROTOCOL_NPUB))

        assertFalse(
            OfficialAccounts.isSuspectedBrandImpersonator(
                SupportContact.NPUB,
                "White Noise Support",
                "support@whitenoise.chat",
            ),
        )
        assertFalse(
            OfficialAccounts.isSuspectedBrandImpersonator(
                supportHex,
                "White Noise",
                "_@whitenoise-support.com",
            ),
        )
        assertFalse(
            OfficialAccounts.isSuspectedBrandImpersonator(
                OfficialAccounts.MARMOT_PROTOCOL_NPUB,
                "Marmot Protocol",
                "_@marmotprotocol.com",
            ),
        )
        assertFalse(
            OfficialAccounts.isSuspectedBrandImpersonator(
                marmotHex,
                "Marmot Official Support",
                "support@marmot.org",
            ),
        )
    }

    @Test
    fun flagsExactBrandAndSupportImpersonationNames() {
        val impersonators =
            listOf(
                "White Noise",
                "WhiteNoise",
                "Marmot Protocol",
                "White Noise Support",
                "Marmot Support",
                "WhiteNoise Official",
                "Marmot Security Team",
                "White Noise Admin",
                "Marmot Helpdesk",
                "WhiteNoiseSupport",
                "OfficialMarmot",
                "OfficialMarmotTeam",
                "RealWhiteNoiseSupport",
                "GetMarmotSupport",
                "Marmot Help Desk",
                "White Noise Team ✅",
                "Marmot (Official)",
                "WhiteNoise.Support",
            )
        for (name in impersonators) {
            assertTrue(
                "Expected impersonation flag for '$name'",
                OfficialAccounts.isSuspectedBrandImpersonator(randomHex, name),
            )
        }
    }

    @Test
    fun flagsHomoglyphsInvisibleCharsNfkcDiacriticsAndLeet() {
        val spoofedNames =
            listOf(
                // Cyrillic 'і' (U+0456) and 'о' (U+043E)
                "Wh\u0456te N\u043Eise Supp\u043Ert",
                // Cyrillic 'М', 'а', 'о', 'О'
                "\u041C\u0430rm\u043Et \u041Efficial",
                // Greek capital Nu 'Ν' (U+039D)
                "White \u039Doise",
                // Greek capital Mu 'Μ' (U+039C)
                "\u039Carmot Support",
                // Zero-width space and joiner
                "Wh\u200Bite N\u200Doise Support",
                "M\u200Barmot Protocol",
                // Fullwidth Unicode (NFKC)
                "\uFF37\uFF48\uFF49\uFF54\uFF45 \uFF2E\uFF4F\uFF49\uFF53\uFF45",
                // Combining diacritics
                "Wh\u00EDte N\u00F4ise Supp\u00F6rt",
                // Leet digits
                "Wh1teNo1se Support",
                "Marm0t Official",
            )
        for (name in spoofedNames) {
            assertTrue(
                "Expected spoof flag for '$name'",
                OfficialAccounts.isSuspectedBrandImpersonator(randomHex, name),
            )
        }
    }

    @Test
    fun flagsLookalikeAndBrandClaimNip05Addresses() {
        val spoofedNip05 =
            listOf(
                "help@whitenoise-support.com",
                "admin@marmot-support.org",
                "contact@official-whitenoise.net",
                "ops@marmot-security.xyz",
                "support@whitenoise.chat",
                "support@whitenoise.co.uk",
                "official@marmot.co.uk",
                "help@getwhitenoise.com",
                "_@whitenoise.chat",
                "_@marmotprotocol.com",
                "official@marmot.org",
                "whitenoise-support@example.com",
                "marmot_official@nostr.me",
                "whitenoise@example.com",
                "help@wh\u0456teno\u0456se-support.com",
            )
        for (nip05 in spoofedNip05) {
            assertTrue(
                "Expected NIP-05 flag for '$nip05'",
                OfficialAccounts.isSuspectedBrandImpersonator(randomHex, "Support Agent", nip05),
            )
        }
    }

    @Test
    fun doesNotFlagOrdinaryCommunityMembersOrBenignNip05() {
        val benignCases =
            listOf(
                "Alice" to "alice@example.com",
                "Bob" to null,
                "" to null,
                null to null,
                "Marmot" to "marmot@example.com",
                "Marm0t" to null,
                "Helpful Marmot" to null,
                "Marmot Helper" to null,
                "Marmot Teammate" to null,
                "Marmot Desktop" to null,
                "Supportive Marmot" to null,
                "HelpfulMarmot" to null,
                "MarmotHelper" to null,
                "MarmotTeammate" to null,
                "Marmot Fan" to "alice@marmotfan.org",
                "Mountain Marmot" to "bob@marmot.blog",
                "Alice loves Marmot" to null,
                "White Noise Enthusiast" to "carol@example.com",
                "Bob (White Noise user)" to null,
                "Marmot Builder" to null,
                "alice_marmot123" to null,
                "Sleepy White Noise Playlist" to null,
            )
        for ((name, nip05) in benignCases) {
            assertFalse(
                "Unexpected false positive for name='$name', nip05='$nip05'",
                OfficialAccounts.isSuspectedBrandImpersonator(randomHex, name, nip05),
            )
        }
    }
}
