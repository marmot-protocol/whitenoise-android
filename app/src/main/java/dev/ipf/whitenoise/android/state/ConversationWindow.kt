package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.ConversationAnchorKindFfi
import dev.ipf.marmotkit.ConversationAnchorOutcomeFfi
import dev.ipf.marmotkit.ConversationCapabilitiesFfi
import dev.ipf.marmotkit.ConversationHeaderFfi
import dev.ipf.marmotkit.ConversationIdentityFfi
import dev.ipf.marmotkit.ConversationMessageReferencesFfi
import dev.ipf.marmotkit.ConversationOpenReadStateFfi
import dev.ipf.marmotkit.ConversationPageDirectionFfi
import dev.ipf.marmotkit.ConversationPageDirectionFfi.NEWER
import dev.ipf.marmotkit.ConversationPageDirectionFfi.OLDER
import dev.ipf.marmotkit.ConversationParticipationFfi.LEAVING
import dev.ipf.marmotkit.ConversationReactionsFfi
import dev.ipf.marmotkit.ConversationWindowRevisionFfi
import dev.ipf.marmotkit.ConversationWindowSnapshotFfi
import dev.ipf.marmotkit.ConversationWindowSubscriptionInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.SelectedMessageDraftFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.core.ReactionTally
import dev.ipf.whitenoise.android.state.TimelinePageOutcome.Advanced
import dev.ipf.whitenoise.android.state.TimelinePageOutcome.Unchanged
import dev.ipf.whitenoise.android.ui.conversation.returnToLatestUnderGuard
import kotlinx.coroutines.delay

/** Rows requested per conversation page and at opening; MDK accepts 1–200 and retains at most 200. */
internal const val CONVERSATION_WINDOW_MAX_ROWS: UInt = 200u

/** `timeoutMs = 0` selects MDK's 30-second deadline for opening and every window command. */
internal const val CONVERSATION_WINDOW_DEFAULT_DEADLINE: UInt = 0u

/** Pause before receiving again while MDK reports the window not ready, so a repair cannot spin the loop. */
internal const val CONVERSATION_WINDOW_NOT_READY_RETRY_MS = 250L

private val FOLLOWING_ANCHOR_KINDS = setOf(null, ConversationAnchorKindFfi.LATEST, ConversationAnchorKindFfi.EMPTY)

/**
 * Everything one installed conversation window replacement carries beyond its compatibility
 * timeline page: the revision every command must quote, the prepared header, the bounded display
 * identities, read state, the selected draft, the anchor outcome and per-message references.
 */
@Immutable
internal data class ConversationWindowFrame(
    val revision: ConversationWindowRevisionFfi,
    val header: ConversationHeaderFfi,
    val identities: Map<String, ConversationIdentityFfi>,
    val readState: ConversationOpenReadStateFfi,
    val draft: SelectedMessageDraftFfi,
    val anchor: ConversationAnchorOutcomeFfi,
    val references: Map<String, ConversationMessageReferencesFfi>,
)

/** The compatibility page and sidecar of one installed replacement, read together so they never mix revisions. */
internal data class InstalledConversationWindow(
    val page: TimelinePageFfi,
    val frame: ConversationWindowFrame,
) {
    /**
     * Whether this window follows the latest with nothing after it and keeps [messageIdHex] in view as its newest
     * message. [newestWhenSeen] covers a report the reader made of the newest row just before a newer one arrived.
     */
    fun keepsNewestInView(
        messageIdHex: String,
        newestWhenSeen: Boolean,
    ): Boolean =
        frame.anchor.kind == ConversationAnchorKindFfi.LATEST &&
            !page.hasMoreAfter &&
            (newestWhenSeen || page.messages.lastOrNull()?.messageIdHex == messageIdHex)
}

/** Observable owner of the newest installed frame for one conversation controller. */
internal class ConversationWindowState {
    /** Identity of the subscription whose initial snapshot is installed, independent of frame revisions. */
    var readySubscription by mutableStateOf<ConversationTimelineSubscriptionHandle?>(null)

    /** Newest installed frame, or null before the window delivered one or when the seam has no window. */
    var frame by mutableStateOf<ConversationWindowFrame?>(null)
        private set

    /** The saved group name this window was opened after, until its first frame. */
    var savedNameAtOpen: SavedGroupName? = null

    /** Messages known to be deleted or removed whose rows are no longer held. Main thread only. */
    val goneMessageIds = HashSet<String>()

