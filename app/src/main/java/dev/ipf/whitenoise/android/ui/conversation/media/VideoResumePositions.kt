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
    private var lastRemoved: Set<String> = emptySet()

    /** Newest writer admitted before each recent removal; only players admitted before it are refused. */
    private val removalFences = LinkedHashMap<String, Long>()

    /** Whether a message's row is deleted or expired, including deletions by other members. */
    var isMessageGone: (String) -> Boolean = { false }

    /** Newest admitted content and writer per attachment, so a replaced player's late save cannot restore it. */
    private val admitted = LinkedHashMap<Pair<String, Int>, Pair<VideoAttachmentContentKey, Long>>()

    /** Number of retained entries, finished ones included. */
    val size: Int
        get() = entries.size

    /**
     * Admits a new player of [key]; it may write that attachment's position until a later player of the attachment
     * records one. Admitting new content for an attachment drops the position of the content it replaced.
     */
    fun handle(key: VideoAttachmentContentKey): VideoResumeHandle {
        entries.keys.removeAll { other -> other != key && other.attachment == key.attachment }
        val writer = ++lastWriter
        admitted.remove(key.attachment)
        admitted[key.attachment] = key to writer
        while (admitted.size > capacity) admitted.remove(admitted.keys.first())
        return VideoResumeHandle(this, key, writer)
    }

    /** The position to resume [key] from, or null to start at the beginning. A gone message's entry is dropped. */
    fun positionFor(key: VideoAttachmentContentKey): Long? {
        if (isMessageGone(key.messageIdHex)) entries.keys.removeAll { it.messageIdHex == key.messageIdHex }
        return entries[key]?.positionMs
    }

    /**
     * Records where [writer]'s player of [key] stopped, unless a later player of the same attachment, for any
     * content, already recorded one, or the message is removed now, is gone, or was removed before this player was
     * admitted. A
     * position at or past the end, or at the start, is stored as finished so the next open starts from the
     * beginning. Recording new content for an attachment drops the position of the content it replaced.
     */
    fun record(
        writer: Long,
        key: VideoAttachmentContentKey,
        positionMs: Long,
        durationMs: Long,
        ended: Boolean,
    ): Boolean {
        val fence = removalFences[key.messageIdHex]
        val removed =
            key.messageIdHex in lastRemoved || (fence != null && writer <= fence) || isMessageGone(key.messageIdHex)
        val accepted = !removed && !superseded(writer, key)
        if (accepted) {
            val finished = ended || positionMs <= 0L || (durationMs != C.TIME_UNSET && positionMs >= durationMs)
            entries.keys.removeAll { other -> other != key && other.attachment == key.attachment }
            entries[key] = Entry(positionMs.takeUnless { finished }, writer)
            while (entries.size > capacity) entries.remove(entries.keys.first())
        }
        return accepted
    }

    /** Whether newer content was admitted for the attachment, or a newer player of it already recorded. */
    private fun superseded(
        writer: Long,
        key: VideoAttachmentContentKey,
    ): Boolean {
        val newest = admitted[key.attachment]
        return (newest != null && newest.first != key && newest.second > writer) ||
            entries.any { (other, entry) -> other.attachment == key.attachment && entry.writer > writer }
    }

    /**
     * Drops the positions of messages newly in [messageIdsHex], the conversation's current deleted or removed ids,
     * and refuses records from players admitted before the removal, which may still be releasing. A player admitted
     * after a removal is taken back (a failed delete, a returning row) records again. Fences are bounded.
     */
    fun forgetMessages(messageIdsHex: Set<String>) {
        val newlyRemoved = messageIdsHex - lastRemoved
        lastRemoved = messageIdsHex
        for (id in newlyRemoved) {
            removalFences.remove(id)
            removalFences[id] = lastWriter
        }
        while (removalFences.size > capacity) removalFences.remove(removalFences.keys.first())
        entries.keys.removeAll { it.messageIdHex in newlyRemoved }
    }

    private val VideoAttachmentContentKey.attachment
        get() = messageIdHex to attachmentIndex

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
    private var restoreSeeks = 0

    /** Position to seek to when the page becomes current, or null to keep the player's own position. */
    fun takeRestorePosition(): Long? {
        if (restored) return pendingTarget
        restored = true
        pendingTarget = positions.positionFor(key)
        return pendingTarget
    }

    /** Notes that the restore itself is about to seek, so [onSeek] does not mistake it for the person's seek. */
    fun beforeRestoreSeek() {
        restoreSeeks++
    }

    /** A seek by the person supersedes a restore that has not landed; the player's position is theirs again. */
    fun onSeek() {
        if (restoreSeeks > 0) restoreSeeks-- else pendingTarget = null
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
        if (restored) observe(positionMs)
        val landed = restored && (pendingTarget == null || ended)
        return landed && positions.record(writer, key, positionMs, durationMs, ended)
    }
}

/** Seeks a prepared current page to where its attachment was left, until that seek has landed. */
internal fun VideoResumeHandle.restoreInto(player: Player) {
    val target = takeRestorePosition() ?: return
    beforeRestoreSeek()
    player.seekTo(target)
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

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            if (reason == Player.DISCONTINUITY_REASON_SEEK) onSeek()
        }
    }

/** Records where [player] stopped, read before it is released. */
internal fun VideoResumeHandle.saveFrom(player: Player) {
    save(player.currentPosition, player.duration, player.playbackState == Player.STATE_ENDED)
}

/**
 * The conversation's resume handle for a viewer page's [player], falling back to [fallback] outside a conversation
 * viewer so in-viewer ephemeral file replacement (such as background/foreground) still restores position. Call it
 * after the effect that releases [player]: effects are disposed in reverse order, so the position is recorded
 * before the release.
 */
@Composable
internal fun rememberVideoResumeHandle(
    player: Player,
    playerKey: VideoViewerPlayerKey,
    fallback: VideoResumePositions? = null,
): VideoResumeHandle? {
    val positions = LocalVideoResumePositions.current ?: fallback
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
