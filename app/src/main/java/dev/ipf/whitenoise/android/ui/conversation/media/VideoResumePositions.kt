package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.media3.common.C
import androidx.media3.common.Player

/** Most videos one conversation's viewer remembers a resume position for; the least recently used goes first. */
internal const val MAX_VIDEO_RESUME_POSITIONS = 32

/**
 * Where each video closed in one conversation's media viewer stopped, so reopening it continues from there. The
 * conversation's viewer session state owns it, outside the dismissed playback subtree, and a new account,
 * conversation or runtime generation starts with an empty store. Entries are keyed by content, so a replaced
 * attachment never inherits the old position. Every player gets a writer number when it is created, and a
 * player created earlier cannot overwrite what a later player of the same attachment recorded.
 */
internal class VideoResumePositions(
    private val capacity: Int = MAX_VIDEO_RESUME_POSITIONS,
) {
    /** A null position records that playback finished or returned to the start. */
    private class Entry(
        val positionMs: Long?,
        val writer: Long,
    )

    private val entries = LinkedHashMap<VideoAttachmentContentKey, Entry>(capacity, LOAD_FACTOR, true)
    private var lastWriter = 0L

    /** Number of retained entries, finished ones included. */
    val size: Int
        get() = entries.size

    /** Admits a new player of [key]; it may write that attachment's position until a later player is admitted. */
    fun handle(key: VideoAttachmentContentKey): VideoResumeHandle = VideoResumeHandle(this, key, ++lastWriter)

    /** The position to resume [key] from, or null to start at the beginning. */
    fun positionFor(key: VideoAttachmentContentKey): Long? = entries[key]?.positionMs

    /**
     * Records where [writer]'s player of [key] stopped, unless a later player already recorded it. A position at or
     * past the end, or at the start, is stored as finished so the next open starts from the beginning. Recording
     * new content for an attachment drops the position of the content it replaced.
     */
    fun record(
        writer: Long,
        key: VideoAttachmentContentKey,
        positionMs: Long,
        durationMs: Long,
        ended: Boolean,
    ): Boolean {
        val current = entries[key]
        if (current != null && current.writer > writer) return false
        val finished = ended || positionMs <= 0L || (durationMs != C.TIME_UNSET && positionMs >= durationMs)
        entries.keys.removeAll { other ->
            other != key && other.messageIdHex == key.messageIdHex && other.attachmentIndex == key.attachmentIndex
        }
        entries[key] = Entry(positionMs.takeUnless { finished }, writer)
        while (entries.size > capacity) entries.remove(entries.keys.first())
        return true
    }

    /** Drops the positions of attachments whose messages were deleted or removed from the conversation. */
    fun forgetMessages(messageIdsHex: Set<String>) {
        if (messageIdsHex.isEmpty()) return
        entries.keys.removeAll { it.messageIdHex in messageIdsHex }
    }

    private companion object {
        const val LOAD_FACTOR = 0.75f
    }
}

/**
 * One viewer player's access to its attachment's resume position. It restores at most once, when the page first
 * becomes current, and records only after that, so a neighbouring page that never played cannot reset the
 * position to the start.
 */
internal class VideoResumeHandle(
    private val positions: VideoResumePositions,
    private val key: VideoAttachmentContentKey,
    private val writer: Long,
) {
    private var restored = false

    /** Position to seek to the first time the page becomes current, or null to start at the beginning. */
    fun takeRestorePosition(): Long? {
        if (restored) return null
        restored = true
        return positions.positionFor(key)
    }

    /** Records where the player stopped, if this page ever became current. */
    fun save(
        positionMs: Long,
        durationMs: Long,
        ended: Boolean,
    ): Boolean = restored && positions.record(writer, key, positionMs, durationMs, ended)
}

/** Seeks a freshly prepared current page to where its attachment was left. */
internal fun VideoResumeHandle.restoreInto(player: Player) {
    takeRestorePosition()?.let(player::seekTo)
}

/** Records where [player] stopped, read before it is released. */
internal fun VideoResumeHandle.saveFrom(player: Player) {
    save(player.currentPosition, player.duration, player.playbackState == Player.STATE_ENDED)
}

/** The conversation's resume positions, provided around its media viewer; null keeps no positions. */
internal val LocalVideoResumePositions = staticCompositionLocalOf<VideoResumePositions?> { null }
