package dev.ipf.whitenoise.android.media

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream

/** Internal index records and unchanged envelope constants for [DiskByteCache]. */
internal object DiskByteCacheInternals {
    /** Parsed cache envelope header: optional ciphertext tag, raw header bytes, version and declared plaintext size. */
    data class EnvelopeHeader(
        val ciphertextTag: String?,
        val bytes: ByteArray,
        val version: Byte,
        val plaintextBytes: Long?,
    ) {
        val headerBytes: Int
            get() = bytes.size
    }

    /** Outcome of authenticating an envelope header during hydration. */
    sealed interface HeaderRead {
        class Valid(
            val metadata: AuthenticatedMetadata,
        ) : HeaderRead

        data object Corrupt : HeaderRead

        data object Transient : HeaderRead
    }

    /** Envelope header plus its authenticated metadata IV and tag. */
    data class AuthenticatedMetadata(
        val envelope: EnvelopeHeader,
        val metadataIv: ByteArray,
        val metadataAuthTag: ByteArray,
    ) {
        /**
         * Identifies one written file generation: the authenticated metadata IV and tag are fresh per
         * write, so a same-key replacement on the same path never shares them with the indexed entry.
         */
        fun envelopeId(): ByteArray = metadataIv + metadataAuthTag

        /** Whether this file is the generation the index recorded, so a reader never pairs mixed generations. */
        fun matches(expectedEnvelopeId: ByteArray): Boolean = envelopeId().contentEquals(expectedEnvelopeId)
    }

    /** Result of writing an envelope: exact byte length and its generation identity. */
    class WrittenEnvelope(
        val bytes: Long,
        val envelopeId: ByteArray,
    )

    /** State captured under the publication lock for one in-flight put. */
    data class PutContext(
        val tmp: File,
        val output: FileOutputStream,
        val existingSnapshot: Entry?,
        val unresolvedAtStart: Boolean,
    )

    /**
     * Indexed entry: backing file, sizes, optional ciphertext tag, generation identity and last touch time. The
     * envelope's [label] is its tag, with a note behind it when [tagWithNote] made it.
     */
    class Entry(
        val file: File,
        val size: Int,
        val plaintextSize: Long,
        label: String?,
        val envelopeId: ByteArray,
        @Volatile var lastTouchedMs: Long = 0L,
    ) {
        val tag: String? = label?.substringBeforeLast(NOTE_SEPARATOR)
        val note: String? = label?.substringAfterLast(NOTE_SEPARATOR, "")?.ifEmpty { null }
    }

    /**
     * Joins [tag] and a short [note] that the index keeps with it. The note can be read without decrypting the entry,
     * also after a restart. Entries written without one stay valid, and a pair that is too long loses its note.
     */
    fun tagWithNote(
        tag: String,
        note: String,
    ): String = "$tag$NOTE_SEPARATOR$note".takeIf { it.toByteArray().size <= MAX_TAG_BYTES } ?: tag

    /** Snapshot built off the index monitor during startup hydration. */
    data class HydratedIndex(
        val index: LinkedHashMap<String, Entry>,
        val residentBytes: Long,
        val unresolvedEnvelopes: Set<String>,
        val enumerationFailed: Boolean = false,
    )

    const val TAG = "DiskByteCache"
    const val SUFFIX = ".enc"
    const val LEGACY_SUFFIX = ".bin"
    const val TMP_SUFFIX = ".tmp"
    const val LEGACY_ENVELOPE_VERSION: Byte = 2
    const val CHUNKED_ENVELOPE_VERSION: Byte = 3
    const val MAX_TAG_BYTES = 255
    private const val NOTE_SEPARATOR = '\u001F'
    const val METADATA_AUTH_BYTES = AES_GCM_IV_BYTES + AES_GCM_TAG_BYTES
    const val PAYLOAD_CRYPTO_OVERHEAD_BYTES = AES_GCM_IV_BYTES + AES_GCM_TAG_BYTES
    const val ENVELOPE_CRYPTO_OVERHEAD_BYTES = METADATA_AUTH_BYTES + PAYLOAD_CRYPTO_OVERHEAD_BYTES
    const val FIXED_ENVELOPE_HEADER_BYTES = 6
    const val MIN_ENVELOPE_BYTES = FIXED_ENVELOPE_HEADER_BYTES + ENVELOPE_CRYPTO_OVERHEAD_BYTES + 1L

    // Large entries use independently authenticated chunks. This keeps
    // read-time crypto scratch bounded without paying thousands of
    // provider initializations for a supported multi-megabyte attachment.
    const val ENCRYPTION_CHUNK_BYTES = 256 * 1024
    const val LEGACY_SINGLE_PAYLOAD_MAX_BYTES = 1024 * 1024
    const val DEFAULT_MAX_ENTRY_BYTES: Long = 16L * 1024L * 1024L
    const val FILE_NAME_MEMO_MAX_KEYS = 512
    val ENVELOPE_MAGIC = byteArrayOf('W'.code.toByte(), 'N'.code.toByte(), 'D'.code.toByte(), 'C'.code.toByte())
    val METADATA_AAD_DOMAIN = "WN-DC-META".toByteArray(Charsets.UTF_8)
    val PAYLOAD_AAD_DOMAIN = "WN-DC-PAY".toByteArray(Charsets.UTF_8)

    /** Rejects trailing unauthenticated or undeclared bytes after the expected payload. */
    fun requirePayloadExhausted(input: InputStream) {
        if (input.read() >= 0) throw IOException("encrypted cache payload exceeds entry limit")
    }

    /** Enforces entry and live-heap budgets before allocating plaintext storage. */
    fun ensurePlaintextAllocationFits(
        plaintextBytes: Long,
        entryByteLimit: Long,
        availableBytes: () -> Long,
    ) {
        val allocationLimit = minOf(entryByteLimit, Int.MAX_VALUE.toLong())
        if (plaintextBytes !in 1L..allocationLimit) throw IOException("decrypted cache payload exceeds entry limit")
        if (plaintextBytes > availableBytes()) {
            throw IOException("decrypted cache payload exceeds memory budget")
        }
    }

    /** Enforces non-empty, bounded plaintext after authenticated decryption. */
    fun validatePlaintext(
        plaintext: ByteArray,
        entryByteLimit: Long,
    ) {
        if (plaintext.isEmpty()) throw IOException("empty decrypted cache payload")
        if (plaintext.size.toLong() > entryByteLimit) throw IOException("decrypted cache payload exceeds entry limit")
    }
}
