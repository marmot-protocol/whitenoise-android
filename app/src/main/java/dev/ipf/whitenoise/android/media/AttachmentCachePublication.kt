package dev.ipf.whitenoise.android.media

import androidx.annotation.VisibleForTesting
import dev.ipf.whitenoise.android.state.StalenessGuard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicLong

/**
 * Bounded coordinator for voice/video attachment cache publication and
 * invalidation. Mirrors [DiskByteCache]'s wipe generation guard (#154) and
 * coordinates publish vs invalidate through 64 fixed generation stripes (#1241).
 *
 * Invalidation generation is tracked per stripe, not per attachment key: a bump
 * on one stripe may conservatively reject an unrelated in-flight publish that
 * hashes to the same stripe; callers can retry after invalidation completes.
 * Playback purges of removed messages fence by message id instead (#674).
 */
internal object AttachmentCachePublication {
    private const val STRIPE_COUNT = 64
    private val tmpCounter = AtomicLong()
    private val stripes = Array(STRIPE_COUNT) { Stripe() }

    private val wipeLifetime = StalenessGuard()
    private val playbackBackgroundLifetime = StalenessGuard()
    private val messageFence = MessagePublicationFence()
    private val messageFenceListeners = CopyOnWriteArraySet<() -> Unit>()

    @Volatile
    private var wipesInProgress = 0

    @VisibleForTesting
    @Volatile
    var commitAwaiterForTests: (() -> Unit)? = null

    @VisibleForTesting
    @Volatile
    var renameFileForTests: ((File, File) -> Boolean)? = null

    @VisibleForTesting
    @Volatile
    var deleteFileForTests: ((File) -> Boolean)? = null

    data class Permit(
        val wipeGeneration: Long,
        val stripeGeneration: Long,
        val messageGeneration: Long,
        /** The attachment's ciphertext hash, so a purge that knows only the hash can fence this publication. */
        val ciphertextSha256: String? = null,
        /** Playback-background sweep generation captured for ephemeral playback publications. */
        val playbackBackgroundGeneration: Long = 0L,
        /** True when this permit must be rejected after a background playback sweep fences pending publications. */
        val fencedByPlaybackBackground: Boolean = false,
    )

    private class Stripe {
        val lifetime = StalenessGuard()
        var invalidatingCount = 0
    }

    /** Opens a process-wide wipe fence before any cache files are removed. */
    @Synchronized
    fun onWipeStarted() {
        wipeLifetime.advance()
        wipesInProgress++
    }

    @Synchronized
    fun onWipeFinished() {
        check(wipesInProgress > 0) { "attachment cache wipe finished without a matching start" }
        wipesInProgress--
    }

    fun attachmentKey(
        messageIdHex: String,
        attachmentIndex: Int,
        sourceEpoch: ULong,
    ): String = "$messageIdHex#$attachmentIndex#$sourceEpoch"

    /** Captures the current playback background-sweep generation before slow pre-publication hops. */
    fun currentPlaybackBackgroundGeneration(): Long = playbackBackgroundLifetime.capture()

    /** True when no playback background sweep has advanced past [generation]. */
    fun isPlaybackBackgroundCurrent(generation: Long): Boolean = playbackBackgroundLifetime.isCurrent(generation)

    /** Advances the background playback sweep fence so in-flight ephemeral publications cannot land late. */
    fun fencePlaybackBackgroundPublications() {
        playbackBackgroundLifetime.advance()
    }