    /** The event ID that a send took for a chosen reply, by the ID it was chosen under. Main thread only. */
    val sentReplyIds = HashMap<String, String>()

    val endedLeave = EndedLeaveWindow()
    val pagePosition = ConversationPagePosition()
    val pageMessageIds: List<String> get() = pagePosition.messageIds

    /** Prepared header of the newest frame. Unlike [frame], it notifies readers only when the header itself changes. */
    var header by mutableStateOf<ConversationHeaderFfi?>(null)
        private set

    /** Prepared identities of the newest frame, which also notify readers only when they change. */
    var identities by mutableStateOf<Map<String, ConversationIdentityFfi>>(emptyMap())
        private set

    /** Action availability MDK computed for the viewer; null keeps the app's own gating alone. */
    val capabilities: ConversationCapabilitiesFfi? get() =
        header?.capabilities?.takeUnless { it.participation == LEAVING && frame?.let(endedLeave::outdates) == true }

    /** Whether MDK lets the viewer send here; true while no window frame exists. */
    val allowsSend: Boolean get() = capabilities?.canSend != false

    /**
     * Whether MDK's window follows the newest message, so new rows join it live. A window opened at the first
     * unread message or moved by paging holds new rows back, reporting more after, until it returns to the latest
     * (#4805). True before any frame, and on seams without a window, so nothing asks them to return.
     */
    val followsLatest: Boolean get() = frame?.anchor?.kind in FOLLOWING_ANCHOR_KINDS

    /** The revision-safe selected draft that opened with, or last replaced in, this window. */
    val selectedDraft: SelectedMessageDraftFfi? get() = frame?.draft

    /** Bounded references for one displayed message, or null when the window does not retain it. */
    fun references(messageIdHex: String): ConversationMessageReferencesFfi? = frame?.references?.get(messageIdHex)

    private val retainedMentionsViewer = HashMap<String, Boolean>()

    /**
     * Authoritative viewer-mention classification MDK prepared for [messageIdHex], or null when no
     * prepared window has classified this row yet. Reads [frame] first so snapshot observers react
     * to every installed window replacement, then falls back to classifications retained across
     * contiguous window extensions.
     */
    fun mentionsViewer(messageIdHex: String): Boolean? =
        frame?.references?.get(messageIdHex)?.mentionsViewer
            ?: retainedMentionsViewer[messageIdHex]

    /** Removes one evicted or departed message id from retained mention classifications in O(1). */
    fun removeRetainedMention(messageIdHex: String) {
        retainedMentionsViewer.remove(messageIdHex)
    }

    /** Installs a newer frame incrementally using a precomputed delta, avoiding O(N) scans on Main. */
    fun installDelta(
        frame: ConversationWindowFrame,
        changedMentionsViewer: Map<String, Boolean>,
        retainedMessageIds: Set<String>?,
        evictedMessageIds: Collection<String> = emptyList(),
    ) {
        if (changedMentionsViewer.isNotEmpty()) {
            retainedMentionsViewer.putAll(changedMentionsViewer)
        }
        if (retainedMessageIds != null) {
            retainedMentionsViewer.keys.retainAll { it in retainedMessageIds || it in frame.references }
        } else if (evictedMessageIds.isNotEmpty()) {
            evictedMessageIds.forEach { id ->
                if (id !in frame.references) retainedMentionsViewer.remove(id)
            }
        }
        show(frame)
    }

    /** Installs a newer frame and retains mention classifications for rows still held in the timeline. */
    fun install(
        frame: ConversationWindowFrame,
        retainedMessageIds: Set<String>? = null,
    ) {
        frame.references.forEach { (messageIdHex, references) ->
            retainedMentionsViewer[messageIdHex] = references.mentionsViewer
        }
        if (retainedMessageIds != null) {
            retainedMentionsViewer.keys.retainAll { it in retainedMessageIds || it in frame.references }
        } else {
            retainedMentionsViewer.keys.retainAll(frame.references.keys)
        }
        show(frame)
    }

    /**
     * Messages whose reaction references in [next] differ from the installed frame's. Window rows carry
     * reactions only in this sidecar (the compatibility timeline record's summary is always empty), so a
     * reaction added or removed by someone else never changes the row itself, and an extended window
     * must recompute these tallies on top of the rows it re-projected (#2990). Rows [next] no longer
     * retains are left alone: their retained tallies stay until the window covers them again.
     */
    fun reactionReferenceChanges(next: ConversationWindowFrame): Set<String> {
        val previous = frame?.references
        return next.references.entries
            .filter { (messageIdHex, references) -> previous?.get(messageIdHex)?.reactions != references.reactions }
            .mapTo(linkedSetOf()) { it.key }
    }

