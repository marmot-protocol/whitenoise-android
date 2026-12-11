package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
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
    private var removedMessageIds: Set<String> = emptySet()

    /** Number of retained entries, finished ones included. */
    val size: Int
        get() = entries.size

    /**
     * Admits a new player of [key]; it may write that attachment's position until a later player of the attachment
     * records one. Admitting new content for an attachment drops the position of the content it replaced.
     */
    fun handle(key: VideoAttachmentContentKey): VideoResumeHandle {
        entries.keys.removeAll { other -> other != key && other.sameAttachment(key) }
        return VideoResumeHandle(this, key, ++lastWriter)
    }

    /** The position to resume [key] from, or null to start at the beginning. */
    fun positionFor(key: VideoAttachmentContentKey): Long? = entries[key]?.positionMs

    /**
     * Records where [writer]'s player of [key] stopped, unless a later player of the same attachment, for any
     * content, already recorded one or the message was removed. A position at or past the end, or at the start, is
     * stored as finished so the next open starts from the beginning. Recording new content for an attachment drops
     * the position of the content it replaced.
     */
    fun record(
        writer: Long,
        key: VideoAttachmentContentKey,
        positionMs: Long,
        durationMs: Long,
        ended: Boolean,
    ): Boolean {
        if (key.messageIdHex in removedMessageIds) return false
        if (entries.any { (other, entry) -> other.sameAttachment(key) && entry.writer > writer }) return false
        val finished = ended || positionMs <= 0L || (durationMs != C.TIME_UNSET && positionMs >= durationMs)
        entries.keys.removeAll { other -> other != key && other.sameAttachment(key) }
        entries[key] = Entry(positionMs.takeUnless { finished }, writer)
        while (entries.size > capacity) entries.remove(entries.keys.first())
        return true
    }

    /**
     * Drops the positions of attachments whose messages were deleted or removed from the conversation, and refuses
     * later records for them from players that are still open.
     */
    fun forgetMessages(messageIdsHex: Set<String>) {
        removedMessageIds = messageIdsHex
        if (messageIdsHex.isEmpty()) return
        entries.keys.removeAll { it.messageIdHex in messageIdsHex }
    }

    private fun VideoAttachmentContentKey.sameAttachment(other: VideoAttachmentContentKey) =
        messageIdHex == other.messageIdHex && attachmentIndex == other.attachmentIndex

    private companion object {
        const val LOAD_FACTOR = 0.75f
    }
}

/**
 * One viewer player's access to its attachment's resume position. It restores when the page first becomes
 * current, and records only after that, so a neighbouring page that never played cannot reset the position to
 * the start. After a restore it records nothing until the player reports reaching the restored position: until
 * the seek lands the player still reports its earlier position, and closing then would erase it. A page left
 * before the seek landed seeks again when it becomes current again.
 */
internal class VideoResumeHandle(
    private val positions: VideoResumePositions,
    private val key: VideoAttachmentContentKey,
    private val writer: Long,
) {
    private var restored = false
    private var pendingTarget: Long? = null

    /** Position to seek to when the page becomes current, or null to keep the player's own position. */
    fun takeRestorePosition(): Long? {
        if (restored) return pendingTarget
        restored = true
        pendingTarget = positions.positionFor(key)
        return pendingTarget
    }

    /** Confirms the restore once the player reports the restored position or later. */
    fun observe(positionMs: Long) {
        val target = pendingTarget ?: return
        if (positionMs >= target) pendingTarget = null
    }

    /** Records where the player stopped, if this page became current and any restore has landed. */
    fun save(
        positionMs: Long,
        durationMs: Long,
        ended: Boolean,
    ): Boolean {
        if (!restored) return false
        observe(positionMs)
        if (pendingTarget != null && !ended) return false
        return positions.record(writer, key, positionMs, durationMs, ended)
    }
}

/** Seeks a prepared current page to where its attachment was left, until that seek has landed. */
internal fun VideoResumeHandle.restoreInto(player: Player) {
    takeRestorePosition()?.let(player::seekTo)
}

/** Confirms the restore from the player's reported state changes, such as a completed seek. */
internal fun VideoResumeHandle.confirmationListener(): Player.Listener =
    object : Player.Listener {
        override fun onEvents(
            player: Player,
            events: Player.Events,
        ) {
            observe(player.currentPosition)
        }
    }

/** Records where [player] stopped, read before it is released. */
internal fun VideoResumeHandle.saveFrom(player: Player) {
    save(player.currentPosition, player.duration, player.playbackState == Player.STATE_ENDED)
}

/**
 * The conversation's resume handle for a viewer page's [player], or null outside a conversation viewer. Call it
 * after the effect that releases [player]: effects are disposed in reverse order, so the position is recorded
 * before the release.
 */
@Composable
internal fun rememberVideoResumeHandle(
    player: Player,
    playerKey: VideoViewerPlayerKey,
): VideoResumeHandle? {
    val positions = LocalVideoResumePositions.current
    val resume = remember(playerKey, positions) { positions?.handle(playerKey.contentKey) }
    DisposableEffect(player, resume) {
        val listener = resume?.confirmationListener()?.also(player::addListener)
        onDispose {
            listener?.let(player::removeListener)
            resume?.saveFrom(player)
        }
    }
    return resume
}

/** The conversation's resume positions, provided around its media viewer; null keeps no positions. */
internal val LocalVideoResumePositions = staticCompositionLocalOf<VideoResumePositions?> { null }
