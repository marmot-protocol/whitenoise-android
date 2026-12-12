package dev.ipf.whitenoise.android.ui.qr

import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ProfileLink
import dev.ipf.whitenoise.android.core.SensitiveQrKind
import dev.ipf.whitenoise.android.core.SensitiveQrUriGuard
import dev.ipf.whitenoise.android.ui.inboundPrivilegedLinkWarningRes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure unit coverage for sensitive QR/URI blocking and ProfileLink `?from=qr` provenance preservation (#5118). */
class QrScanResultSensitiveGuardTest {
    private val sampleNpub = "npub1" + "a".repeat(58)
    private val sampleNsec = "nsec1" + "q".repeat(58)
    private val sampleNcryptsec = "ncryptsec1" + "q".repeat(58)

    private fun resolveBoth(raw: String): Pair<QrScanOutcome, QrScanOutcome> =
        QrScanResult.resolve(raw, QrScanUseCase.ViewProfile) { null } to
            QrScanResult.resolve(raw, QrScanUseCase.PickRecipient) { null }

    @Test fun privateKeysAreBlockedInBothScannerUseCases() {
        val payloads =
            listOf(
                sampleNsec,
                sampleNsec.uppercase(),
                "nostr:$sampleNsec",
                "NOSTR:${sampleNsec.uppercase()}",
                "  $sampleNsec  ",
                sampleNcryptsec,
                sampleNcryptsec.uppercase(),
                "nostr:$sampleNcryptsec",
                "NOSTR:$sampleNcryptsec",
            )
        val expected = QrScanOutcome.BlockedSensitivePayload(SensitiveQrKind.PrivateKey)
        for (payload in payloads) {
            val (viewOutcome, pickOutcome) = resolveBoth(payload)
            assertEquals("ViewProfile should block $payload", expected, viewOutcome)
            assertEquals("PickRecipient should block $payload", expected, pickOutcome)
        }
    }

    @Test fun remoteSignerGrantsAreBlockedInBothScannerUseCases() {
        val payloads =
            listOf(
                "bunker://abcdef?relay=wss://relay.example&secret=123",
                "BUNKER://ABCDEF?relay=wss://relay.example",
                "nostrconnect://abcdef?relay=wss://relay.example&metadata=app",
                "NOSTRCONNECT://ABCDEF",
                "nostrsigner:abcdef?compressionType=none",
                "NOSTRSIGNER://abcdef",
            )
        val expected = QrScanOutcome.BlockedSensitivePayload(SensitiveQrKind.RemoteSignerGrant)
        for (payload in payloads) {
            val (viewOutcome, pickOutcome) = resolveBoth(payload)
            assertEquals("ViewProfile should block $payload", expected, viewOutcome)
            assertEquals("PickRecipient should block $payload", expected, pickOutcome)
        }
    }

    @Test fun reservedPrivilegedAuthoritiesAreBlockedAcrossSchemesAndForms() {
        val schemes = listOf("marmot", "whitenoise", "whitenoise-staging", "whitenoise-dev")
        val authorities = listOf("link-device", "account-restore", "signer", "pair", "login", "export")
        val expected = QrScanOutcome.BlockedSensitivePayload(SensitiveQrKind.PrivilegedAccountAction)

        for (scheme in schemes) {
            for (authority in authorities) {
                val forms =
                    listOf(
                        "$scheme://$authority/token-123",
                        "${scheme.uppercase()}://${authority.uppercase()}/token-123?x=1",
                        "$scheme://$authority",
                        "$scheme://$authority?token=abc",
                        "$scheme://$authority#frag",
                        "$scheme://user@$authority:443/token",
                        "$scheme:$authority/token-123",
                        "$scheme:$authority?token=abc",
                        "$scheme://$authority/token with spaces",
                    )
                for (uri in forms) {
                    assertTrue("Expected reserved URI: $uri", SensitiveQrUriGuard.isReservedPrivilegedUri(uri))
                    assertEquals(R.string.toast_blocked_privileged_link, inboundPrivilegedLinkWarningRes(uri))
                    assertNull("ProfileLink must reject reserved URI: $uri", ProfileLink.parse(uri))
                    val (viewOutcome, pickOutcome) = resolveBoth(uri)
                    assertEquals("ViewProfile should block $uri", expected, viewOutcome)
                    assertEquals("PickRecipient should block $uri", expected, pickOutcome)
                }
            }
        }
    }

    @Test fun nonPrivilegedAndPublicLinksAreNotFlaggedAsSensitive() {
        val safeInputs =
            listOf(
                "",
                "   ",
                "marmot://profile/$sampleNpub",
                "marmot://profile/$sampleNpub?from=qr",
                "marmot://chat/0123456789abcdef0123456789abcdef",
                "marmot://foo",
                "https://link-device/foo",
                "https://whitenoise.chat/profile/$sampleNpub",
                "marmot://link-device-other/foo",
                "nostr:$sampleNpub",
            )
        for (input in safeInputs) {
            assertNull("Should not classify as sensitive: $input", SensitiveQrUriGuard.classify(input))
            assertFalse(
                "Should not treat as reserved privileged URI: $input",
                SensitiveQrUriGuard.isReservedPrivilegedUri(input),
            )
            assertNull("Inbound warning should be null for: $input", inboundPrivilegedLinkWarningRes(input))
        }
    }

    @Test fun profileLinkPreservesFromQrProvenanceAcrossSupportedForms() {
        val qrLink = ProfileLink.parse("marmot://profile/$sampleNpub?from=qr")
        assertEquals(ProfileLink(sampleNpub, fromQr = true), qrLink)
        assertTrue(requireNotNull(qrLink).fromQr)

        assertTrue(requireNotNull(ProfileLink.parse(ProfileLink(sampleNpub).qrUri)).fromQr)
        assertTrue(requireNotNull(ProfileLink.parse("marmot://profile/$sampleNpub?foo=1&from=qr&bar=2")).fromQr)
        assertTrue(requireNotNull(ProfileLink.parse("marmot://profile/$sampleNpub?FROM=QR")).fromQr)
        assertTrue(requireNotNull(ProfileLink.parse("whitenoise://profile/$sampleNpub?from=qr")).fromQr)
        assertTrue(requireNotNull(ProfileLink.parse("https://whitenoise.chat/profile/$sampleNpub?from=qr")).fromQr)
        assertTrue(requireNotNull(ProfileLink.parse("marmot:profile/$sampleNpub?from=qr")).fromQr)

        assertFalse(requireNotNull(ProfileLink.parse("marmot://profile/$sampleNpub")).fromQr)
        assertFalse(requireNotNull(ProfileLink.parse("marmot://profile/$sampleNpub?from=share")).fromQr)
        assertFalse(requireNotNull(ProfileLink.parse("https://www.whitenoise.chat/$sampleNpub?from=share")).fromQr)
        assertFalse(requireNotNull(ProfileLink.parse("nostr:$sampleNpub")).fromQr)
        assertFalse(requireNotNull(ProfileLink.parse(sampleNpub)).fromQr)
        assertFalse(ProfileLink(sampleNpub).fromQr)
    }
}