    /** Forgets the frame when the window is retired. */
    fun clear() {
        show(null)
        pagePosition.clearMessageIds()
        readySubscription = null
        retainedMentionsViewer.clear()
    }

    /** Publishes [next] together with the parts of it that have their own readers. */
    private fun show(next: ConversationWindowFrame?) {
        frame = next
        header = next?.header
        identities = next?.identities.orEmpty()
    }
}

/**
 * Orders replacements from one native conversation window by revision. An equal or older sequence
 * within the generation is a duplicate echo; a foreign generation belongs to another handle.
 */
internal class ConversationWindowCursor(
    initial: ConversationWindowRevisionFfi,
) {
    /** Revision of the newest installed replacement. */
    var revision: ConversationWindowRevisionFfi = initial
        private set

    /** True when [next] was produced by a different handle. */
    fun isForeign(next: ConversationWindowRevisionFfi): Boolean = next.generation != revision.generation

    /** Accepts only a newer replacement from the same generation. */
    fun accept(next: ConversationWindowRevisionFfi): Boolean {
        if (isForeign(next) || next.sequence <= revision.sequence) return false
        revision = next
        return true
    }
}

/**
 * Revision bookkeeping shared by the handle's receive path and its commands: installs only newer
 * replacements, remembers the newest page and sidecar, and turns superseded or not-ready command
 * outcomes into "keep what you have".
 */
private class ConversationWindowInstaller {
    val lock = Any()
    private var cursor: ConversationWindowCursor? = null
    private var latest: InstalledConversationWindow? = null

    /** Page and sidecar of the newest installed replacement, captured under one lock. */
    val installed: InstalledConversationWindow? get() = synchronized(lock) { latest }

    /** Compatibility page of the newest installed replacement. */
    val page: TimelinePageFfi? get() = installed?.page

    /** Installs [snapshot] when it is newer than everything seen so far and returns its page. */
    fun install(snapshot: ConversationWindowSnapshotFfi): TimelinePageFfi? =
        synchronized(lock) {
            val current = cursor
            if (current == null) {
                cursor = ConversationWindowCursor(snapshot.revision)
            } else if (!current.accept(snapshot.revision)) {
                return null
            }
            val page = snapshot.toTimelinePage()
            latest = InstalledConversationWindow(page, snapshot.toFrame())
            page
        }

    /**
     * Runs a revision-quoted command, acknowledging successful work while retaining the newest window.
     * Recoverable native errors retain the newest window; only a requested missing jump target
     * escapes, so delayed reply navigation cannot be confused with an unavailable message.
     */
    @Suppress("SwallowedException", "ReturnCount")
    suspend fun commandOutcome(
        rethrowMissingTarget: Boolean = false,
        block: suspend (ConversationWindowRevisionFfi) -> ConversationWindowSnapshotFfi,
    ): TimelinePageOutcome {
        val revision =
            synchronized(lock) { cursor?.revision }
                ?: return unchanged(ConversationWindowUnchangedReason.NO_WINDOW)
        val result =
            try {
                block(revision)
            } catch (missing: MarmotKitException.ConversationWindowMessageNotRetained) {
                if (rethrowMissingTarget) throw missing
                return unchanged(ConversationWindowUnchangedReason.SUPERSEDED)
            } catch (windowOutcome: MarmotKitException) {
                return unchanged(windowOutcome.unchangedReason(), revision)
            }
        return synchronized(lock) {
            // A successful native command stays acknowledged even if next() already installed its
            // echo or a later replacement. Keep that newest state; repeating a completed relative
            // page would move history twice. Native stale errors above remain retryable.
            val installed = latest
            val belongsToCommand =
                result.revision.generation == revision.generation && result.revision.sequence >= revision.sequence
            if (
                belongsToCommand && installed != null && result.revision.sequence <= installed.frame.revision.sequence
            ) {
                Advanced(installed.page)
            } else {
                install(result)?.let(::Advanced) ?: unchanged(ConversationWindowUnchangedReason.SUPERSEDED)
            }
        }
    }

    /** The current page after a successful command, or null when the native command did not succeed. */
    suspend fun command(
        rethrowMissingTarget: Boolean = false,
        block: suspend (ConversationWindowRevisionFfi) -> ConversationWindowSnapshotFfi,
    ): TimelinePageFfi? = (commandOutcome(rethrowMissingTarget, block) as? Advanced)?.page

