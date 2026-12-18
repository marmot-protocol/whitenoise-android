package dev.ipf.whitenoise.android.core

import dev.ipf.marmotkit.DecodedReferenceFfi
import dev.ipf.marmotkit.ReferenceContextFfi
import dev.ipf.marmotkit.ReferenceDecodeErrorFfi
import dev.ipf.marmotkit.ReferenceTargetFfi
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Locale

private const val MAX_NPROFILE_BYTES = 1_023
private const val MAX_REFERENCE_BYTES = 5_000
private const val HEX_LENGTH = 64
private const val HASH_BYTES = 32
private const val KIND_BYTES = 4
private const val MAX_USHORT = 0xffffu
private const val TLV_HEADER_BYTES = 2
private const val TLV_SPECIAL = 0
private const val TLV_RELAY = 1
private const val TLV_AUTHOR = 2
private const val TLV_KIND = 3
private const val NOSTR_PREFIX = "nostr:"
private const val BITS_FROM = 5
private const val BITS_TO = 8
private const val NIBBLE_BITS = 4
private const val NIBBLE_MASK = 0x0f
private val HEX_CHARS = "0123456789abcdef".toCharArray()
private val ADDRESSABLE_KINDS = 30_000..39_999
private val REPLACEABLE_RANGE = 10_000..19_999

/**
 * Local host-JVM test stand-in for `dev.ipf.marmotkit.decodeReference`, loaded via
 * `ServiceLoader` ONLY when Android's `libmarmot_uniffi.so` cannot link in JVM unit tests.
 * Mirrors MDK's `nostr-directory/src/reference.rs` contract so Robolectric/JUnit tests run
 * without shipping any duplicate NIP-19 TLV decoder in `app/src/main`.
 */
@Suppress("TooManyFunctions") // Test-only stand-in mirroring MDK's three reference contexts.
internal class JvmTestMdkReferenceBackend : MdkReferenceTestBackend {
    /** Decodes [reference] under [context], throwing typed [ReferenceDecodeErrorFfi] on rejection. */
    override fun decode(
        reference: String,
        context: ReferenceContextFfi,
    ): DecodedReferenceFfi =
        when (context) {
            ReferenceContextFfi.IDENTITY -> decodeIdentity(reference)
            ReferenceContextFfi.EVENT -> decodeEvent(reference)
            ReferenceContextFfi.PROSE -> decodeProse(reference)
        }

    /** Decodes bare hex, `npub`, or `nprofile` under `IDENTITY`, folding foreign families to `Malformed`. */
    private fun decodeIdentity(reference: String): DecodedReferenceFfi {
        if (reference.isEmpty() || reference.length > MAX_REFERENCE_BYTES) failMalformed()
        if (isHex64(reference)) {
            return DecodedReferenceFfi(
                target = ReferenceTargetFfi.Identity(reference.lowercase(Locale.ROOT)),
                relayHints = emptyList(),
                authorHint = null,
                kindHint = null,
            )
        }
        val token = reference.removePrefix(NOSTR_PREFIX)
        val decoded = decodeBech32Payload(token) ?: failMalformed()
        return when (decoded.first) {
            "npub" -> decodeNpub(decoded.second)
            "nprofile" -> decodeNprofile(token, decoded.second)
            else -> failMalformed()
        }
    }

    /** Decodes a 32-byte `npub` payload into an identity target. */
    private fun decodeNpub(payload: List<Int>): DecodedReferenceFfi {
        if (payload.size != HASH_BYTES) failMalformed()
        return DecodedReferenceFfi(
            target = ReferenceTargetFfi.Identity(payload.toHexString()),
            relayHints = emptyList(),
            authorHint = null,
            kindHint = null,
        )
    }

    /** Decodes a bounded `nprofile` TLV payload preserving relay hints. */
    private fun decodeNprofile(
        token: String,
        payload: List<Int>,
    ): DecodedReferenceFfi {
        if (token.length > MAX_NPROFILE_BYTES) failMalformed()
        val fields = parseTlv(payload) ?: failMalformed()
        val pubkey = uniqueField(fields, TLV_SPECIAL, HASH_BYTES)?.toHexString() ?: failMalformed()
        return DecodedReferenceFfi(
            target = ReferenceTargetFfi.Identity(pubkey),
            relayHints = fields.relayHints(),
            authorHint = null,
            kindHint = null,
        )
    }

