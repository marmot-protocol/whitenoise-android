package dev.ipf.whitenoise.android.state

import android.os.Looper
import dev.ipf.marmotkit.ChatListMessagePreviewFfi
import dev.ipf.marmotkit.ConversationMessageReferencesFfi
import dev.ipf.marmotkit.ConversationReactionFfi
import dev.ipf.marmotkit.ConversationReactionsFfi
import dev.ipf.marmotkit.ConversationWindowRevisionFfi
import dev.ipf.marmotkit.SelectedMessageDraftContentFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.marmotkit.TimelineReactionEmojiFfi
import dev.ipf.marmotkit.TimelineReactionSummaryFfi
import dev.ipf.whitenoise.android.core.ReactionTally
import dev.ipf.whitenoise.android.state.TimelinePageOutcome.Advanced
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

/**
 * Someone else's reaction reaches an open conversation as a window replacement whose rows are unchanged:
 * MarmotKit carries reactions only in the per-message references sidecar, never in the timeline record.
 * The chip must still follow that replacement live, for an add and for a removal, without a reopen (#2990).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ConversationLiveReactionReferenceTest {
    private val messageId = ConversationTimelineTestIds.MESSAGE_A
    private val page = timelinePage(timelineRecord(messageId = messageId, timelineAt = 1uL))

    /** A sibling send has the same ownership on the first chat-list frame and the authoritative timeline. */
    @Test
    fun receivedOwnMessageIsOutgoingOnBothFrames() =
        runBlocking {
            val preview = notifiedMessagePreview().copy(sender = ConversationTimelineTestIds.ACCOUNT_ID.uppercase())
            val own = timelineRecord(preview.messageIdHex, preview.timelineAt).copy(sender = preview.sender)
            val peer = timelineRecord(messageId, preview.timelineAt + 1uL)
            val handle = InstalledWindowHandle(timelinePage(own, peer), frame(sequence = 1uL, reactions = null))
            val controller = controller(handle, preview, startImmediately = false)
            try {
                assertOwnReceivedRow(controller.timeline.single())
                controller.start()
                awaitConversationCondition { controller.timeline.size == 2 }
                assertOwnReceivedRow(controller.timeline.single { it.record.messageIdHex == own.messageIdHex })
                val incoming = controller.timeline.single { it.record.messageIdHex == peer.messageIdHex }
                assertEquals(false, incoming.fromOtherOwnDevice)
                assertEquals(MessageStatus.Received, incoming.status)
                assertEquals(true, incoming.isUnreadEligible())
            } finally {
                controller.onCleared()
            }
        }

    /** Sibling messages retain their local arrival direction while the bubble and unread rules use authorship. */
    private fun assertOwnReceivedRow(message: TimelineMessage) {
        assertEquals("received", message.record.direction)
        assertEquals(true, message.fromOtherOwnDevice)
        assertEquals(MessageStatus.Sent, message.status)
        assertEquals(false, message.isUnreadEligible())
    }

    /** Once the window acknowledges our add, a later sibling removal wins while the peer's chip remains. */
    @Test
    fun siblingRemovalReplacesAcknowledgedOptimisticAdd() =
        runBlocking {
            val handle = InstalledWindowHandle(page, frame(sequence = 1uL, reactions = thumbsUp()))
            val nativeAdds = AtomicInteger()
            val native =
                ConversationActionFixtures.native { name, args ->
                    when (name) {
                        "reactToMessage" -> {
                            val account = ConversationTimelineTestIds.ACCOUNT_REF
                            val group = ConversationTimelineTestIds.GROUP_ID
                            assertEquals(listOf(account, group, messageId, "👍"), args.take(4))
                            nativeAdds.incrementAndGet()
                            ConversationActionFixtures.summary()
                        }
                        else -> error("Unexpected native call: $name")
                    }
                }
            val controller = controller(handle, marmotRuntime = AppMarmotRuntime("reaction-settlement", native))
            try {
                awaitConversationCondition { controller.reactions[messageId] != null }
                controller.toggleReaction("👍", controller.timeline.single().record)
                assertEquals(1, nativeAdds.get())
                assertEquals(listOf(ReactionTally("👍", 2, mine = true)), controller.reactions[messageId])
                val both = thumbsUp().items.single().copy(count = 2uL, viewerReacted = true)
                val two = thumbsUp().copy(totalCount = 2uL, items = listOf(both))
                handle.replace(frame(sequence = 2uL, reactions = two))
                awaitLiveWindowApplied(handle, calls = 2) { !controller.reactionState.hasOptimisticChanges }
                handle.replace(frame(sequence = 3uL, reactions = thumbsUp()))
                awaitLiveWindowApplied(handle, calls = 3) {
                    controller.reactions[messageId] == listOf(ReactionTally("👍", 1, mine = false))
                }
                controller.toggleReaction("👍", controller.timeline.single().record)
                assertEquals(2, nativeAdds.get())
                assertEquals(listOf(ReactionTally("👍", 2, mine = true)), controller.reactions[messageId])
            } finally {
                controller.onCleared()
                awaitConversationCondition { handle.closed }
            }
        }

    /** A reaction arriving on an unchanged row shows its chip on the live replacement and leaves on the next. */
    @Test
    fun incomingReactionOnUnchangedRowUpdatesTheChipWithoutReopening() =
        runBlocking {
            val handle = InstalledWindowHandle(page, frame(sequence = 1uL, reactions = null))
            val controller = controller(handle)
            try {
                awaitConversationCondition { timelineMessageIds(controller) == listOf(messageId) }
                assertNull(controller.reactions[messageId])
                handle.replace(frame(sequence = 2uL, reactions = thumbsUp()))
                awaitLiveWindowApplied(handle, calls = 2) { controller.reactions[messageId] != null }
                assertEquals(listOf(ReactionTally("👍", 1, mine = false)), controller.reactions[messageId])
                handle.replace(frame(sequence = 3uL, reactions = null))
                awaitLiveWindowApplied(handle, calls = 3) { controller.reactions[messageId] == null }
            } finally {
                controller.onCleared()
                awaitConversationCondition { handle.closed }
            }
        }

    /** A draft save and a read mark install their frame without publishing the rows again; a reaction publishes. */
    @Test
    fun draftSaveAndReadMarkInstallTheirFrameWithoutPublishing() =
        runBlocking {
            val row = hydratedRecord(messageId, 1uL, "ready")
            val opening = frame(sequence = 1uL, reactions = null)
            val handle = InstalledWindowHandle(timelinePage(row), opening)
            val controller = controller(handle)
            try {
                awaitLiveWindowApplied(handle, calls = 1) {
                    timelineMessageIds(controller) == listOf(messageId) && controller.window.frame == opening
                }
                val flags = controller.publishedTimelineScanFlags
                val shown = controller.timeline

                val sequence = ConversationWindowRevisionFfi("test", 2uL)
                val typed = SelectedMessageDraftContentFfi("group", "typed so far", null, emptyList(), 1L, 2L)
                val draft = MarmotWindowTestFakes.conversationFrame("Timeline group").draft.copy(draft = typed)
                val drafted = opening.copy(revision = sequence, draft = draft)
                assertNotEquals(opening.draft, drafted.draft)
                handle.replace(drafted)
                awaitLiveWindowApplied(handle, calls = 2) { controller.window.frame == drafted }
                val shownDraft = controller.window.frame?.draft
                assertEquals("typed so far", shownDraft?.draft?.content)

                val readState = drafted.readState.copy(lastReadMessageIdHex = messageId, lastReadTimelineAt = 1uL)
                val read = drafted.copy(revision = sequence.copy(sequence = 3uL), readState = readState)
                handle.replace(read)
                awaitLiveWindowApplied(handle, calls = 3) { controller.window.frame == read }

                assertSame(flags, controller.publishedTimelineScanFlags)
                assertSame(shown, controller.timeline)

                val thumb = TimelineReactionEmojiFfi("👍", 1u, listOf(ConversationTimelineTestIds.SENDER_ID))
                val reacted = row.copy(reactions = TimelineReactionSummaryFfi(listOf(thumb), emptyList()))
                handle.install(timelinePage(reacted), frame(sequence = 4uL, reactions = thumbsUp()))
                handle.replace(frame(sequence = 4uL, reactions = thumbsUp()))
                awaitLiveWindowApplied(handle, calls = 4) { controller.reactions[messageId] != null }

                assertEquals(TimelinePublishMode.ROWS_REPLACED_IN_PLACE, controller.lastTimelinePublishMode)
                val published = controller.timeline.single().projected
                assertEquals(reacted.reactions, published?.reactions)
            } finally {
                controller.onCleared()
                awaitConversationCondition { handle.closed }
            }
        }

    /** Same-page reactions update the chip without granting another automatic forward attempt. */
    @Test
    fun reactionUpdatePreservesFailedForwardPagingBudget() =
        runBlocking {
            val handle =
                InstalledWindowHandle(
                    page.copy(hasMoreAfter = true),
                    frame(sequence = 1uL, reactions = null),
                    forwardOutcome = TimelinePageOutcome.Unchanged(ConversationWindowUnchangedReason.TIMED_OUT, null),
                )
            val controller = controller(handle)
            try {
                awaitConversationCondition { controller.hasMoreAfterTimeline && handle.nextWindowCalls >= 1 }
                val guard = controller.automaticPaging.newer
                assertEquals(ConversationPageLoad.TIMED_OUT, controller.loadNewerPageInternal(PagingOrigin.AUTOMATIC))
                assertEquals(1, guard.consecutiveFailures)
                val recoveryGeneration = guard.recoveryGeneration

                handle.replace(frame(sequence = 2uL, reactions = thumbsUp()))
                awaitLiveWindowApplied(handle, calls = 2) { controller.reactions[messageId] != null }

                assertEquals(1, guard.consecutiveFailures)
                assertEquals(recoveryGeneration, guard.recoveryGeneration)

                controller.onPagingGestureStarted()
                assertEquals(0, guard.consecutiveFailures)
                assertEquals(recoveryGeneration + 1L, guard.recoveryGeneration)
            } finally {
                controller.onCleared()
                awaitConversationCondition { handle.closed }
            }
        }

    /** A page command adopts the newest installed window before the live stream can deliver its echo. */
    @Test
    fun olderPageCommitRenewsForwardDemandWhenItAdoptsAnAdvancedEdge() =
        runBlocking {
            val initial = page.copy(hasMoreBefore = true, hasMoreAfter = true)
            val handle =
                InstalledWindowHandle(
                    initial,
                    frame(sequence = 1uL, reactions = null),
                    forwardOutcome = TimelinePageOutcome.Unchanged(ConversationWindowUnchangedReason.TIMED_OUT, null),
                )
            val controller = controller(handle)
            try {
                awaitConversationCondition { controller.hasMoreAfterTimeline && handle.nextWindowCalls >= 1 }
                val guard = controller.automaticPaging.newer
                assertEquals(ConversationPageLoad.TIMED_OUT, controller.loadNewerPageInternal(PagingOrigin.AUTOMATIC))
                val recoveryGeneration = guard.recoveryGeneration
                val older = timelineRecord(messageId = ConversationTimelineTestIds.MESSAGE_B, timelineAt = 0uL)
                val newer = timelineRecord(messageId = "d3".repeat(32), timelineAt = 2uL)
                val olderPage = initial.copy(messages = listOf(older) + initial.messages)

                handle.install(olderPage, frame(sequence = 2uL, reactions = null))
                assertEquals(ConversationPageLoad.ADVANCED, controller.loadOlderPageInternal())
                assertEquals(1, guard.consecutiveFailures)
                assertEquals(recoveryGeneration, guard.recoveryGeneration)

                val advancedPage = olderPage.copy(messages = olderPage.messages + newer)
                handle.install(advancedPage, frame(sequence = 3uL, reactions = null))
                controller.loadOlderPageInternal()
                assertEquals(newer.messageIdHex, controller.window.pageMessageIds.last())
                assertEquals(0, guard.consecutiveFailures)
                assertEquals(recoveryGeneration + 1L, guard.recoveryGeneration)
            } finally {
                controller.onCleared()
                awaitConversationCondition { handle.closed }
            }
        }

    /** Activity rows accept the same live sidecar and rehydrate its counts on conversation reentry. */
    @Test
    fun activityReactionSurvivesLiveUpdateAndReentry() =
        runBlocking {
            val activityPage = page.copy(messages = page.messages.map { it.copy(kind = 1210uL, direction = "system") })
            val first = InstalledWindowHandle(activityPage, frame(sequence = 1uL, reactions = null))
            val firstController = controller(first)
            try {
                awaitConversationCondition { timelineMessageIds(firstController) == listOf(messageId) }
                first.replace(frame(sequence = 2uL, reactions = thumbsUp()))
                awaitLiveWindowApplied(first, calls = 2) { firstController.reactions[messageId] != null }
                assertEquals(listOf(messageId), timelineMessageIds(firstController))
                assertEquals(listOf(ReactionTally("👍", 1, mine = false)), firstController.reactions[messageId])
            } finally {
                firstController.onCleared()
                awaitConversationCondition { first.closed }
            }
            val restored = InstalledWindowHandle(activityPage, frame(sequence = 3uL, reactions = thumbsUp()))
            val restoredController = controller(restored)
            try {
                awaitConversationCondition { restoredController.reactions[messageId] != null }
                assertEquals(listOf(messageId), timelineMessageIds(restoredController))
                assertEquals(listOf(ReactionTally("👍", 1, mine = false)), restoredController.reactions[messageId])
                restored.replace(frame(sequence = 4uL, reactions = null))
                awaitLiveWindowApplied(restored, calls = 2) { restoredController.reactions[messageId] == null }
            } finally {
                restoredController.onCleared()
                awaitConversationCondition { restored.closed }
            }
        }

    /** Only messages whose sidecar reactions differ from the installed frame are reported. */
    @Test
    fun reactionReferenceChangesNameOnlyTheMovedMessages() {
        val state = ConversationWindowState()
        val first = frame(sequence = 1uL, reactions = thumbsUp())
        assertEquals(setOf(messageId), state.reactionReferenceChanges(first))
        state.install(first)
        assertEquals(emptySet<String>(), state.reactionReferenceChanges(frame(sequence = 2uL, reactions = thumbsUp())))
        assertEquals(setOf(messageId), state.reactionReferenceChanges(frame(sequence = 3uL, reactions = null)))
    }

    /**
     * A row the window no longer retains (slid outside MDK's bounded window) is not reported, so its
     * retained tally is left as it was rather than cleared; it refreshes once the window covers it again.
     */
    @Test
    fun rowsOutsideTheWindowKeepTheirRetainedTally() {
        val state = ConversationWindowState()
        state.install(frame(sequence = 1uL, reactions = thumbsUp()))
        val slidPast = frame(sequence = 2uL, reactions = null).copy(references = emptyMap())
        assertEquals(emptySet<String>(), state.reactionReferenceChanges(slidPast))
    }

    /**
     * Waits for the pump to take the replacement and for [condition] to hold. The pump's batch drain is a
     * short main-looper timeout, so the paused looper is nudged forward while waiting.
     */
    private fun awaitLiveWindowApplied(
        handle: InstalledWindowHandle,
        calls: Int,
        condition: () -> Boolean,
    ) {
        awaitConversationCondition { handle.nextWindowCalls >= calls }
        awaitConversationCondition {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
            condition()
        }
    }

    /** A started controller whose only timeline seam is [handle]. */
    private fun controller(
        handle: ConversationTimelineSubscriptionHandle,
        preview: ChatListMessagePreviewFfi? = null,
        startImmediately: Boolean = true,
        marmotRuntime: AppMarmotRuntime? = null,
    ): ConversationController {
        val group = conversationTimelineTestGroup()
        val subscriptions =
            ConversationLiveSubscriptions(
                openTimeline = { _, _, _ -> handle },
                openGroupState = { _, _ -> ScriptedConversationGroupStateSubscription(group) },
            )
        return ConversationController(
            appState = conversationTimelineTestAppState(subscriptions, marmotRuntime = marmotRuntime),
            initialGroup = conversationTimelineTestGroup(),
            initialMemberSnapshot = conversationTimelineMemberSnapshot(),
            groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
            startOnConstruction = startImmediately,
            initialTimelinePreview = preview,
        )
    }

    /** A sidecar at [sequence] whose only message carries [reactions], or no reactions at all. */
    private fun frame(
        sequence: ULong,
        reactions: ConversationReactionsFfi?,
    ): ConversationWindowFrame =
        MarmotWindowTestFakes.conversationFrame("Timeline group").copy(
            revision = ConversationWindowRevisionFfi("test", sequence),
            references =
                mapOf(
                    messageId to
                        ConversationMessageReferencesFfi(
                            messageIdHex = messageId,
                            sender = null,
                            replyAuthor = null,
                            mentions = emptyList(),
                            mentionsTruncated = false,
                            mentionsViewer = false,
                            replyMentions = emptyList(),
                            replyMentionsTruncated = false,
                            system = null,
                            reactions = reactions ?: ConversationReactionsFfi(0uL, 0uL, emptyList(), 0uL),
                        ),
                ),
        )

    /** One thumbs-up from another member, the shape MDK's bounded reaction references take. */
    private fun thumbsUp(): ConversationReactionsFfi =
        ConversationReactionsFfi(
            totalCount = 1uL,
            totalKinds = 1uL,
            items =
                listOf(
                    ConversationReactionFfi(
                        emoji = "👍",
                        count = 1uL,
                        reactors = listOf(ConversationTimelineTestIds.SENDER_ID),
                        viewerReacted = false,
                        reactionMessageIdHex = null,
                    ),
                ),
            omittedKinds = 0uL,
        )

    /**
     * A window seam that can deliver a new sidecar over the same rows or install a page before its
     * stream echo arrives.
     */
    private class InstalledWindowHandle(
        private val page: TimelinePageFfi,
        frame: ConversationWindowFrame,
        private val forwardOutcome: TimelinePageOutcome = Advanced(page),
    ) : ConversationTimelineSubscriptionHandle {
        private val replacements = Channel<TimelinePageFfi>(Channel.UNLIMITED)

        @Volatile
        private var installed = InstalledConversationWindow(page, frame)

        @Volatile
        var closed = false
            private set

        /** Installs [frame] as the newest replacement and streams it to the controller's pump. */
        fun replace(frame: ConversationWindowFrame) {
            val currentPage = installed.page
            install(currentPage, frame)
            check(replacements.trySend(currentPage).isSuccess) { "replacement stream is closed" }
        }

        /** Installs a new window without delivering its stream echo. */
        fun install(
            page: TimelinePageFfi,
            frame: ConversationWindowFrame,
        ) {
            installed = InstalledConversationWindow(page, frame)
        }

        /** The installed page doubles as the opening snapshot. */
        override fun snapshot(): TimelinePageFfi = page

        /** How many times the pump asked for a replacement; the n-th call follows the (n-1)-th delivery. */
        @Volatile
        var nextWindowCalls = 0
            private set

        /** Delivers the next replacement, or ends the stream once the seam is closed. */
        override suspend fun nextWindow(): TimelinePageFfi? {
            nextWindowCalls += 1
            return replacements.receiveCatching().getOrNull()
        }

        /** Paging leaves the installed window where it is. */
        override suspend fun paginateBackwards(count: UInt): TimelinePageOutcome = Advanced(page)

        /** Returns the scripted paging result with the installed window in place. */
        override suspend fun paginateForwards(count: UInt): TimelinePageOutcome = forwardOutcome

        /** The newest replacement installed by [replace]. */
        override fun latestInstalledWindow(): InstalledConversationWindow = installed

        /** Ends the stream so the pump finishes. */
        override fun close() {
            closed = true
            replacements.close()
        }
    }
}