    /** Pairs an unchanged reason with the page the handle still holds. */
    private fun unchanged(
        reason: ConversationWindowUnchangedReason,
        requestedRevision: ConversationWindowRevisionFfi? = null,
    ): TimelinePageOutcome = Unchanged(reason, page, requestedRevision)
}

/**
 * Which unchanged reason a window error reports. Not-ready and timed-out are the two a caller can
 * act on; every other window error means a newer revision or a closed window owns the answer.
 */
private fun MarmotKitException.unchangedReason(): ConversationWindowUnchangedReason =
    when (this) {
        is MarmotKitException.ConversationWindowNotReady -> ConversationWindowUnchangedReason.NOT_READY
        is MarmotKitException.ConversationWindowTimedOut -> ConversationWindowUnchangedReason.TIMED_OUT
        is MarmotKitException.ConversationWindowStale,
        is MarmotKitException.ConversationWindowWrongGeneration,
        is MarmotKitException.ConversationWindowAnchorOutside,
        -> ConversationWindowUnchangedReason.SUPERSEDED
        else -> ConversationWindowUnchangedReason.TERMINAL
    }

/**
 * Presents MDK's conversation window through the page-shaped timeline seam the controller already
 * consumes. Every replacement is deduplicated by revision before it becomes a page; superseded, not
 * ready, timed out, anchor-outside and foreign-generation command outcomes fall back to the newest
 * installed page instead of being repeated, and a missing jump target is reported to the caller.
 */
internal class FfiConversationWindowHandle(
    private val window: ConversationWindowSubscriptionInterface,
    private val release: () -> Unit,
) : ConversationTimelineSubscriptionHandle {
    private val installer = ConversationWindowInstaller()

    /**
     * Consumes the initial replacement once. A window that cannot answer yet yields no page rather than an
     * error: the receive loop below delivers the first replacement once MDK is ready.
     */
    @Suppress("SwallowedException", "TooGenericExceptionCaught")
    override fun snapshot(): TimelinePageFfi? =
        try {
            window.snapshot()?.let(installer::install)
        } catch (unavailable: MarmotKitException) {
            null
        }

    /**
     * Waits for the next replacement that is newer than everything installed so far. Null ends the stream,
     * which the controller answers by reopening; no window error reaches the caller as a throw.
     */
    override suspend fun nextWindow(): TimelinePageFfi? {
        while (true) {
            val snapshot = window.nextReplacementOrNull() ?: return null
            installer.install(snapshot)?.let { return it }
        }
    }

    /** Extends the window towards older history from the installed revision. */
    override suspend fun paginateBackwards(count: UInt): TimelinePageOutcome = pageOutcome(OLDER, count)

    /** Extends the window towards newer history, reanchoring a saturated window first. */
    override suspend fun paginateForwards(count: UInt): TimelinePageOutcome {
        val tailId = installer.installed?.forwardPagingAnchor() ?: return pageOutcome(NEWER, count)
        val anchored =
            installer.commandOutcome { window.setVisibleAnchor(it, tailId, CONVERSATION_WINDOW_DEFAULT_DEADLINE) }
        return if (anchored is Unchanged) anchored else pageOutcome(NEWER, count)
    }

    /** Page and sidecar of the newest installed replacement as one revision. */
    override fun latestInstalledWindow(): InstalledConversationWindow? = installer.installed

    /** Monitor serializing revision validation and live commits against [nextWindow] installation. */
    override val installedWindowLock: Any get() = installer.lock

    /** Reports the visible row; null when nothing newer was installed. */
    override suspend fun setVisibleAnchor(messageIdHex: String): TimelinePageFfi? =
        installer.command { revision ->
            window.setVisibleAnchor(revision, messageIdHex, CONVERSATION_WINDOW_DEFAULT_DEADLINE)
        }

    /** Recenters the window without collapsing a retryable delay into a missing-target answer. */
    @Suppress("SwallowedException")
    override suspend fun jumpToMessage(messageIdHex: String): ConversationJumpOutcome =
        try {
            ConversationJumpOutcome.Window(
                installer.commandOutcome(rethrowMissingTarget = true) { revision ->
                    window.jumpToMessage(revision, messageIdHex, CONVERSATION_WINDOW_DEFAULT_DEADLINE)
                },
            )
        } catch (missing: MarmotKitException.ConversationWindowMessageNotRetained) {
            ConversationJumpOutcome.Missing
        }

    /** Resumes following the tail while preserving retryable window errors for callers with a retry budget. */
    override suspend fun returnToLatest(): TimelinePageOutcome =
        installer.commandOutcome { revision ->
            window.returnToLatest(revision, CONVERSATION_WINDOW_DEFAULT_DEADLINE)
        }

    /** Wakes pending operations and releases the runtime window; call before [close]. */
    @Suppress("SwallowedException", "TooGenericExceptionCaught")
    override suspend fun cancel() {
        try {
            window.cancel()
        } catch (teardown: MarmotKitException) {
            // The window is being torn down; a runtime that already released it needs nothing more.
        }
    }

    /** Releases the native handle; a handle the runtime already dropped needs no further action. */
    @Suppress("SwallowedException", "TooGenericExceptionCaught")
    override fun close() {
        try {
            release()
        } catch (teardown: MarmotKitException) {
            // Same contract as cancel: releasing twice, or after shutdown, is not an app-visible failure.
        }
    }

    private suspend fun pageOutcome(
        direction: ConversationPageDirectionFfi,
        count: UInt,
    ): TimelinePageOutcome {
        val rows = count.coerceIn(1u, CONVERSATION_WINDOW_MAX_ROWS)
        return installer.commandOutcome { revision ->
            window.page(revision, direction, rows, CONVERSATION_WINDOW_DEFAULT_DEADLINE)
        }
    }
}