    /**
     * Capture a publication permit before any retained/controller plaintext load.
     * Returns null when the stripe is mid-invalidation or [expectedPlaybackBackgroundGeneration] was superseded.
     */
    fun capturePermit(
        attachmentKey: String,
        ciphertextSha256: String? = null,
        fenceOnPlaybackBackground: Boolean = false,
        expectedPlaybackBackgroundGeneration: Long? = null,
    ): Permit? {
        if (wipesInProgress > 0) return null
        val stripe = stripeFor(attachmentKey)
        synchronized(stripe) {
            // Take the coordinator only after the stripe so a same-stripe
            // waiter cannot convoy unrelated permit captures behind it.
            synchronized(this) {
                if (wipesInProgress > 0) return null
                if (stripe.invalidatingCount > 0) return null
                val bgGen = playbackBackgroundLifetime.capture()
                if (expectedPlaybackBackgroundGeneration != null && bgGen != expectedPlaybackBackgroundGeneration) {
                    return null
                }
                return Permit(
                    wipeGeneration = wipeLifetime.capture(),
                    stripeGeneration = stripe.lifetime.capture(),
                    messageGeneration = messageFence.capture(),
                    ciphertextSha256 = ciphertextSha256,
                    playbackBackgroundGeneration = bgGen,
                    fencedByPlaybackBackground = fenceOnPlaybackBackground,
                )
            }
        }
    }

    /**
     * Load plaintext under a permit captured before [loadBytes], then publish.
     */
    @Throws(IOException::class)
    suspend fun publishAfterLoad(
        attachmentKey: String,
        finalFile: File,
        ciphertextSha256: String? = null,
        loadBytes: suspend () -> ByteArray,
    ): Boolean {
        val permit = capturePermit(attachmentKey, ciphertextSha256) ?: return false
        return withContext(Dispatchers.IO) {
            val bytes = loadBytes()
            publishWithPermit(attachmentKey, finalFile, bytes, permit)
        }
    }

    /**
     * Loads and consumes exactly one source. File-backed leases may be moved into the
     * publication directory; callers must not reuse the source after returning it.
     */
    @Throws(IOException::class)
    suspend fun publishSourceAfterLoad(
        attachmentKey: String,
        finalFile: File,
        ciphertextSha256: String? = null,
        previewMediaType: String? = null,
        loadSource: suspend () -> AttachmentPlaintext,
    ): Boolean {
        val permit = capturePermit(attachmentKey, ciphertextSha256) ?: return false
        return withContext(Dispatchers.IO) {
            loadSource().use { source ->
                previewMediaType?.let { source.requirePreview(it) }
                publishSourceWithPermit(attachmentKey, finalFile, source, permit)
            }
        }
    }

    /** Commits one closeable plaintext source behind the captured wipe and invalidation fence. */
    @Suppress("ReturnCount", "ThrowsCount")
    internal fun publishSourceWithPermit(
        attachmentKey: String,
        finalFile: File,
        source: AttachmentPlaintext,
        permit: Permit,
    ): Boolean {
        if (source.size <= 0L) throw IOException("refusing to publish an empty attachment cache ${finalFile.name}")
        AttachmentPlaintextCache.requireEntryWithinLimit(finalFile, source.size)
        if (!prepareParentForTempWrite(attachmentKey, finalFile, permit)) return false
        val tmp = writeTempFile(finalFile, source) ?: return false
        AttachmentPlaintextCache.protectPublicationFile(finalFile)
        return try {
            commitAwaiterForTests?.invoke()
            val stripe = stripeFor(attachmentKey)
            val published =
                synchronized(stripe) {
                    var accepted = false
                    wipeLifetime.runIfCurrent(permit.wipeGeneration) {
                        if (!permitStillValid(attachmentKey, stripe, permit)) {
                            runCatching { tmp.delete() }
                            return@runIfCurrent
                        }
                        val renamed =
                            try {
                                renameFileForTests?.invoke(tmp, finalFile) ?: tmp.renameTo(finalFile)
                            } catch (throwable: Throwable) {
                                runCatching { tmp.delete() }
                                throw IOException("failed to publish attachment cache ${finalFile.name}", throwable)
                            }
                        if (!renamed) {
                            runCatching { tmp.delete() }
                            if (!permitStillValid(attachmentKey, stripe, permit)) return@runIfCurrent
                            throw IOException("failed to publish attachment cache ${finalFile.name}")
                        }
                        if (!permitStillValid(attachmentKey, stripe, permit)) {
                            deleteFinalFile(finalFile)
                            return@runIfCurrent
                        }
                        accepted = true
                    }
                    if (!accepted) runCatching { tmp.delete() }
                    accepted
                }
            if (published) AttachmentPlaintextCache.onPublished(finalFile)
            published
        } finally {
            AttachmentPlaintextCache.unprotectPublicationFile(tmp)
            AttachmentPlaintextCache.unprotectPublicationFile(finalFile)
        }
    }

