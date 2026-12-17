package dev.ipf.whitenoise.android.core

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ipf.marmotkit.ReferenceContextFfi
import dev.ipf.marmotkit.ReferenceDecodeErrorFfi
import dev.ipf.marmotkit.ReferenceTargetFfi
import dev.ipf.marmotkit.decodeReference
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Verifies Android's reference decoding seam against the real packaged native
 * `dev.ipf.marmotkit.decodeReference` implementation (`marmot-protocol/mdk#3911`).
 */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class MdkReferenceDecoderFfiIntegrationTest {
    /** Verifies native IDENTITY, EVENT, and PROSE decoding, hints, and SecretRejected handling. */
    @Test
    fun packagedMarmotKitDecodesIdentityEventAndProseWithHintsAndSecretRejection() {
        MdkReferenceDecoder.clearCacheForTest()

        // Identity context: npub, bare hex, rejects nostr:<hex> and nsec.
        val npubDirect = decodeReference(ACCOUNT_NPUB, ReferenceContextFfi.IDENTITY)
        assertEquals(ReferenceTargetFfi.Identity(ACCOUNT_ID_HEX), npubDirect.target)
        assertEquals(ACCOUNT_ID_HEX, MdkReferenceDecoder.decodeIdentityHex(ACCOUNT_NPUB))
        assertEquals(ACCOUNT_ID_HEX, MdkReferenceDecoder.decodeIdentityHex("nostr:$ACCOUNT_NPUB"))
        assertEquals(ACCOUNT_ID_HEX, MdkReferenceDecoder.decodeIdentityHex(ACCOUNT_ID_HEX))
        assertEquals(IDENTITY_HEX, MdkReferenceDecoder.decodeIdentityHex(IDENTITY_NPUB))
        assertEquals(MdkReferenceDecodeResult.Malformed, MdkReferenceDecoder.decodeIdentity("nostr:$ACCOUNT_ID_HEX"))
        assertEquals(MdkReferenceDecodeResult.Malformed, MdkReferenceDecoder.decodeIdentity(SYNTHETIC_NSEC))

        // Event and Prose contexts: note, nevent with hints, rejects bare hex in prose & nsec in both.
        val neventDecoded = MdkReferenceDecoder.decodeEvent(NEVENT) as MdkReferenceDecodeResult.Decoded
        assertEquals(ReferenceTargetFfi.Event(EVENT_ID_HEX), neventDecoded.reference.target)
        assertEquals(listOf(RELAY_HINT), neventDecoded.reference.relayHints)
        assertEquals(ACCOUNT_ID_HEX, neventDecoded.reference.authorHint)
        assertEquals(1u.toUShort(), neventDecoded.reference.kindHint)

        assertEquals(
            NostrEventReference.Event(
                eventIdHex = EVENT_ID_HEX,
                authorPubkeyHex = ACCOUNT_ID_HEX,
                kind = 1u,
                relayHints = listOf(RELAY_HINT),
            ),
            NostrEventReferenceDecoder.eventReference(NEVENT),
        )
        assertEquals(
            NostrEventReference.Event(eventIdHex = EVENT_ID_HEX),
            NostrEventReferenceDecoder.eventReference(NOTE),
        )
        assertEquals(MdkReferenceDecodeResult.UnsupportedFamily, MdkReferenceDecoder.decodeEvent(ACCOUNT_NPUB))
        assertEquals(MdkReferenceDecodeResult.SecretRejected, MdkReferenceDecoder.decodeEvent(SYNTHETIC_NSEC))
        assertEquals(MdkReferenceDecodeResult.SecretRejected, MdkReferenceDecoder.decodeProse(SYNTHETIC_NSEC))
        assertEquals(MdkReferenceDecodeResult.Malformed, MdkReferenceDecoder.decodeProse(EVENT_ID_HEX))
        assertNull(NostrEventReferenceDecoder.eventReference(SYNTHETIC_NSEC))
        assertNull(NostrEventReferenceDecoder.eventReference(EVENT_ID_HEX))

        // Direct native call rejects nsec with ReferenceDecodeErrorFfi.SecretRejected.
        val secretError =
            runCatching { decodeReference(SYNTHETIC_NSEC, ReferenceContextFfi.PROSE) }.exceptionOrNull()
        assertTrue(
            "expected ReferenceDecodeErrorFfi.SecretRejected, got $secretError",
            secretError is ReferenceDecodeErrorFfi.SecretRejected,
        )
    }

    /** Verifies all three hardcoded OfficialAccounts hex keys match native MDK decodeReference output. */
    @Test
    fun officialAccountHardcodedHexKeysMatchNativeMarmotKitDecode() {
        val officialNpubs =
            listOf(
                "npub1whtn0s68y3cs98zysa4nxrfzss5g5snhndv35tk5m2sudsr7ltms48r3ec" to OfficialAccountRole.WhiteNoise,
                SupportContact.NPUB to OfficialAccountRole.WhiteNoiseSupport,
                OfficialAccounts.MARMOT_PROTOCOL_NPUB to OfficialAccountRole.MarmotProtocol,
            )
        officialNpubs.forEach { (npub, expectedRole) ->
            val nativeTarget = decodeReference(npub, ReferenceContextFfi.IDENTITY).target as ReferenceTargetFfi.Identity
            assertEquals(nativeTarget.publicKeyHex, OfficialAccounts.canonicalHexKey(npub))
            assertEquals(expectedRole, OfficialAccounts.officialAccountRole(nativeTarget.publicKeyHex))
            assertEquals(expectedRole, OfficialAccounts.officialAccountRole(npub))
        }
    }

    private companion object {
        // Fixtures pinned by MDK's crates/marmot-uniffi/tests/reference_smoke.kt and commands/reference.rs.
        const val ACCOUNT_ID_HEX = "3bf0c63fcb93463435af6a2e9c8d6b7d8f3f3f3c8e7e7e7e7e7e7e7e7e7e7e7e"
        const val ACCOUNT_NPUB = "npub180cvv07tjdrrgdd0dghfertt0k8n70eu3el8uln70el8uln70elqrtr9jp"
        const val IDENTITY_NPUB = "npub14f8usejl26twx0dhuxjh9cas7keav9vr0v8nvtwtrjqx3vycc76qqh9nsy"
        const val IDENTITY_HEX = "aa4fc8665f5696e33db7e1a572e3b0f5b3d615837b0f362dcb1c8068b098c7b4"
        const val EVENT_ID_HEX = "0e6d5c4b3a29180f0e6d5c4b3a29180f0e6d5c4b3a29180f0e6d5c4b3a29180f"
        const val NOTE = "note1pek4cje69yvq7rndt39n52gcpu8x6hzt8g53srcwd4wykw3frq8sw5t3zk"
        const val NEVENT =
            "nevent1qqsqum2ufvazjxq0pek4cje69yvq7rndt39n52gcpu8x6hzt8g53srczyqalp33lewf5vdp44a4za" +
                "8yddd7c70el8j88uln70el8uln70el8uqcyqqqqqqgpzdmhxue69uhhyetvv9ujuetcv9khqmr92fl57j"
        const val RELAY_HINT = "wss://relay.example"
        const val SYNTHETIC_NSEC = "nsec1vl029mgpspedva04g90vltkh6fvh240zqtv9k0t9af8935ke9laqsnlfe5"
    }
}