/**
 * One replacement from MDK's stream, or null when the stream ended and the window must be reopened.
 *
 * `ConversationWindowNotReady` is retryable by contract: MDK repairs dirty read state and retries accepted
 * work in the background, so the loop waits briefly and keeps receiving instead of failing the screen. Every
 * other window error is terminal for this handle, and the controller's reconnect loop opens a new one. No
 * window error escapes: one reaching the receive pump would cancel its scope and take the process down,
 * which is exactly how a not-ready window crashed the app on device.
 */
@Suppress("SwallowedException", "TooGenericExceptionCaught")
private suspend fun ConversationWindowSubscriptionInterface.nextReplacementOrNull(): ConversationWindowSnapshotFfi? {
    while (true) {
        try {
            return next()
        } catch (notReady: MarmotKitException.ConversationWindowNotReady) {
            delay(CONVERSATION_WINDOW_NOT_READY_RETRY_MS)
        } catch (terminal: MarmotKitException) {
            return null
        }
    }
}

/**
 * Reaction chips from the window's bounded reaction references. Counts are complete and
 * `viewerReacted` is authoritative for the viewer; optimistic changes adjust both until MDK echoes them.
 */
internal fun windowReactionTallies(
    reactions: ConversationReactionsFfi,
    optimisticChanges: Collection<OptimisticReactionChange>,
): List<ReactionTally> {
    val byEmoji =
        reactions.items.associateTo(linkedMapOf()) {
            it.emoji to ReactionTally(it.emoji, it.count.toInt(), it.viewerReacted, it.reactionMessageIdHex)
        }
    optimisticChanges.forEach { change ->
        val current = byEmoji[change.emoji]
        when {
            change.add && current?.mine != true ->
                byEmoji[change.emoji] =
                    ReactionTally(change.emoji, (current?.count ?: 0) + 1, true, current?.reactionMessageIdHex)
            !change.add && current?.mine == true ->
                if (current.count <= 1) {
                    byEmoji.remove(change.emoji)
                } else {
                    byEmoji[change.emoji] = current.copy(count = current.count - 1, mine = false)
                }
        }
    }
    return byEmoji.values.sortedWith(
        compareByDescending<ReactionTally> { it.count }.thenByDescending { it.mine }.thenBy { it.emoji },
    )
}

/**
 * Reaction participants from the window's bounded reactor preview. MDK previews at most a few
 * reactors per emoji, so this list can be shorter than the chip count; timestamps are not carried.
 */
internal fun windowReactionParticipants(
    reactions: ConversationReactionsFfi,
    viewerAccountIdHex: String?,
    optimisticChanges: Collection<OptimisticReactionChange>,
): List<ReactionParticipant> {
    val participants =
        reactions.items
            .flatMap { item -> item.reactors.map { reactor -> ReactionParticipant(reactor, item.emoji, 0uL) } }
            .toMutableList()
    val mine = viewerAccountIdHex ?: return participants
    optimisticChanges.forEach { change ->
        participants.removeAll { it.sender.equals(mine, ignoreCase = true) && it.emoji == change.emoji }
        if (change.add) participants += ReactionParticipant(mine, change.emoji, 0uL)
    }
    return participants
}

