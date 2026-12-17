package dev.ipf.whitenoise.android.core

import dev.ipf.marmotkit.DecodedReferenceFfi
import dev.ipf.marmotkit.ReferenceContextFfi
import dev.ipf.marmotkit.ReferenceTargetFfi

/**
 * Public event pointer adapter (`note`, `nevent`, `naddr`) over MDK's shared reference decoder
 * (`marmot-protocol/mdk#3911`).
 *
 * Uses [ReferenceContextFfi.PROSE] so only explicit NIP-19 references decode (bare hex never
 * decodes as an event reference), secret keys (`nsec`) are rejected via `SecretRejected`, and
 * identity targets (`npub`, `nprofile`) are filtered out. Relay, author, and kind hints remain
 * untrusted query metadata and must be validated before callers dial them.
 */
internal object NostrEventReferenceDecoder {
    /** Strictly decodes an explicit public event pointer via MDK; secrets, hex, and profiles return null. */
    fun eventReference(reference: String): NostrEventReference? =
        MdkReferenceDecoder
            .decodeProse(reference.trim())
            .toNostrEventReference()

    /** Pure cache-only read of [reference]; never invokes UniFFI or schedules background work. */
    fun cachedEventReference(reference: String): NostrEventReference? =
        MdkReferenceDecoder
            .decodeCached(reference.trim(), ReferenceContextFfi.PROSE)
            ?.toNostrEventReference()

    /**
     * Cache-only read for Compose and Main-thread paths. Schedules one bounded off-main warm on
     * a cold miss and observes the narrow revision bucket so callers recompose when settled.
     */
    fun cachedEventReferenceOrScheduleWarm(reference: String): NostrEventReference? =
        MdkReferenceDecoder
            .decodeCachedOrScheduleWarm(reference.trim(), ReferenceContextFfi.PROSE)
            ?.toNostrEventReference()
}

internal sealed interface NostrEventReference {
    val stableId: String
    val relayHints: List<String>

    data class Event(
        val eventIdHex: String,
        val authorPubkeyHex: String? = null,
        val kind: UInt? = null,
        override val relayHints: List<String> = emptyList(),
    ) : NostrEventReference {
        override val stableId: String = "event:$eventIdHex"
    }

    data class Address(
        val kind: UInt,
        val authorPubkeyHex: String,
        val identifier: String,
        override val relayHints: List<String> = emptyList(),
    ) : NostrEventReference {
        override val stableId: String = "address:$kind:$authorPubkeyHex:$identifier"
    }
}

/** Maps a successful [MdkReferenceDecodeResult] into a [NostrEventReference], or null on rejection/non-event. */
private fun MdkReferenceDecodeResult.toNostrEventReference(): NostrEventReference? =
    (this as? MdkReferenceDecodeResult.Decoded)?.reference?.toNostrEventReference()

/** Converts an MDK [DecodedReferenceFfi] event or coordinate target into Android's [NostrEventReference]. */
private fun DecodedReferenceFfi.toNostrEventReference(): NostrEventReference? =
    when (val decoded = target) {
        is ReferenceTargetFfi.Event ->
            NostrEventReference.Event(
                eventIdHex = decoded.eventIdHex,
                authorPubkeyHex = authorHint,
                kind = kindHint?.toUInt(),
                relayHints = relayHints,
            )
        is ReferenceTargetFfi.Coordinate ->
            NostrEventReference.Address(
                kind = decoded.kind.toUInt(),
                authorPubkeyHex = decoded.authorHex,
                identifier = decoded.d,
                relayHints = relayHints,
            )
        is ReferenceTargetFfi.Identity -> null
    }
