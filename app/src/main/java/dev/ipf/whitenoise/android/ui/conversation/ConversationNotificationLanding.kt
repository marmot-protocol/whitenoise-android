package dev.ipf.whitenoise.android.ui.conversation

import androidx.annotation.StringRes
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.core.ReplyNavigation
import dev.ipf.whitenoise.android.notifications.NotificationTarget
import dev.ipf.whitenoise.android.notifications.NotificationTargetKind
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MessageAvailability
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.isDerivedStateKind
import dev.ipf.whitenoise.android.state.loadConversationEntryUnreadMessageAvailable
import dev.ipf.whitenoise.android.state.loadMessageAvailability
import dev.ipf.whitenoise.android.state.loadUntilMessageAvailable
import dev.ipf.whitenoise.android.state.lookupMessageRecord
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge

/** Frames a hidden landing may spend retrying an unmeasurable row before the ordinary entry takes over. */
private const val MAX_LANDING_COMMIT_ATTEMPTS = 24

/**
 * Runs [enter] until it ends, which gives false, or until [stopped] holds, which gives true. Stopping also ends a load
 * in flight, whose window would otherwise replace the messages under a reader who scrolled or jumped.
 */
private suspend fun enterUntil(
    stopped: () -> Boolean,
    enter: suspend () -> Unit,
): Boolean {
    val entered =
        flow {
            enter()
            emit(false)
        }
    return merge(entered, snapshotFlow(stopped).filter { it }).first()
}

/**
 * A notification card's captured destination, paired with the account and group it was issued for so
 * a stale or foreign tap can never steer another conversation's scroll position.
 */
internal data class NotificationLandingTarget(
    val accountRef: String,
    val groupIdHex: String,
    val messageIdHex: String,
) {
    /** The message id only when this target was captured for exactly the bound account and group. */
    fun messageIdFor(
        boundAccountRef: String?,
        boundGroupIdHex: String,
    ): String? =
        messageIdHex.takeIf {
            it.isNotBlank() &&
                accountRef == boundAccountRef &&
                groupIdHex.equals(boundGroupIdHex, ignoreCase = true)
        }
}

/**
 * The landing destination of a plain message-card tap. A summary, an invite, a pinned shortcut and a
 * reply-draft handoff carry no destination message of their own, so they keep the existing entry.
 */
internal fun NotificationTarget.toLandingTarget(): NotificationLandingTarget? {
    val plainMessageCard = kind == NotificationTargetKind.MESSAGE && replyDraft == null && shortcutCapability == null
    return messageIdHex
        ?.takeIf { plainMessageCard && it.isNotBlank() }
        ?.let { NotificationLandingTarget(accountRef, groupIdHex, it) }
}

/** How a notified message's landing ended, which decides whether the ordinary entry still has to run. */
internal enum class NotificationLandingOutcome {
    /** The notified message's beginning is placed and the transcript may reveal. */
    LANDED,

    /** No landing happened, so the ordinary oldest-unread or tail entry positions the transcript. */
    FALLBACK,

    /** The owning screen left while the landing waited, so nothing may be written. */
    ABANDONED,

    /**
     * A drag or a newer navigation took the scroll while the landing committed. The landing stops writing, so it
     * neither retries nor falls back to the unread entry, and the transcript is revealed where that owner left it.
     */
    SUPERSEDED,
}

/** What the screen does with a landing's result, kept out of the entry effect so it stays presentation-only. */
internal data class ConversationNotificationLandingCallbacks(
    val beginNavigation: () -> MessageTargetNavigationOwner.Request = { MessageTargetNavigationOwner().begin() },
    val onUnavailable: (MessageAvailability) -> Unit = {},
    /** A height the screen measured earlier for a message that is not laid out yet, which sizes the first write. */
    val cachedItemHeightPx: (messageId: String) -> Int? = { null },
)

/** The message a notification tap resolves to, or why the ordinary entry must keep the position. */
internal sealed interface NotificationLandingResolution {
    /** The row to land on, which is the reacted message when the card carried a reaction. */
    data class Resolved(
        val messageIdHex: String,
    ) : NotificationLandingResolution

    /** A group system row keeps the ordinary entry, which is where those notifications always opened. */
    data object KeepEntry : NotificationLandingResolution

