package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.marmotkit.TimelineMessageChangeFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.marmotkit.TimelineReactionEmojiFfi
import dev.ipf.marmotkit.TimelineReactionSummaryFfi
import dev.ipf.marmotkit.TimelineUpdateTriggerFfi
import dev.ipf.marmotkit.TimelineUserReactionFfi
import dev.ipf.whitenoise.android.core.TimelineProjector
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.CONFIRMED_MESSAGE_ID
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.acceptedPendingSummary
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.authoritativeRoster
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.mediaImetaTag
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.mediaReference
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.projectedMediaMessage
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.uploadResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Keeps exact send ownership authoritative across controller recreation and history paging: peer confirmation,
 * a client token or MDK's accepted-pending id settles its own send, and matching content never does.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ConversationRecipientConfirmationReplayTest {
    /** A new controller must reconstruct receipt-backed delivery without a process-local optimistic bridge. */
    @Test
    fun aReopenedSnapshotRetainsConfirmedDeliveryWithoutASourceEvent() =
        runBlocking {
            val failed = failedRecord()
            val confirmed = receipt(failed).copy(recipientConfirmed = true, invalidationStatus = null)
            withSnapshot(page(failed)) { controller ->
                assertEquals(
                    "Delivery not confirmed",
                    TimelineProjector.invalidationWarning(controller.timelineRecords.getValue(ID)),
                )
                controller.testApplyLiveTimelineChanges(listOf(upsert(confirmed)))
                assertSettled(controller)
            }
            withSnapshot(page(confirmed)) { controller -> assertSettled(controller) }
        }

    /** Backward paging obtains the same settled native state as an initial snapshot or live upsert. */
    @Test
    fun anOlderPageRestoresTheConfirmedMessageAndItsReaction() =
        runBlocking {
            val confirmed = receipt(failedRecord()).copy(recipientConfirmed = true, invalidationStatus = null)
            val tail = timelineRecord(messageId = "newer-message", timelineAt = 2uL)
            val subscription =
                ScriptedConversationTimelineSubscription(
                    snapshotPage = page(tail).copy(hasMoreBefore = true),
                    backwardsPage = page(confirmed, tail),
                )
            withSubscription(subscription) { controller ->
                awaitConversationCondition { controller.hasMoreBefore }
                assertTrue(controller.loadOlderTimelinePage())
                assertSettled(controller)
                assertEquals(setOf(ID, tail.messageIdHex), controller.timeline.map { it.record.messageIdHex }.toSet())
            }
        }

    /** A withdrawal restores uncertainty; Android cannot retain a receipt the authoritative row no longer carries. */
    @Test
    fun withdrawingNativeConfirmationRestoresTheUnconfirmedWarning() =
        runBlocking {
            val failed = failedRecord()
            val confirmed = receipt(failed).copy(recipientConfirmed = true, invalidationStatus = null)
            withSnapshot(page(confirmed)) { controller ->
                assertSettled(controller)
                controller.testApplyLiveTimelineChanges(listOf(upsert(failed)))
                val item = controller.timeline.single()
                assertEquals(MessageStatus.Pending, item.status)
                assertTrue(controller.awaitingDelivery(item))
                assertEquals(
                    "Delivery not confirmed",
                    TimelineProjector.invalidationWarning(requireNotNull(item.projected)),
                )
                assertTrue(controller.reactions[ID].isNullOrEmpty())
            }
        }

    /** Self, unrelated and malformed reaction metadata never substitute for MDK's explicit delivery decision. */
    @Test
    fun reactionMetadataWithoutNativeConfirmationDoesNotSettleTheSend() =
        runBlocking {
            val failed = failedRecord()
            val reactions =
                listOf(
                    receipt(failed, sender = failed.sender),
                    receipt(failed, target = "another-message"),
                    receipt(failed, target = ""),
                )
            withSnapshot(page(failed)) { controller ->
                reactions.forEach { record ->
                    controller.testApplyLiveTimelineChanges(listOf(upsert(record)))
                    val item = controller.timeline.single()
                    assertEquals(MessageStatus.Pending, item.status)
                    assertTrue(controller.awaitingDelivery(item))
                    assertEquals(
                        "Delivery not confirmed",
                        TimelineProjector.invalidationWarning(requireNotNull(item.projected)),
                    )
                }
            }
        }

    /** Native receipt retention may outlive the reaction artwork without regressing delivery. */
    @Test
    fun retainedNativeConfirmationDoesNotRequireVisibleReactions() =
        runBlocking {
            val retained = failedRecord().copy(recipientConfirmed = true, invalidationStatus = null)
            withSnapshot(page(retained)) { controller ->
                val item = controller.timeline.single()
                assertEquals(MessageStatus.Sent, item.status)
                assertFalse(controller.awaitingDelivery(item))
                assertNull(TimelineProjector.invalidationWarning(requireNotNull(item.projected)))
                assertTrue(controller.reactions[ID].isNullOrEmpty())
            }
        }

    /**
     * An older page installs the newest window, so it can be the first commit to carry an accepted-pending text. Its
     * new row settles the bubble by the send's client token alone, or by MDK's accepted-pending id alone, so one
     * bubble shows while delivery is still unconfirmed (#6388).
     */
    @Test
    fun anOlderPageThatFirstCarriesAnAcceptedPendingTextSettlesItsBubble() =
        runTest {
            for (carriesClientToken in listOf(true, false)) {
                withAcceptedPendingText { controller, applies, tempId ->
                    val case = "client token carried: $carriesClientToken"
                    if (carriesClientToken) {
                        // Leave the token as the only match, as when the row lands before the send's answer does.
                        controller.acceptedPendingTextOptimisticIds.remove(SENT_ID)
                    }
                    val sent = ownRow(SENT_ID, clientToken = tempId.takeIf { carriesClientToken })
                    controller.applyOlderPage(OLDER, *HELD, sent)
                    assertEquals("$case — the page extends the held rows", 2, applies.last().committedProjectionCount)
                    val bubbles = controller.timeline.filter { it.record.plaintext == SENT_TEXT }
                    val bubbleIds = bubbles.map { it.record.messageIdHex }
                    assertEquals("$case — one bubble, the native row", listOf(SENT_ID), bubbleIds)
                    assertTrue("$case — the optimistic copy must be retired", controller.optimisticMessages.isEmpty())
                    assertTrue("$case — delivery is still unconfirmed", controller.awaitingDelivery(bubbles.single()))
                }
            }
        }

    /** Queued media takes the same path: an older page that first carries it settles the bubble by its accepted id. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun anOlderPageThatFirstCarriesAcceptedPendingMediaSettlesItsBubble() =
        runTest {
            // The media send hops through Main, so it must run on this test's scheduler, as the media send tests do.
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val reference = mediaReference()
            val state = mediaSendReconciliationAppState()
            val applies = mutableListOf<WindowApplyPerformanceSample>()
            val controller =
                ConversationController(
                    appState = state,
                    initialGroup = ConversationMediaSendFixtures.group(),
                    initialMemberSnapshot = ConversationMediaSendFixtures.memberSnapshot(),
                    groupRosterReader = { _, _ -> authoritativeRoster() },
                    mediaUploader = { _, _, _ -> uploadResult(reference).copy(sent = null) },
                    mediaImetaTagsBuilder = { _, _, _ -> listOf(mediaImetaTag()) },
                    mediaPublisher = { _, _, _, _ -> acceptedPendingSummary() },
                    onWindowApplyMeasured = applies::add,
                )
            try {
                controller.retryMembers()
                val history = HELD.map { it.copy(groupIdHex = ConversationMediaSendFixtures.GROUP_ID) }.toTypedArray()
                val older = OLDER.copy(groupIdHex = ConversationMediaSendFixtures.GROUP_ID)
                controller.applyTimelinePage(page(*history), replaceWindow = true, updatePagination = true)
                val photo = PendingAttachment(byteArrayOf(1, 2, 3, 4), "image/jpeg", "photo.jpg")
                controller.sendAttachments(listOf(photo), "")
                val pending = controller.optimisticMessages.values.single()
                assertEquals(MessageStatus.Pending, pending.status)
                // No relay source yet: the row is still unconfirmed, like the queued send it stands for.
                val sent = projectedMediaMessage(pending.record.recordedAt, reference).copy(sourceMessageIdHex = null)
                controller.applyOlderPage(older, *history, sent)
                assertEquals("the page extends the held rows", 2, applies.last().committedProjectionCount)
                val historyIds = (history.toList() + older).map { it.messageIdHex }.toSet()
                val bubbles = controller.timeline.filter { it.record.messageIdHex !in historyIds }
                val bubbleIds = bubbles.map { it.record.messageIdHex }
                assertEquals("one bubble, the native row", listOf(CONFIRMED_MESSAGE_ID), bubbleIds)
                assertTrue("the optimistic copy must be retired", controller.optimisticMessages.isEmpty())
                assertTrue("delivery is still unconfirmed", controller.awaitingDelivery(bubbles.single()))
            } finally {
                try {
                    finishMediaFixture(controller, state)
                } finally {
                    Dispatchers.resetMain()
                }
            }
        }

    /**
     * An older page adds history without guessing: a row from this account with the pending send's text and second,
     * but neither its client token nor its accepted-pending id, leaves the bubble pending beside it.
     */
    @Test
    fun anOlderPageNeverSettlesAPendingSendByMatchingItsContent() =
        runTest {
            withAcceptedPendingText { controller, applies, tempId ->
                val lookalike = ownRow(LOOKALIKE_ID)
                assertEquals(
                    "the lookalike must be what the content match would pick",
                    tempId,
                    optimisticMessageIdForProjection(
                        controller.optimisticMessages.values,
                        TimelineProjector.toAppMessageRecord(lookalike),
                        allowDelayedProjection = true,
                    ),
                )
                controller.applyOlderPage(lookalike, *HELD)
                assertEquals("the page extends the held rows", 1, applies.last().committedProjectionCount)
                assertEquals(setOf("msg:$tempId"), controller.optimisticMessages.keys)
                assertEquals(
                    setOf(LOOKALIKE_ID, tempId),
                    controller.timeline
                        .filter { it.record.plaintext == SENT_TEXT }
                        .map { it.record.messageIdHex }
                        .toSet(),
                )
            }
        }

    /**
     * Opens a two-row window, then sends [SENT_TEXT] through the production send path, which MDK accepts as pending
     * under [SENT_ID]. No live window runs, so the test's next page is the first commit to carry that row.
     */
    private suspend fun TestScope.withAcceptedPendingText(
        check: suspend TestScope.(ConversationController, List<WindowApplyPerformanceSample>, String) -> Unit,
    ) {
        val applies = mutableListOf<WindowApplyPerformanceSample>()
        val scripted =
            ScriptedConversationLiveSubscriptions(
                timelineScripts = emptyList(),
                group = conversationTimelineTestGroup(),
            )
        val controller =
            ConversationController(
                appState = conversationTimelineTestAppState(scripted.subscriptions),
                initialGroup = conversationTimelineTestGroup(),
                initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
                textPublisher = { _, _, _, _ ->
                    StateRecords.sendSummary(
                        messageIds = listOf(SENT_ID),
                        published = 0u,
                        acceptDisposition = SendAcceptDispositionFfi.ACCEPTED_PENDING,
                    )
                },
                markdownParser = { StateRecords.markdown() },
                clockMillis = { SENT_AT.toLong() * MILLIS_PER_SECOND },
                onWindowApplyMeasured = applies::add,
            )
        try {
            controller.applyTimelinePage(page(*HELD), replaceWindow = true, updatePagination = true)
            controller.send(SENT_TEXT)
            val tempId = checkNotNull(controller.acceptedPendingTextOptimisticIds[SENT_ID]) { "accepted as pending" }
            assertEquals(MessageStatus.Pending, controller.optimisticMessages.getValue("msg:$tempId").status)
            check(controller, applies, tempId)
        } finally {
            controller.onCleared()
        }
    }

    /** Applies [records] with the arguments an older-page load passes, which leave content matching off. */
    private suspend fun ConversationController.applyOlderPage(vararg records: TimelineMessageRecordFfi) =
        applyTimelinePage(page(*records), replaceWindow = false, updatePagination = true)

    /** A row this account sent with the pending send's text and second, unconfirmed by any recipient. */
    private fun ownRow(
        messageId: String,
        clientToken: String? = null,
    ) = timelineRecord(messageId = messageId, timelineAt = SENT_AT, plaintext = SENT_TEXT).copy(
        clientToken = clientToken,
        sourceMessageIdHex = null,
        direction = "sent",
        sender = ConversationTimelineTestIds.ACCOUNT_ID,
    )

    /** Exercises production subscription bootstrap and always retires the exact handle opened by this controller. */
    private suspend fun withSubscription(
        subscription: ScriptedConversationTimelineSubscription,
        check: suspend (ConversationController) -> Unit,
    ) {
        val scripted =
            ScriptedConversationLiveSubscriptions(
                timelineScripts = listOf(subscription),
                group = conversationTimelineTestGroup(),
            )
        val controller =
            ConversationController(
                appState = conversationTimelineTestAppState(scripted.subscriptions),
                initialGroup = conversationTimelineTestGroup(),
                initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
                startOnConstruction = true,
            )
        try {
            awaitConversationCondition { controller.timeline.isNotEmpty() }
            check(controller)
        } finally {
            controller.onCleared()
            awaitOpenedTimelineSubscriptionsClosed(scripted)
        }
    }

    /** Reopening uses a fresh controller, app state and subscription rather than retaining the old timeline. */
    private suspend fun withSnapshot(
        snapshot: TimelinePageFfi,
        check: suspend (ConversationController) -> Unit,
    ) = withSubscription(ScriptedConversationTimelineSubscription(snapshotPage = snapshot), check)

    /** The same native row must be settled, render its reaction and have no relay source fabricated by Android. */
    private fun assertSettled(controller: ConversationController) {
        val item = controller.timeline.single { it.record.messageIdHex == ID }
        assertEquals(MessageStatus.Sent, item.status)
        assertFalse(controller.awaitingDelivery(item))
        assertNull(item.projected?.sourceMessageIdHex)
        assertNull(TimelineProjector.invalidationWarning(requireNotNull(item.projected)))
        assertEquals("+", controller.reactions[ID]?.single()?.emoji)
    }

    /** A persisted historical failure has no process-local send identity or published relay event. */
    private fun failedRecord() =
        timelineRecord(messageId = ID, timelineAt = 1uL).copy(
            sourceMessageIdHex = null,
            direction = "sent",
            sender = ConversationTimelineTestIds.ACCOUNT_ID,
            invalidationStatus = "local_publish_failed",
        )

    /** Raw reaction metadata deliberately leaves the native confirmation decision unchanged. */
    private fun receipt(
        record: TimelineMessageRecordFfi,
        sender: String = ConversationTimelineTestIds.SENDER_ID,
        target: String = record.messageIdHex,
    ) = record.copy(
        reactions =
            TimelineReactionSummaryFfi(
                byEmoji = listOf(TimelineReactionEmojiFfi("+", 1u, listOf(sender))),
                userReactions =
                    listOf(
                        TimelineUserReactionFfi(
                            reactionMessageIdHex = "reaction",
                            targetMessageIdHex = target,
                            sender = sender,
                            emoji = "+",
                            reactedAt = 2uL,
                        ),
                    ),
            ),
    )

    /** Uses the native delivery trigger, which can also introduce or withdraw a reaction. */
    private fun upsert(record: TimelineMessageRecordFfi): TimelineMessageChangeFfi.Upsert =
        TimelineMessageChangeFfi.Upsert(TimelineUpdateTriggerFfi.DELIVERY_OR_SEND_STATE_CHANGED, record)

    /** An authoritative bounded page with no implicit Android reconstruction of delivery fields. */
    private fun page(vararg records: TimelineMessageRecordFfi) = TimelinePageFfi(records.toList(), false, false)

    private companion object {
        const val ID = "historical-send"
        const val SENT_TEXT = "queued while offline"
        const val SENT_AT = 10uL
        const val MILLIS_PER_SECOND = 1_000L
        val SENT_ID = "5e".repeat(32)
        val LOOKALIKE_ID = "1a".repeat(32)
        val OLDER = timelineRecord(messageId = "01".repeat(32), timelineAt = 7uL)
        val HELD =
            arrayOf(
                timelineRecord(messageId = "02".repeat(32), timelineAt = 8uL),
                timelineRecord(messageId = "03".repeat(32), timelineAt = 9uL),
            )
    }
}
