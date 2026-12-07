package dev.ipf.whitenoise.android.media.sandbox

import android.os.ParcelFileDescriptor
import java.io.File
import java.security.MessageDigest

/**
 * One still-image request's source as the transport admits it: its length and content digest, which key the
 * session's refusal ledger, and the input it lends only once the request holds its worker.
 */
internal interface MediaRequestSource {
    /** The source's length in bytes. */
    val size: Long

    /** SHA-256 of the source's content, so a quarantine follows the content rather than where it is held. */
    fun digest(): ByteArray

    /** Lends the source to [block] as a read-only descriptor from [sources], or returns null when it cannot. */
    fun <T> withInput(
        sources: MediaSourceAccess,
        block: (ParcelFileDescriptor) -> T?,
    ): T?
}

/** Caller-owned bytes, staged into a private descriptor for the exchange. */
internal class MediaBytesSource(
    private val bytes: ByteArray,
) : MediaRequestSource {
    override val size: Long get() = bytes.size.toLong()

    /** Digests the bytes in memory, as they are already there. */
    override fun digest(): ByteArray = MessageDigest.getInstance(DIGEST).digest(bytes)

    /** Stages the bytes, unlinked, and lends the staged copy. */
    override fun <T> withInput(
        sources: MediaSourceAccess,
        block: (ParcelFileDescriptor) -> T?,
    ): T? = sources.withInput(bytes, block)
}

/**
 * A private file the app already holds, digested before admission and lent read-only, without a staged copy, only
 * once the request holds its worker. A file whose length changed since it was digested is not lent.
 */
internal class MediaFileSource private constructor(
    private val file: File,
    override val size: Long,
    private val contentDigest: ByteArray,
) : MediaRequestSource {
    /** The digest taken when the source was read. */
    override fun digest(): ByteArray = contentDigest.copyOf()

    /** Opens the file read-only now, so a request still waiting for a worker never holds it. */
    override fun <T> withInput(
        sources: MediaSourceAccess,
        block: (ParcelFileDescriptor) -> T?,
    ): T? = sources.withMediaFileInput(file) { input -> input.takeIf { it.statSize == size }?.let(block) }

    companion object {
        /** Test fault hook, null in production: runs just before [of] reads a file, so a test can hold that read. */
        @Volatile internal var beforeDigestForTest: (() -> Unit)? = null

        /**
         * Reads [file] once in bounded chunks to digest it, never holding more than one chunk. Null when the file is
         * missing, empty, over the decoder's input limit, or changes length while it is read.
         */
        fun of(file: File): MediaFileSource? {
            val size = file.length()
            if (!file.isFile || size !in 1..MediaDecodePolicy.MAX_INPUT_BYTES.toLong()) return null
            val digest = MessageDigest.getInstance(DIGEST)
            val chunk = ByteArray(MediaDecodePolicy.STAGING_CHUNK_BYTES)
            beforeDigestForTest?.invoke()
            val whole =
                file.inputStream().use { stream ->
                    var read = 0L
                    var count = stream.read(chunk)
                    while (count > 0 && read + count <= size) {
                        digest.update(chunk, 0, count)
                        read += count
                        count = stream.read(chunk)
                    }
                    read == size && count < 0
                }
            return MediaFileSource(file, size, digest.digest()).takeIf { whole }
        }
    }
}

private const val DIGEST = "SHA-256"