    /** The message is gone or cannot be reached now, which the reader is told rather than guessed around. */
    data class Unavailable(
        val availability: MessageAvailability,
    ) : NotificationLandingResolution
}

/**
 * Resolves the card's message by identity through the exact MDK window jump and its bounded page
 * fallback, never through the unbounded first-unread loader. A reaction card carries the kind-7
 * event id, so a missing source is retried as the reacted message before it is called unavailable. No further
 * window is asked for once [isCurrent] turns false.
 */
@Suppress("ReturnCount") // Guard clauses keep the ordered availability, reaction and classification steps explicit.
internal suspend fun ConversationController.resolveLandingTarget(
    sourceId: String,
    isCurrent: () -> Boolean = { true },
): NotificationLandingResolution {
    if (sourceId in unpublishedLocalHideIds()) {
        return NotificationLandingResolution.Unavailable(MessageAvailability.MISSING)
    }
    var availability = loadMessageAvailability(sourceId, isCurrent = isCurrent)
    var targetId = sourceId
    if (availability == MessageAvailability.MISSING && isCurrent()) {
        ReplyNavigation
            .loadScrollNavigationTarget(
                sourceMessageIdHex = sourceId,
                lookupSourceRecord = { lookupMessageRecord(sourceId) },
                loadUntilMessageAvailable = { id, pages -> loadUntilMessageAvailable(id, pages, isCurrent) },
            )?.let { reactedId ->
                targetId = reactedId
                availability = MessageAvailability.AVAILABLE
            }
    }
    if (availability != MessageAvailability.AVAILABLE) return NotificationLandingResolution.Unavailable(availability)
    if (targetId in unpublishedLocalHideIds()) {
        return NotificationLandingResolution.Unavailable(MessageAvailability.MISSING)
    }
    val row =
        timeline.firstOrNull { it.record.messageIdHex == targetId && !MessageProjector.isEdit(it.record) }
            ?: return NotificationLandingResolution.Unavailable(MessageAvailability.MISSING)
    return if (isDerivedStateKind(row.record.kind) || !conversationTimelineRowVisible(row)) {
        NotificationLandingResolution.KeepEntry
    } else {
        NotificationLandingResolution.Resolved(targetId)
    }
}

/**
 * Plans a landing from the rendered window only, never from a cached or invented history. The anchor
 * offset is a placeholder until the measured settle reports where the row's beginning really sits.
 */
internal fun conversationViewportNotificationLandingPosition(
    rows: List<Pair<String, String>>,
    targetMessageId: String,
    trailingRowCount: Int,
): ConversationViewportInitialPosition? {
    val timelineIndex = rows.indexOfFirst { it.second == targetMessageId }
    if (timelineIndex < 0) return null
    return ConversationViewportInitialPosition(
        anchor =
            ConversationScrollAnchor(
                listIndex = conversationTimelineListIndex(timelineIndex, rows.size, trailingRowCount),
                pixelOffset = 0,
                itemId = rows[timelineIndex].first,
                messageId = targetMessageId,
            ),
        mode = ConversationScrollMode.ReadingHistory(targetMessageId, 0),
        reason = ConversationScrollReason.NotificationTarget,
        readingStart = true,
    )
}

/** Tells the reader why the card's message was not opened: gone for good, or not reachable right now. */
@StringRes
internal fun notificationLandingFeedback(availability: MessageAvailability): Int =
    if (availability == MessageAvailability.RETRYABLE) {
        R.string.error_loaded_content_kept
    } else {
        R.string.toast_original_message_unavailable
    }

/**
 * One entry's initial positioning: the notified message's beginning when a verified card target is
 * present and reachable, otherwise the oldest-unread boundary or the tail. The unread snapshot is
 * frozen by the screen before this runs, and nothing here marks a message read.
 */