/** Merges window tallies for retained messages with sender-based tallies for everything else. */
internal fun reactionTalliesForWindow(
    sendersByTarget: Map<String, Map<String, Set<String>>>,
    references: Map<String, ConversationMessageReferencesFfi>?,
    optimisticChanges: Collection<OptimisticReactionChange>,
    viewerAccountIdHex: String?,
): Map<String, List<ReactionTally>> {
    val targets = sendersByTarget.keys + references?.keys.orEmpty()
    val changesByTarget = optimisticChanges.groupBy { it.targetMessageId }
    return targets
        .associateWith { target ->
            references?.get(target)?.let { windowReactionTallies(it.reactions, changesByTarget[target].orEmpty()) }
                ?: reactionTalliesForSenders(viewerAccountIdHex, sendersByTarget[target].orEmpty(), emptyList())
        }.filterValues { it.isNotEmpty() }
}

/**
 * Installs the sidecar that belongs to the page just applied and warms the previewed reactor identities.
 * Returns the messages whose reaction references changed against the frame installed before, so the
 * caller can recompute exactly those tallies; empty when there is no frame to install.
 */
internal fun ConversationController.installWindowFrame(
    frame: ConversationWindowFrame?,
    previousFrame: ConversationWindowFrame? = null,
    preparedDelta: PreparedWindowFrameDelta? = null,
    pruneRetained: Boolean = true,
    evictedMessageIds: Collection<String> = emptyList(),
): Set<String> =
    when {
        frame == null -> emptySet()
        preparedDelta != null && window.frame === previousFrame -> {
            window.installDelta(
                frame = frame,
                changedMentionsViewer = preparedDelta.changedMentionsViewer,
                retainedMessageIds = if (pruneRetained) timelineRecords.keys else null,
                evictedMessageIds = evictedMessageIds,
            )
            if (preparedDelta.newReactors.isNotEmpty()) {
                appState.requestProfiles(preparedDelta.newReactors)
            }
            preparedDelta.reactionReferenceChanges
        }
        else -> {
            val reactionChanges = window.reactionReferenceChanges(frame)
            window.install(frame, retainedMessageIds = timelineRecords.keys)
            val reactors = frame.references.values.flatMap { it.reactions.items.flatMap { item -> item.reactors } }
            if (reactors.isNotEmpty()) appState.requestProfiles(reactors.distinct())
            reactionChanges
        }
    }.also { frame?.let(::settleSavedGroupName) }

/** Wakes retained screen observers after the first authoritative page of this subscription is installed. */
internal fun ConversationController.publishReadyTimelineSubscription(
    handle: ConversationTimelineSubscriptionHandle,
    reconcileReadState: Boolean = true,
) {
    val newlyReady =
        synchronized(liveSubscriptionLock) {
            if (accountTeardownRequested || timelineSubscription !== handle) return
            (window.readySubscription !== handle).also { window.readySubscription = handle }
        }
    if (reconcileReadState) reconcileReadySubscriptionReadState(handle, newlyReady)
}

/**
 * Reports the message the reader settled on so replacements keep it in view; a no-op without a window.
 * Optimistic rows carry local ids MDK never issued, so only a retained authoritative row is reported.
 * The newest message of a window that follows the latest is already kept in view, and anchoring it would park
 * the window and hold back every later row until it returned (#4805), so that report succeeds without a command.
 * [newestWhenSeen] says the reader saw [messageIdHex] as the newest row, which still holds if a newer one arrived
 * while the report waited.
 */
internal suspend fun ConversationController.reportVisibleMessage(
    messageIdHex: String,
    expectedSubscription: ConversationTimelineSubscriptionHandle? = window.readySubscription,
    newestWhenSeen: Boolean = false,
): Boolean = reportVisibleAnchor(messageIdHex, expectedSubscription, newestWhenSeen)

/**
 * Replaces a bounded history window with its newest page under the active-call guard (#4805).
 * Rechecks [stillWanted] once the guard is held so a reader who took over leaves the window alone.
 */
suspend fun ConversationController.returnToLatestWindow(
    stillWanted: () -> Boolean = { true },
    warmEventCards: Boolean = true,
): Boolean {
    val subscription = timelineSubscription ?: return false
    return returnToLatestUnderGuard(timelineSubscriptionActiveCallMutex, stillWanted, { hasMoreAfterTimeline }) {
        returnToLatestOn(subscription, stillWanted = stillWanted, warmEventCards = warmEventCards)
    }
}