    /** Publishes retained bytes through the same fenced and durable source path as file leases. */
    @Throws(IOException::class)
    fun publishWithPermit(
        attachmentKey: String,
        finalFile: File,
        bytes: ByteArray,
        permit: Permit,
    ): Boolean =
        AttachmentPlaintext.Bytes(bytes).use { source ->
            publishSourceWithPermit(attachmentKey, finalFile, source, permit)
        }

    /** Invalidates one stripe around plaintext eviction and final-file deletion. */
    @Throws(IOException::class)
    suspend fun invalidateAttachmentCache(
        attachmentKey: String,
        finalFile: File,
        evictPlaintext: suspend () -> Unit,
    ) {
        val stripe = stripeFor(attachmentKey)
        var evictionError: Throwable? = null
        var deleteError: IOException? = null
        withContext(Dispatchers.IO) {
            synchronized(stripe) {
                stripe.invalidatingCount++
                stripe.lifetime.advance()
                try {
                    deleteFinalFile(finalFile)
                } catch (e: IOException) {
                    // A failed first delete must not skip plaintext eviction.
                    deleteError = e
                }
            }
            try {
                try {
                    evictPlaintext()
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (t: Throwable) {
                    evictionError = t
                }
            } finally {
                synchronized(stripe) {
                    try {
                        stripe.lifetime.advance()
                        deleteFinalFile(finalFile)
                    } catch (e: IOException) {
                        if (deleteError == null) deleteError = e
                    } finally {
                        stripe.invalidatingCount--
                    }
                }
            }
        }
        deleteError?.let { throw it }
        evictionError?.let { throw it }
    }

    /** Captures the current message-removal fence generation for shared-media staging callers. */
    fun captureMessageFence(): Long = messageFence.capture()

    /** Verifies no removal of [messageIdHex] or [ciphertextSha256] occurred after [captured]. */
    fun isMessageFenceCurrent(
        captured: Long,
        messageIdHex: String? = null,
        ciphertextSha256: String? = null,
    ): Boolean {
        val messageCurrent = messageIdHex.isNullOrBlank() || messageFence.isCurrent(messageIdHex, captured)
        val ciphertextCurrent =
            ciphertextSha256.isNullOrBlank() ||
                messageFence.isCurrent(MessagePublicationFence.ciphertextId(ciphertextSha256), captured)
        return messageCurrent && ciphertextCurrent
    }

    /** True when [messageIdHex] or [ciphertextSha256] has an exact removal record, ignoring overflow floor. */
    fun hasExactMessageRemoval(
        messageIdHex: String? = null,
        ciphertextSha256: String? = null,
    ): Boolean {
        val messageRemoved = !messageIdHex.isNullOrBlank() && messageFence.hasExactFence(messageIdHex)
        val ciphertextRemoved =
            !ciphertextSha256.isNullOrBlank() &&
                messageFence.hasExactFence(MessagePublicationFence.ciphertextId(ciphertextSha256))
        return messageRemoved || ciphertextRemoved
    }

    /** Registers a callback invoked whenever [fenceMessagePublications] fences a removed or expired message. */
    fun addMessageFenceListener(listener: () -> Unit): () -> Unit {
        messageFenceListeners.add(listener)
        return { messageFenceListeners.remove(listener) }
    }

    /**
     * Rejects every publication of [messageIdsHex], or of an attachment with one of [ciphertextSha256], whose permit
     * was captured before this call, file or not.
     */
    fun fenceMessagePublications(
        messageIdsHex: Collection<String>,
        ciphertextSha256: Collection<String> = emptyList(),
    ) {
        messageFence.fence(messageIdsHex + ciphertextSha256.map(MessagePublicationFence::ciphertextId))
        messageFenceListeners.forEach { it() }
    }

    /** Creates the temp-file parent only while both captured publication lifetimes remain current. */
    private fun prepareParentForTempWrite(
        attachmentKey: String,
        finalFile: File,
        permit: Permit,
    ): Boolean {
        val parent = finalFile.parentFile ?: return false
        val stripe = stripeFor(attachmentKey)
        synchronized(stripe) {
            if (!permitStillValid(attachmentKey, stripe, permit)) return false
            parent.mkdirs()
            return permitStillValid(attachmentKey, stripe, permit)
        }
    }

    /** Removes a final plaintext file or reports an IO failure without an exists/delete race. */
    @Throws(IOException::class)
    private fun deleteFinalFile(finalFile: File) {
        // delete() first, then treat an already-gone file as success — avoids the
        // exists()/delete() race where a concurrent removal makes delete() fail.
        val deleted =
            try {
                (deleteFileForTests?.invoke(finalFile) ?: finalFile.delete()) || !finalFile.exists()
            } catch (throwable: Throwable) {
                throw IOException("failed to delete corrupt attachment cache ${finalFile.absolutePath}", throwable)
            }
        if (!deleted) {
            throw IOException("failed to delete corrupt attachment cache ${finalFile.absolutePath}")
        }
    }

    /** Verifies that no wipe, same-stripe invalidation or purge of the key's message superseded [permit]. */
    private fun permitStillValid(
        attachmentKey: String,
        stripe: Stripe,
        permit: Permit,
    ): Boolean =
        wipeLifetime.isCurrent(permit.wipeGeneration) &&
            (
                !permit.fencedByPlaybackBackground ||
                    playbackBackgroundLifetime.isCurrent(permit.playbackBackgroundGeneration)
            ) &&
            stripe.lifetime.isCurrent(permit.stripeGeneration) &&
            stripe.invalidatingCount == 0 &&
            messageFence.isCurrent(attachmentKey.substringBefore('#'), permit.messageGeneration) &&
            (
                permit.ciphertextSha256 == null ||
                    messageFence.isCurrent(
                        MessagePublicationFence.ciphertextId(permit.ciphertextSha256),
                        permit.messageGeneration,
                    )
            )

    /** Exposes deterministic stripe selection for concurrency regression tests. */
    @VisibleForTesting
    internal fun stripeIndex(attachmentKey: String): Int = attachmentKey.hashCode() and (STRIPE_COUNT - 1)

    /** Maps an attachment key to its fixed publication/invalidation coordination stripe. */
    private fun stripeFor(attachmentKey: String): Stripe = stripes[stripeIndex(attachmentKey)]

    /** Moves or streams one source into a durable, publication-protected sibling temp file. */
    private fun writeTempFile(
        finalFile: File,
        source: AttachmentPlaintext,
    ): File? {
        val parent = finalFile.parentFile ?: return null
        val tmp = File(parent, "${finalFile.name}.cache-${tmpCounter.incrementAndGet()}-${System.nanoTime()}.tmp")
        val expectedSize = source.size
        AttachmentPlaintextCache.protectPublicationFile(tmp)
        return try {
            // Publication protection is path-based (trim exclusion), so it remains
            // valid when the lease inode is moved onto this already-protected path.
            if (source is AttachmentPlaintext.Lease && source.file.renameTo(tmp)) {
                FileOutputStream(tmp, true).use { output -> output.fd.sync() }
            } else {
                FileOutputStream(tmp).use { output ->
                    source.copyTo(output)
                    output.fd.sync()
                }
            }
            if (tmp.length() != expectedSize) {
                throw IOException("attachment cache source length changed while publishing ${finalFile.name}")
            }
            tmp
        } catch (throwable: Throwable) {
            runCatching { tmp.delete() }
            AttachmentPlaintextCache.unprotectPublicationFile(tmp)
            if (throwable is IOException) null else throw throwable
        }
    }
}