internal class ConversationEntryPositioning(
    private val controller: ConversationController,
    private val viewport: ConversationTimelineViewport,
    private val owner: ConversationViewportRestorationOwner,
    private val inputs: ConversationViewportRestorationInputs,
    private val callbacks: ConversationViewportRestorationCallbacks,
) {
    /** Lands on the notified message when possible, then falls back to the ordinary unread entry. */
    suspend fun run() {
        val sourceId = inputs.notificationTargetMessageId
        if (sourceId != null && land(sourceId) != NotificationLandingOutcome.FALLBACK) return
        enterAtUnreadBoundary()
    }

    /**
     * Leaves the transcript at a message sent while this entry loaded, whose reveal places the newest edge. When that
     * reveal cannot reach the newest messages, [enterAgain] runs instead, until the reader scrolls or jumps. Without
     * such a message it returns false.
     */
    suspend fun keepAcceptedSend(enterAgain: suspend () -> Unit): Boolean {
        if (!inputs.acceptedSendOwnsEntry()) return false
        snapshotFlow { inputs.acceptedSendReturning() }.first { !it }
        val transcriptKeepsItsPlace = { inputs.acceptedSendOwnsEntry() && !inputs.acceptedSendReturning() }
        val keeps = !owner.isActive || transcriptKeepsItsPlace() || enterUntil(transcriptKeepsItsPlace, enterAgain)
        if (keeps && owner.isActive) yieldLanding(controller.conversationTimelineStructure(), renderedTimeline())
        return true
    }

    /**
     * Resolves the card's message under a latest-wins navigation request and lands on it if still current. A
     * request that a newer navigation replaced while the target loaded yields without a write, because the unread
     * entry would position over whatever that navigation is doing.
     */
    private suspend fun land(sourceId: String): NotificationLandingOutcome {
        val request = callbacks.notification.beginNavigation()
        val resolution = controller.resolveLandingTarget(sourceId, request::isCurrent)
        return when {
            !owner.isActive -> NotificationLandingOutcome.ABANDONED
            !request.isCurrent() ->
                if (keepAcceptedSend(::run)) {
                    NotificationLandingOutcome.SUPERSEDED
                } else {
                    yieldLanding(controller.conversationTimelineStructure(), renderedTimeline())
                }
            resolution is NotificationLandingResolution.Resolved -> landOn(resolution.messageIdHex, request)
            else -> {
                if (resolution is NotificationLandingResolution.Unavailable) {
                    callbacks.notification.onUnavailable(resolution.availability)
                }
                NotificationLandingOutcome.FALLBACK
            }
        }
    }

    /** Commits the reading start of [targetId] and reveals the transcript at that position. */
    private suspend fun landOn(
        targetId: String,
        request: MessageTargetNavigationOwner.Request,
    ): NotificationLandingOutcome {
        val rendered = renderedTimeline()
        val position =
            conversationViewportNotificationLandingPosition(
                rendered.map { it.id to it.record.messageIdHex },
                targetId,
                controller.conversationTrailingRowCount(rendered.size),
            ) ?: return NotificationLandingOutcome.FALLBACK
        val structure = controller.conversationTimelineStructure()
        val firstUnreadId = inputs.entryUnread.firstUnreadMessageId
        if (hasSentMessageAfterUnreadBoundary(rendered, firstUnreadId)) callbacks.retireUnreadDivider()
        return when (val committed = commitLanding(position, request)) {
            NotificationLandingOutcome.LANDED ->
                if (complete(position, structure, rendered)) {
                    NotificationLandingOutcome.LANDED
                } else {
                    NotificationLandingOutcome.ABANDONED
                }
            NotificationLandingOutcome.SUPERSEDED ->
                if (keepAcceptedSend(::run)) committed else yieldLanding(structure, rendered)
            else -> committed
        }
    }

    /**
     * Reveals the transcript where the superseding drag, navigation or sent message left it, without writing another
     * position.
     */
    private fun yieldLanding(
        structure: ConversationTimelineStructure,
        rendered: List<TimelineMessage>,
    ): NotificationLandingOutcome {
        if (!owner.completeSupersededPosition(committedStructure(structure), viewport.height())) {
            return NotificationLandingOutcome.ABANDONED
        }
        callbacks.onAnchored(rendered.lastOrNull()?.id)
        return NotificationLandingOutcome.SUPERSEDED
    }

    /**
     * Retries across frames while the row is unmeasurable, within a bound so the reveal can never hang. A commit
     * that a drag or a newer navigation superseded, or whose request is no longer current, ends the landing as
     * [NotificationLandingOutcome.SUPERSEDED]: it never starts another landing command or an unread fallback
     * that would take the scroll back from the reader.
     */
    private suspend fun commitLanding(
        position: ConversationViewportInitialPosition,
        request: MessageTargetNavigationOwner.Request,
    ): NotificationLandingOutcome = commitReadingStart(position, request::isCurrent)

    /**
     * Places the reading start of [position]'s row, its beginning rather than its newest edge, at the top of the
     * clear viewport. Shared by the notification landing and the unread entry, so a row taller than the viewport
     * opens where it starts instead of at its end. Every attempt starts only while [isCurrent] holds.
     */
    private suspend fun commitReadingStart(
        position: ConversationViewportInitialPosition,
        isCurrent: () -> Boolean,
    ): NotificationLandingOutcome {
        val probe =
            ConversationReadingStartProbe(
                resolveTargetIndex = { callbacks.navigation.resolveAnchor(position.anchor) },
                readLayout = { index ->
                    viewport.readingStartLayout(
                        index = index,
                        cachedItemHeightPx = position.anchor.messageId?.let(callbacks.notification.cachedItemHeightPx),
                    )
                },
                traceSections = false,
            )
        val captureLayout = { viewport.initialAnchorLayout(position.index) }
        var attempts = 0
        var stopped = NotificationLandingOutcome.SUPERSEDED.takeUnless { isCurrent() }
        while (stopped == null && !owner.commitInitialPosition(position, captureLayout, readingStartProbe = probe)) {
            stopped =
                when {
                    !owner.isActive -> NotificationLandingOutcome.ABANDONED
                    owner.readingStartCommitSuperseded || !isCurrent() -> NotificationLandingOutcome.SUPERSEDED
                    ++attempts >= MAX_LANDING_COMMIT_ATTEMPTS -> NotificationLandingOutcome.FALLBACK
                    else -> null
                }
            if (stopped == null) {
                withFrameNanos { }
                stopped = NotificationLandingOutcome.SUPERSEDED.takeUnless { isCurrent() }
            }
        }
        return stopped ?: NotificationLandingOutcome.LANDED
    }

    /**
     * Opens at the oldest unread message's beginning, or at the tail when nothing unread is loaded. The unread row
     * takes the same measured reading-start settle as a landing; only a row that stays unmeasurable falls back to
     * reaching it by its newest edge, so the reveal can never hang.
     */
    @Suppress("ReturnCount") // Guard clauses keep the entry's ordered cancellation checks explicit.
    private suspend fun enterAtUnreadBoundary() {
        val isCurrent = { !inputs.acceptedSendOwnsEntry() }
        val unreadId =
            resolveConversationEntryUnreadMessageId(
                snapshot = inputs.entryUnread,
                timeline = { controller.timeline },
                loadUntilMessageAvailable = { id ->
                    controller.loadConversationEntryUnreadMessageAvailable(
                        id,
                        inputs.entryUnread.readAnchorMessageId,
                        isCurrent,
                    )
                },
            )
        if (!owner.isActive || keepAcceptedSend(::enterAtUnreadBoundary)) return
        var rendered = renderedTimeline()
        var structure = controller.conversationTimelineStructure()

        var entry = controller.ordinaryEntryPosition(rendered, unreadId) ?: return
        if (hasSentMessageAfterUnreadBoundary(rendered, unreadId)) callbacks.retireUnreadDivider()
        if (entry.position.readingStart) {
            when (commitReadingStart(entry.position, isCurrent)) {
                NotificationLandingOutcome.LANDED -> {
                    complete(entry.position, structure, rendered)
                    return
                }
                NotificationLandingOutcome.SUPERSEDED -> {
                    if (!keepAcceptedSend(::enterAtUnreadBoundary)) yieldLanding(structure, rendered)
                    return
                }
                NotificationLandingOutcome.ABANDONED -> return
                NotificationLandingOutcome.FALLBACK -> {
                    // The settle may have retried across live updates; resolve the row against the current timeline.
                    rendered = renderedTimeline()
                    structure = controller.conversationTimelineStructure()
                    val latest = controller.ordinaryEntryPosition(rendered, unreadId) ?: return
                    entry = latest.copy(position = latest.position.copy(readingStart = false))
                }
            }
        }
        val position =
            owner.commitOrdinaryEntry(viewport, entry, isCurrent) {
                controller.ordinaryEntryPosition(rendered, unreadId)
            }
        when {
            position != null -> complete(position, structure, rendered)
            owner.isActive -> keepAcceptedSend(::enterAtUnreadBoundary)
        }
    }

    /** Settles the committed position and publishes the anchored timeline, false once the owner is gone. */
    private fun complete(
        position: ConversationViewportInitialPosition,
        structure: ConversationTimelineStructure,
        rendered: List<TimelineMessage>,
    ): Boolean {
        val completed = owner.completeInitialPosition(position, committedStructure(structure), viewport.height())
        if (completed) callbacks.onAnchored(rendered.lastOrNull()?.id)
        return completed
    }

    /** The structure the post-initial reanchor gate baselines, with the live group-recovery row counted. */
    private fun committedStructure(structure: ConversationTimelineStructure) =
        structure.copy(groupRecoveryCount = if (controller.conversationGroupRecoveryRowVisible()) 1 else 0)

    /** The rows the transcript actually renders, the same projection every scroll decision uses. */
    private fun renderedTimeline() = controller.visibleConversationTimeline()
}