    /** Decodes bare/wrapped hex, `note`, `nevent`, or `naddr` under `EVENT`. */
    private fun decodeEvent(raw: String): DecodedReferenceFfi {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_REFERENCE_BYTES) failMalformed()
        return decodeEventToken(trimmed.removePrefix(NOSTR_PREFIX))
    }

    /** Decodes explicit NIP-19 references under `PROSE`, rejecting bare or wrapped hex as `Malformed`. */
    private fun decodeProse(raw: String): DecodedReferenceFfi {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_REFERENCE_BYTES) failMalformed()
        val token = trimmed.removePrefix(NOSTR_PREFIX)
        if (isHex64(token)) failMalformed()
        val identityResult = runCatching { decodeIdentity(trimmed) }
        if (identityResult.isSuccess) return identityResult.getOrThrow()
        val eventResult = runCatching { decodeEvent(trimmed) }
        if (eventResult.isSuccess) return eventResult.getOrThrow()
        val left = identityResult.exceptionOrNull() as? ReferenceDecodeErrorFfi ?: ReferenceDecodeErrorFfi.Malformed()
        val right = eventResult.exceptionOrNull() as? ReferenceDecodeErrorFfi ?: ReferenceDecodeErrorFfi.Malformed()
        throw worstError(left, right)
    }

    /** Dispatches one stripped event-context token across hex and NIP-19 HRPs. */
    @Suppress("CyclomaticComplexMethod")
    private fun decodeEventToken(token: String): DecodedReferenceFfi {
        if (isHex64(token)) {
            return DecodedReferenceFfi(
                target = ReferenceTargetFfi.Event(token.lowercase(Locale.ROOT)),
                relayHints = emptyList(),
                authorHint = null,
                kindHint = null,
            )
        }
        val (hrp, payload) = decodeBech32Payload(token) ?: failMalformed()
        return when (hrp) {
            "note" -> {
                if (payload.size != HASH_BYTES) failMalformed()
                DecodedReferenceFfi(
                    target = ReferenceTargetFfi.Event(payload.toHexString()),
                    relayHints = emptyList(),
                    authorHint = null,
                    kindHint = null,
                )
            }
            "nevent" -> decodeNevent(payload)
            "naddr" -> decodeNaddr(payload)
            "npub" -> {
                if (payload.size != HASH_BYTES) failMalformed()
                failUnsupported()
            }
            "nprofile" -> {
                val fields = parseTlv(payload) ?: failMalformed()
                if (uniqueField(fields, TLV_SPECIAL, HASH_BYTES) == null) failMalformed()
                failUnsupported()
            }
            "nsec" -> {
                if (payload.size != HASH_BYTES) failMalformed()
                failSecret()
            }
            else -> failMalformed()
        }
    }

    /** Decodes an `nevent` TLV payload preserving relay, author, and kind hints. */
    private fun decodeNevent(payload: List<Int>): DecodedReferenceFfi {
        val fields = parseTlv(payload) ?: failMalformed()
        val id = uniqueField(fields, TLV_SPECIAL, HASH_BYTES)?.toHexString() ?: failMalformed()
        if (!optionalFieldIsValid(fields, TLV_AUTHOR, HASH_BYTES)) failMalformed()
        if (!optionalFieldIsValid(fields, TLV_KIND, KIND_BYTES)) failMalformed()
        val author = uniqueField(fields, TLV_AUTHOR, HASH_BYTES)?.toHexString()
        val kindBytes = uniqueField(fields, TLV_KIND, KIND_BYTES)
        val kind =
            kindBytes?.let { bytes ->
                val value = bytes.toUIntBigEndian() ?: failMalformed()
                if (value > MAX_USHORT) failMalformed()
                value.toUShort()
            }
        return DecodedReferenceFfi(
            target = ReferenceTargetFfi.Event(id),
            relayHints = fields.relayHints(),
            authorHint = author,
            kindHint = kind,
        )
    }

    /** Decodes an `naddr` TLV payload enforcing MDK's addressable/replaceable kind admission rule. */
    private fun decodeNaddr(payload: List<Int>): DecodedReferenceFfi {
        val fields = parseTlv(payload) ?: failMalformed()
        val identifier = uniqueField(fields, TLV_SPECIAL)?.decodeUtf8() ?: failMalformed()
        val author = uniqueField(fields, TLV_AUTHOR, HASH_BYTES)?.toHexString() ?: failMalformed()
        val kindValue = uniqueField(fields, TLV_KIND, KIND_BYTES)?.toUIntBigEndian() ?: failMalformed()
        if (kindValue > MAX_USHORT) failMalformed()
        val kindInt = kindValue.toInt()
        val addressable = kindInt in ADDRESSABLE_KINDS
        val replaceable = kindInt == 0 || kindInt == 3 || kindInt in REPLACEABLE_RANGE
        if (!addressable && !(replaceable && identifier.isEmpty())) failUnsupported()
        return DecodedReferenceFfi(
            target = ReferenceTargetFfi.Coordinate(kindValue.toUShort(), author, identifier),
            relayHints = fields.relayHints(),
            authorHint = null,
            kindHint = null,
        )
    }

    /** Throws a bounded `Malformed` error. */
    private fun failMalformed(): Nothing = throw ReferenceDecodeErrorFfi.Malformed()

    /** Throws a bounded `UnsupportedFamily` error. */
    private fun failUnsupported(): Nothing = throw ReferenceDecodeErrorFfi.UnsupportedFamily()

    /** Throws a bounded `SecretRejected` error. */
    private fun failSecret(): Nothing = throw ReferenceDecodeErrorFfi.SecretRejected()

    /** Selects the highest-priority rejection reason (`SecretRejected` > `UnsupportedFamily` > `Malformed`). */
    private fun worstError(
        left: ReferenceDecodeErrorFfi,
        right: ReferenceDecodeErrorFfi,
    ): ReferenceDecodeErrorFfi =
        when {
            left is ReferenceDecodeErrorFfi.SecretRejected || right is ReferenceDecodeErrorFfi.SecretRejected ->
                ReferenceDecodeErrorFfi.SecretRejected()
            left is ReferenceDecodeErrorFfi.UnsupportedFamily || right is ReferenceDecodeErrorFfi.UnsupportedFamily ->
                ReferenceDecodeErrorFfi.UnsupportedFamily()
            else -> ReferenceDecodeErrorFfi.Malformed()
        }

    /** True when [value] is a 64-character ASCII hex string. */
    private fun isHex64(value: String): Boolean =
        value.length == HEX_LENGTH &&
            value.all { ch -> ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F' }

    /** Decodes a Bech32 [token] and regroups its 5-bit payload into 8-bit bytes. */
    private fun decodeBech32Payload(token: String): Pair<String, List<Int>>? =
        NostrBech32Codec.decode(token)?.let { decoded ->
            NostrBech32Codec
                .convertBits(decoded.data, fromBits = BITS_FROM, toBits = BITS_TO, pad = false)
                ?.let { bytes -> decoded.hrp to bytes }
        }

    /** Parses a NIP-19 TLV byte sequence into field buckets, or null on truncation. */
    private fun parseTlv(payload: List<Int>): Map<Int, List<List<Int>>>? {
        var offset = 0
        var valid = true
        val fields = LinkedHashMap<Int, MutableList<List<Int>>>()
        while (offset < payload.size && valid) {
            if (offset + TLV_HEADER_BYTES > payload.size) {
                valid = false
            } else {
                val type = payload[offset]
                val length = payload[offset + 1]
                offset += TLV_HEADER_BYTES
                if (offset + length > payload.size) {
                    valid = false
                } else {
                    val value = payload.subList(offset, offset + length)
                    if (type != TLV_RELAY || value.isNotEmpty()) {
                        fields.getOrPut(type) { mutableListOf() }.add(value)
                    }
                    offset += length
                }
            }
        }
        return fields.takeIf { valid }
    }

    /** Returns the single value for [type], optionally requiring exact [size] bytes, or null. */
    private fun uniqueField(
        fields: Map<Int, List<List<Int>>>,
        type: Int,
        size: Int? = null,
    ): List<Int>? = fields[type]?.singleOrNull()?.takeIf { size == null || it.size == size }

    /** True when optional [type] is absent or occurs once with exactly [size] bytes. */
    private fun optionalFieldIsValid(
        fields: Map<Int, List<List<Int>>>,
        type: Int,
        size: Int,
    ): Boolean = fields[type]?.let { values -> values.size == 1 && values.single().size == size } ?: true

    /** Extracts trimmed non-empty UTF-8 relay hints in encoded order. */
    private fun Map<Int, List<List<Int>>>.relayHints(): List<String> =
        this[TLV_RELAY]
            .orEmpty()
            .mapNotNull { it.decodeUtf8()?.trim()?.takeIf(String::isNotEmpty) }

    /** Strictly decodes UTF-8 bytes or returns null on malformed sequences. */
    private fun List<Int>.decodeUtf8(): String? =
        runCatching {
            Charsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(map(Int::toByte).toByteArray()))
                .toString()
        }.getOrNull()

    /** Encodes unsigned byte values as lowercase hex. */
    private fun List<Int>.toHexString(): String =
        buildString(size * 2) {
            for (byte in this@toHexString) {
                append(HEX_CHARS[(byte ushr NIBBLE_BITS) and NIBBLE_MASK])
                append(HEX_CHARS[byte and NIBBLE_MASK])
            }
        }

    /** Parses a 4-byte big-endian unsigned integer, or null if wrong length. */
    private fun List<Int>.toUIntBigEndian(): UInt? {
        if (size != KIND_BYTES) return null
        var result = 0u
        for (byte in this) result = (result shl BITS_TO) or byte.toUInt()
        return result
    }
}
