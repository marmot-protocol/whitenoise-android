package dev.ipf.whitenoise.android.media

import android.content.ContentResolver
import android.net.Uri
import java.util.UUID

/** Neutral random names for outgoing photos and videos, shaped like the camera's `capture_<random>` names. */
internal object OutgoingMediaNames {
    private val random = java.security.SecureRandom()

    /** A random neutral name for an image of [mediaType]. */
    fun defaultImageFileName(mediaType: String): String =
        randomFileName(
            when (mediaType) {
                "image/png" -> "png"
                "image/webp" -> "webp"
                "image/gif" -> "gif"
                else -> "jpg"
            },
        )

    /** A random neutral name for a video of [mediaType], with the extension its type implies. */
    fun defaultVideoFileName(mediaType: String): String =
        randomFileName(
            when (mediaType.lowercase()) {
                "video/quicktime" -> "mov"
                "video/webm" -> "webm"
                "video/3gpp" -> "3gp"
                "video/x-matroska" -> "mkv"
                else -> "mp4"
            },
        )

    fun randomFileName(extension: String): String {
        val suffix = java.lang.Long.toUnsignedString(random.nextLong())
        return "capture_$suffix.$extension"
    }

    /** Sanitizes an untrusted provider display name and normalizes its extension to `.jpg`. */
    fun safeRecompressedJpegFileName(providerDisplayName: String?): String {
        val safeBase = MediaPipeline.safeDisplayName(providerDisplayName ?: "image.jpg")
        return MediaPipeline.safeDisplayName(MediaPipeline.swapExtensionToJpg(safeBase))
    }
}

/**
 * Like [MediaPipeline.sniffImageMediaType] on a document pick's prefix, but also recognizes HEIC and AVIF stills (a
 * still-image ISO BMFF brand) and TIFF-based photos, which the original-bytes path cannot clean. The result routes the
 * pick to the image sanitizer, which re-encodes it or refuses it.
 */
internal object DocumentImageSniff {
    private const val TIFF_MAGIC_BYTES = 4
    private val TIFF_LITTLE_ENDIAN_MAGIC = byteArrayOf(0x49, 0x49, 0x2A, 0x00)
    private val TIFF_BIG_ENDIAN_MAGIC = byteArrayOf(0x4D, 0x4D, 0x00, 0x2A)

    /** How a document pick is handled: sanitized as an image, read as a raw file, or refused unread. */
    enum class Route { IMAGE, RAW, UNREADABLE }

    /**
     * Routes a document pick of [reportedMime]. A pick whose prefix cannot be read is [Route.UNREADABLE], never
     * [Route.RAW], so a failed inspection cannot let a HEIC or TIFF photo bypass the image sanitizer.
     */
    fun route(
        reportedMime: String,
        contentResolver: ContentResolver,
        uri: Uri,
    ): Route {
        if (reportedMime.startsWith("image/", ignoreCase = true)) return Route.IMAGE
        val header = readHeader(contentResolver, uri)
        return when {
            header == null -> Route.UNREADABLE
            mediaType(header) != null -> Route.IMAGE
            else -> Route.RAW
        }
    }

    /** The first bytes of [uri], or null when the provider could not be read. */
    private fun readHeader(
        contentResolver: ContentResolver,
        uri: Uri,
    ): ByteArray? =
        try {
            contentResolver.openInputStream(uri)?.use { stream ->
                MediaPipeline.readPrefixBytes(stream, MediaPipeline.ANIMATED_SNIFF_MAX_BYTES)
            }
        } catch (_: java.io.IOException) {
            null
        } catch (_: SecurityException) {
            null
        } catch (_: RuntimeException) {
            null
        }

    fun mediaType(header: ByteArray): String? =
        MediaPipeline.sniffImageMediaType(header)
            ?: "image/heif".takeIf { isIsoBmffImage(header) }
            ?: "image/tiff".takeIf { isTiff(header) }

    /** Whether [header] is a complete ISO BMFF file type box naming a still image brand (sequences stay raw). */
    private fun isIsoBmffImage(header: ByteArray): Boolean =
        MediaPipeline.isIsoBmff(header) &&
            MediaPipeline.isoBmffAnimationStatus(header) == ImageAnimationStatus.STATIC

    private fun isTiff(header: ByteArray): Boolean =
        header.size >= TIFF_MAGIC_BYTES &&
            (
                header.copyOfRange(0, TIFF_MAGIC_BYTES).contentEquals(TIFF_LITTLE_ENDIAN_MAGIC) ||
                    header.copyOfRange(0, TIFF_MAGIC_BYTES).contentEquals(TIFF_BIG_ENDIAN_MAGIC)
            )
}