/** A tail replacement at index zero can move the old keyed item even when the target index is unchanged. */
private data class OrdinaryEntryPosition(
    val position: ConversationViewportInitialPosition,
    val pendingTailKey: String?,
)

private fun ConversationController.ordinaryEntryPosition(
    rendered: List<TimelineMessage>,
    unreadId: String?,
): OrdinaryEntryPosition? {
    val pending = liveCollectionTimeline().pendingRows
    val position =
        conversationViewportEntryPosition(
            rendered.map { it.id to it.record.messageIdHex },
            unreadId,
            conversationTrailingRowCount(rendered.size, pending.size),
            hasPendingAttachments = pending.isNotEmpty(),
        ) ?: return null
    return OrdinaryEntryPosition(position, pending.lastOrNull()?.key)
}

private suspend fun ConversationViewportRestorationOwner.commitOrdinaryEntry(
    viewport: ConversationTimelineViewport,
    initial: OrdinaryEntryPosition,
    isCurrent: () -> Boolean,
    resolveEntry: () -> OrdinaryEntryPosition?,
): ConversationViewportInitialPosition? {
    val canPlace = { isActive && isCurrent() }
    var entry: OrdinaryEntryPosition? = initial
    var placed: ConversationViewportInitialPosition? = null
    while (canPlace() && entry != null && placed == null) {
        val position = entry.position
        val committed = commitInitialPosition(position, { viewport.initialAnchorLayout(position.index) })
        // A paused operation can be restored while the initial measure waits for a frame.
        val current = if (position.mode is ConversationScrollMode.FollowingTail) resolveEntry() else entry
        if (committed && current == entry) placed = position
        entry = current
        if (!committed && current != null && isActive) withFrameNanos { }
    }
    return placed?.takeIf { isActive }
}

/** Loads the saved message and enough history around it, then places it, stopping once [isCurrent] turns false. */
internal suspend fun ConversationController.restoreSavedViewport(
    restore: ConversationScrollSnapshot,
    viewport: ConversationTimelineViewport,
    owner: ConversationViewportRestorationOwner,
    callbacks: ConversationViewportRestorationCallbacks,
    isCurrent: () -> Boolean,
) {
    restore.anchorMessageIdHex?.takeIf { it.isNotBlank() }?.let { loadUntilMessageAvailable(it, isCurrent = isCurrent) }
    val result = backfillSavedViewport(this, isCurrent)
    if (!isCurrent()) return
    val exhausted = result == ConversationInitialTimelineBackfillResult.Exhausted
    when {
        exhausted && timeline.none(::isVisibleConversationRow) -> {
            if (owner.completeEmptyPosition(conversationTimelineStructure(), viewport.height())) {
                callbacks.onAnchored(null)
            }
        }
        result == ConversationInitialTimelineBackfillResult.Superseded -> Unit
        else -> commitSavedViewport(restore, viewport, owner, callbacks, isCurrent)
    }
}