/**
 * Which draft each of one conversation's picks belongs to, so a draft's picks share one outgoing worker and no later
 * draft ever reaches it (#3373). A draft runs from its first pick until the user sends it or empties the composer.
 * A pick joins the current draft when it is first decoded or enters the composer, and keeps that draft for good: work
 * still running for a pick that was sent or removed, such as a preparation resumed after the composer was emptied,
 * decodes in its own draft, never in a later one. A draft that has been sent or emptied never gains another pick.
 *
 * A pick is a composer slot id, which a restored draft attachment keeps as its own, or a document's URI. A document
 * picked again after it left the composer joins the draft it enters. A draft that has ended is handed to [retire] once
 * nothing can still decode in it: no pick in the composer belongs to it and none of its sends is still running, the
 * last of which decodes the just-sent thumbnails. A late decode of one of its picks after that starts a fresh
 * generation of the same draft's domain, which only that draft's picks reach.
 */
internal class OutgoingDrafts(
    private val newDraft: () -> String = { UUID.randomUUID().toString() },
    private val retire: (draft: String) -> Unit,
) {
    private val lock = Any()
    private var current = newDraft()

    /** Whether any pick joined [current], so emptying the composer before the first pick changes nothing. */
    private var currentUsed = false

    /** The draft each pick joined, kept after the pick leaves the composer. */
    private val joined = HashMap<String, String>()

    /** The picks now in the composer, as [retain] last recorded them. */
    private var staged: Set<String> = emptySet()

    /** Picks that left the composer, so one that enters it again joins the draft it enters. */
    private val departed = HashSet<String>()

    /** How many sends of each ended draft are still running. */
    private val runningSends = HashMap<String, Int>()

    /** The draft [pick] decodes in: the one it joined, or the current draft, which it joins now. */
    fun draftOf(pick: String): String = synchronized(lock) { joinLocked(pick) }

    /**
     * Starts a send of [picks]. Each keeps the draft it joined, and the current draft ends, so a pick made from now on
     * starts a new one. With [ownDraft], picks that joined no draft yet join a new draft of their own and the current
     * draft is never ended, as for a send resumed after the process restarted, whose picks the caller scopes so they
     * never equal a composer pick. Returns the drafts the send decodes
     * in, for [endSend] once the send's own decodes are done.
     */
    fun beginSend(
        picks: Collection<String>,
        ownDraft: Boolean = false,
    ): Set<String> =
        synchronized(lock) {
            val own = if (ownDraft) newDraft() else null
            val drafts =
                picks.mapTo(HashSet()) { pick ->
                    if (own != null) joined.getOrPut(pick) { own } else joinLocked(pick)
                }
            drafts.forEach { draft -> runningSends[draft] = (runningSends[draft] ?: 0) + 1 }
            // A send of its own draft leaves the composer's current draft running.
            if (!ownDraft && current in drafts) startDraftLocked()
            drafts
        }

    /** Ends a send that [beginSend] started, retiring each of its [drafts] that nothing can still decode in. */
    fun endSend(drafts: Set<String>) {
        val retired =
            synchronized(lock) {
                drafts.forEach { draft ->
                    val left = (runningSends[draft] ?: 0) - 1
                    if (left > 0) runningSends[draft] = left else runningSends.remove(draft)
                }
                drafts.filter(::idleLocked)
            }
        retired.forEach(retire)
    }

    /**
     * Records the [picks] now in the composer. A pick entering it joins the current draft unless it already belongs to
     * one, and a pick entering it again after it left joins the current draft anew. A pick that left releases its
     * draft, and an empty composer ends the current draft, so whatever the user picks next starts a new one.
     */
    fun retain(picks: Set<String>) {
        val retired =
            synchronized(lock) {
                val left = staged - picks
                (picks - staged).forEach { pick ->
                    if (departed.remove(pick)) joined.remove(pick)
                    joinLocked(pick)
                }
                departed += left
                staged = picks
                val ended = left.mapNotNullTo(HashSet()) { joined[it] }
                if (picks.isEmpty() && currentUsed) {
                    ended += current
                    startDraftLocked()
                }
                ended.filter(::idleLocked)
            }
        retired.forEach(retire)
    }

    /** Whether a send [beginSend] started has not ended yet. */
    fun hasRunningSend(): Boolean = synchronized(lock) { runningSends.isNotEmpty() }

    /** Retires every draft a pick joined, and the current one if used, for a conversation that is gone. */
    fun retireAll() {
        val drafts =
            synchronized(lock) {
                joined.values.toHashSet().also { if (currentUsed) it += current }
            }
        drafts.forEach(retire)
    }

    /** The draft [pick] joined, joining the current draft first if it has none. */
    private fun joinLocked(pick: String): String =
        joined.getOrPut(pick) {
            currentUsed = true
            current
        }

    /** Whether ended [draft] has no running send and no pick in the composer, so nothing decodes in it for now. */
    private fun idleLocked(draft: String): Boolean {
        val stillStaged = staged.any { joined[it] == draft }
        return draft != current && draft !in runningSends && !stillStaged
    }

    /** Starts a new current draft that no pick has joined yet. */
    private fun startDraftLocked() {
        current = newDraft()
        currentUsed = false
    }
}
