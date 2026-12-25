package dev.ipf.whitenoise.android.state

import android.app.Notification
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.marmotkit.RetentionSweepGroupOutcomeFfi
import dev.ipf.marmotkit.RetentionSweepStatusFfi
import dev.ipf.whitenoise.android.notifications.ConversationCardBarrier
import dev.ipf.whitenoise.android.notifications.ConversationCardOp
import dev.ipf.whitenoise.android.notifications.ConversationCardPostSynchronizer
import dev.ipf.whitenoise.android.notifications.ConversationCardPostedRegistry
import dev.ipf.whitenoise.android.notifications.ConversationCardTestHook
import dev.ipf.whitenoise.android.notifications.ConversationDismissalRequest
import dev.ipf.whitenoise.android.notifications.EXTRA_PAYLOAD_REVISION
import dev.ipf.whitenoise.android.notifications.LocalNotificationFormatter
import dev.ipf.whitenoise.android.notifications.LocalNotificationPresenter
import dev.ipf.whitenoise.android.notifications.NotificationDismissalKey
import dev.ipf.whitenoise.android.notifications.isOnlyAlertOnce
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * A sweep of expired disappearing messages takes the pruned ones off the chat's notifications and leaves the others,
 * without another alert. An expired message that MDK keeps because it is unread leaves with them, and so does whatever
 * the sweep cannot check.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
internal class PrunedNotificationContentTest : NotificationCandidateRetryTestBase() {
    /** A notification that covers only a newer message is left exactly as it was posted. */
    @Test
    fun aNewerMessageStaysNotified() =
        withStoredRows { fixture ->
            timeline.set(listOf(record(MESSAGE_ID, 12uL)))
            show(fixture.message(MESSAGE_ID, NEWER_TEXT))
            val posted = requireNotNull(liveCard(cardKey))
            sweep(fixture)
            assertEquals(listOf(NEWER_TEXT), cardMessages())
            assertEquals("the card must not be written again", revision(posted), revision(liveCard(cardKey)))
        }

    /** Only the pruned message leaves a notification that also covers a newer one, and nothing alerts again. */
    @Test
    fun aPrunedMessageLeavesItsNewerSibling() =
        withStoredRows { fixture ->
            show(fixture.message(OLDER_ID, PRUNED_TEXT))
            show(fixture.message(MESSAGE_ID, NEWER_TEXT))
            assertEquals(listOf(PRUNED_TEXT, NEWER_TEXT), cardMessages())
            val actions = requireNotNull(liveCard(cardKey)).actions.size
            timeline.set(listOf(record(MESSAGE_ID, 12uL), record(NEWER_ID, 13uL)))
            sweep(fixture)
            assertEquals(listOf(NEWER_TEXT), cardMessages())
            assertPrunedTextGone()
            val card = requireNotNull(liveCard(cardKey))
            assertTrue("the rewrite must stay silent", card.isOnlyAlertOnce())
            assertEquals("reply and mark as read stay", actions, card.actions.size)
        }

    /** Reply and mark as read leave with the pruned message they were made for. */
    @Test
    fun aPrunedNewestMessageTakesItsActions() =
        withStoredRows { fixture ->
            show(fixture.message(MESSAGE_ID, NEWER_TEXT))
            show(fixture.message(NEWER_ID, PRUNED_TEXT))
            timeline.set(listOf(record(MESSAGE_ID, 12uL)))
            sweep(fixture)
            assertEquals(listOf(NEWER_TEXT), cardMessages())
            assertPrunedTextGone()
            assertTrue(requireNotNull(liveCard(cardKey)).actions.isNullOrEmpty())
        }

    /** A notification whose messages were all pruned goes, even while the chat still holds other messages. */
    @Test
    fun aNotificationOfPrunedMessagesLeaves() =
        withStoredRows { fixture ->
            show(fixture.message(OLDER_ID, PRUNED_TEXT))
            timeline.set(listOf(record(MESSAGE_ID, 12uL)))
            sweep(fixture)
            assertFalse(cardActive())
        }

    /** MDK keeps an expired message until it is read, but a sweep still takes it off the notification. */
    @Test
    fun anExpiredUnreadMessageLeavesItsNewerSibling() =
        withStoredRows { fixture ->
            show(fixture.message(OLDER_ID, PRUNED_TEXT))
            show(fixture.message(MESSAGE_ID, NEWER_TEXT))
            timeline.set(listOf(expiring(OLDER_ID, 11uL, PAST_DEADLINE), expiring(MESSAGE_ID, 12uL, FUTURE_DEADLINE)))
            sweep(fixture)
            assertEquals(listOf(NEWER_TEXT), cardMessages())
            assertPrunedTextGone()
            assertTrue("the rewrite must stay silent", requireNotNull(liveCard(cardKey)).isOnlyAlertOnce())
        }

    /** A notification that holds only expired messages goes, although MDK still stores them all. */
    @Test
    fun aNotificationOfExpiredUnreadMessagesLeaves() =
        withStoredRows { fixture ->
            show(fixture.message(OLDER_ID, PRUNED_TEXT))
            show(fixture.message(MESSAGE_ID, PRUNED_TEXT))
            timeline.set(listOf(expiring(OLDER_ID, 11uL, PAST_DEADLINE), expiring(MESSAGE_ID, 12uL, PAST_DEADLINE)))
            sweep(fixture)
            assertFalse(cardActive())
        }

    /** A stored message whose deadline MDK does not know may have expired, so the whole notification goes. */
    @Test
    fun aMessageWithAnUnknownDeadlineTakesTheNotification() =
        withStoredRows { fixture ->
            show(fixture.message(OLDER_ID, PRUNED_TEXT))
            show(fixture.message(MESSAGE_ID, NEWER_TEXT))
            val unknown = record(OLDER_ID, 11uL).copy(retentionSeconds = null, retentionExpiresAt = null)
            timeline.set(listOf(unknown, record(MESSAGE_ID, 12uL)))
            sweep(fixture)
            assertFalse(cardActive())
        }

    /** A sweep that prunes nothing leaves the notification alone, even when its unread message has expired. */
    @Test
    fun aSweepThatPrunesNothingLeavesTheNotification() =
        withStoredRows { fixture ->
            show(fixture.message(MESSAGE_ID, NEWER_TEXT))
            val posted = requireNotNull(liveCard(cardKey))
            timeline.set(listOf(expiring(MESSAGE_ID, 12uL, PAST_DEADLINE)))
            sweep(fixture, RetentionSweepStatusFfi.DEFERRED_UNREAD, prunedMessages = 0uL)
            assertEquals(listOf(NEWER_TEXT), cardMessages())
            assertEquals("the card must not be written again", revision(posted), revision(liveCard(cardKey)))
        }

    /** A notification an earlier process posted is checked message by message too. */
    @Test
    fun aNotificationOfAnEarlierProcessKeepsItsNewerMessage() =
        withStoredRows { fixture ->
            show(fixture.message(OLDER_ID, PRUNED_TEXT))
            show(fixture.message(MESSAGE_ID, NEWER_TEXT))
            restartProcess()
            timeline.set(listOf(record(MESSAGE_ID, 12uL)))
            sweep(fixture)
            assertEquals(listOf(NEWER_TEXT), cardMessages())
            assertPrunedTextGone()
        }

    /** A message written at the moment of a sweep stays posted with its sibling, so nothing has to alert again. */
    @Test
    fun aMessageWrittenDuringASweepStays() =
        withStoredRows { fixture ->
            timeline.set(listOf(record(OLDER_ID, 11uL), record(MESSAGE_ID, 12uL)))
            show(fixture.message(OLDER_ID, OLDER_TEXT))
            val written = showDuringASweep(fixture, fixture.message(MESSAGE_ID, NEWER_TEXT))
            assertTrue("a refused write would be posted and alert again", written)
            assertEquals(listOf(OLDER_TEXT, NEWER_TEXT), cardMessages())
        }

    /** A pruned message written at the moment of its sweep still leaves. */
    @Test
    fun aPrunedMessageWrittenDuringItsSweepLeaves() =
        withStoredRows { fixture ->
            timeline.set(listOf(record(NEWER_ID, 13uL)))
            showDuringASweep(fixture, fixture.message(MESSAGE_ID, PRUNED_TEXT))
            assertFalse(cardActive())
        }

    /** Content that cannot be looked up is not kept when it is written at the moment of a sweep. */
    @Test
    fun anUncheckableCardWrittenDuringASweepLeaves() =
        withStoredRows { fixture ->
            val reaction = fixture.message(NEWER_ID, "").copy(reactionEmoji = "👍", reactedToPreview = PRUNED_TEXT)
            timeline.set(listOf(record(MESSAGE_ID, 12uL), record(NEWER_ID, 13uL)))
            assertFalse(showDuringASweep(fixture, reaction))
            assertNull(liveCard(LocalNotificationFormatter.reactionDismissalKey(ACCOUNT_REF, GROUP_ID)))
            val unnamed = fixture.message(MESSAGE_ID, PRUNED_TEXT).copy(messageIdHex = null)
            assertFalse(showDuringASweep(fixture, unnamed))
            assertFalse(cardActive())
        }

    /** While the tray stays unreadable, a card written after the sweep's boundary may show pruned text and leaves. */
    @Test
    fun aCardThatCannotBeCheckedLeaves() =
        withStoredRows { fixture ->
            timeline.set(listOf(record(MESSAGE_ID, 12uL)))
            show(fixture.message(MESSAGE_ID, PRUNED_TEXT))
            WhiteNoiseAppState::class.java
                .getDeclaredField("localNotificationPresenter")
                .apply { isAccessible = true }
                .set(
                    fixture.appState,
                    LocalNotificationPresenter(context, activeNotificationsProvider = { error("no tray") }),
                )
            val boundary = ConversationDismissalRequest(ACCOUNT_REF, GROUP_ID, cutoffMs = 0L)
            fixture.appState.removePrunedNotificationContent(boundary)
            assertFalse(cardActive())
        }

    /** A message whose row stays unreadable may be the pruned one, so it leaves. */
    @Test
    fun aMessageThatCannotBeReadLeaves() {
        val reads = AtomicInteger()
        val fail = {
            reads.incrementAndGet()
            throw MarmotKitException.StorageBusy("busy")
        }
        withStoredRows(beforeRead = fail) { fixture ->
            show(fixture.message(MESSAGE_ID, PRUNED_TEXT))
            reads.set(0)
            sweep(fixture)
            assertFalse(cardActive())
            assertTrue("the row must be read again before it counts as unreadable", reads.get() > 1)
        }
    }

    /** A row that is only briefly unreadable does not cost the notification. */
    @Test
    fun aBrieflyUnreadableMessageStays() {
        val failures = AtomicInteger(1)
        val failOnce = { if (failures.getAndDecrement() > 0) throw MarmotKitException.StorageBusy("busy") }
        withStoredRows(beforeRead = failOnce) { fixture ->
            timeline.set(listOf(record(MESSAGE_ID, 12uL)))
            show(fixture.message(MESSAGE_ID, NEWER_TEXT))
            failures.set(1)
            sweep(fixture)
            assertEquals(listOf(NEWER_TEXT), cardMessages())
            assertTrue("the failure must have been met", failures.get() <= 0)
        }
    }

    /** A message posted without an id cannot be looked up, so it leaves and its known sibling stays. */
    @Test
    fun aMessageWithoutAnIdLeaves() =
        withStoredRows { fixture ->
            show(fixture.message(OLDER_ID, PRUNED_TEXT).copy(messageIdHex = null))
            show(fixture.message(MESSAGE_ID, NEWER_TEXT))
            timeline.set(listOf(record(MESSAGE_ID, 12uL)))
            sweep(fixture)
            assertEquals(listOf(NEWER_TEXT), cardMessages())
            assertPrunedTextGone()
        }

    /** A reaction quotes a message its notification does not name, so it leaves and the message stays. */
    @Test
    fun aReactionLeavesBecauseOfItsQuote() =
        withStoredRows { fixture ->
            val reactionKey = LocalNotificationFormatter.reactionDismissalKey(ACCOUNT_REF, GROUP_ID)
            show(fixture.message(MESSAGE_ID, NEWER_TEXT))
            show(fixture.message(NEWER_ID, "").copy(reactionEmoji = "👍", reactedToPreview = PRUNED_TEXT))
            assertNotNull(liveCard(reactionKey))
            timeline.set(listOf(record(MESSAGE_ID, 12uL), record(NEWER_ID, 13uL)))
            sweep(fixture)
            assertNull(liveCard(reactionKey))
            assertEquals(listOf(NEWER_TEXT), cardMessages())
        }

    /** A notification without content, as shown while the app is locked, stays while its message is stored. */
    @Test
    fun aNotificationWithoutContentFollowsItsMessage() =
        withStoredRows { fixture ->
            show(fixture.message(MESSAGE_ID, NEWER_TEXT), redactContent = true)
            timeline.set(listOf(record(MESSAGE_ID, 12uL), record(NEWER_ID, 13uL)))
            sweep(fixture)
            assertTrue("its message is stored", cardActive())
            timeline.set(listOf(record(NEWER_ID, 13uL)))
            sweep(fixture)
            assertFalse("its message was pruned", cardActive())
        }

    /** A mention stays when the user has already swiped the chat's other notification away. */
    @Test
    fun aMentionStaysAfterItsSiblingWasSwipedAway() =
        withStoredRows { fixture ->
            val mentionKey = LocalNotificationFormatter.mentionDismissalKey(ACCOUNT_REF, GROUP_ID)
            show(fixture.message(OLDER_ID, PRUNED_TEXT))
            show(fixture.message(MESSAGE_ID, NEWER_TEXT).copy(isMention = true))
            manager().cancel(cardKey.tag, cardKey.id)
            timeline.set(listOf(record(MESSAGE_ID, 12uL)))
            sweep(fixture)
            assertNotNull(liveCard(mentionKey))
            assertFalse(cardActive())
        }

    /** A tray that cannot be read, or does not list an accepted card, is reported and not taken as clean. */
    @Test
    fun aCardThatCannotBeSeenIsNotTakenAsClean() =
        withStoredRows { fixture ->
            show(fixture.message(MESSAGE_ID, PRUNED_TEXT))
            val request = ConversationDismissalRequest(ACCOUNT_REF, GROUP_ID, System.currentTimeMillis())
            val unreadable =
                LocalNotificationPresenter(context, activeNotificationsProvider = { error("no tray") })
            assertFalse(unreadable.reconciler.removePrunedMessages(request, cancelsUnlistedCard = true) { true })
            val unlisted = LocalNotificationPresenter(context, activeNotificationsProvider = { emptyArray() })
            assertFalse(unlisted.reconciler.removePrunedMessages(request, cancelsUnlistedCard = false) { true })
            assertTrue("the first pass must not cancel it", cardActive())
            assertTrue(unlisted.reconciler.removePrunedMessages(request, cancelsUnlistedCard = true) { true })
            assertFalse(cardActive())
        }

    /** Runs [block] on a fixture that reads single rows of [timeline], calling [beforeRead] before each read. */
    private fun withStoredRows(
        beforeRead: () -> Unit = {},
        block: suspend (NotificationBootstrapTestFixture) -> Unit,
    ) = withFixture(
        onTimelineQuery = { _, query ->
            beforeRead()
            steppedPage(query, timeline.get())
        },
        block = block,
    )

    /** Posts [update] directly, past the gate that decides new notifications. */
    private suspend fun show(
        update: NotificationUpdateFfi,
        redactContent: Boolean = false,
    ) = assertTrue(
        LocalNotificationPresenter(context).show(update, redactContent = redactContent, shortNpub = { "sender" }),
    )

    /** A stored message that expires at [deadline], in Unix seconds. */
    private fun expiring(
        messageIdHex: String,
        timelineAt: ULong,
        deadline: ULong,
    ) = record(messageIdHex, timelineAt).copy(retentionSeconds = 60uL, retentionExpiresAt = deadline)

    /** Applies a sweep of the chat, by default one that pruned one expired message. */
    private suspend fun sweep(
        fixture: NotificationBootstrapTestFixture,
        status: RetentionSweepStatusFfi = RetentionSweepStatusFfi.PRUNED,
        prunedMessages: ULong = 1uL,
    ) {
        val outcome =
            RetentionSweepGroupOutcomeFfi(
                groupIdHex = GROUP_ID,
                status = status,
                prunedMessages = prunedMessages,
                secretsDeleted = 0uL,
                mediaCiphertextSha256 = emptyList(),
                failureKind = null,
            )
        fixture.appState.applyRetentionSweepOutcomes(ACCOUNT_REF, listOf(outcome), null)
    }

    /**
     * Shows [update] while a sweep takes its boundary between the write and the write's last check, then finishes that
     * sweep. Returns whether the write was kept.
     */
    private suspend fun showDuringASweep(
        fixture: NotificationBootstrapTestFixture,
        update: NotificationUpdateFfi,
    ): Boolean {
        val retirement = fixture.appState.localNotificationPresenter.retirement
        val boundary = AtomicReference<ConversationDismissalRequest?>()
        ConversationCardPostSynchronizer.testHook =
            object : ConversationCardTestHook {
                override fun onBarrier(
                    op: ConversationCardOp,
                    barrier: ConversationCardBarrier,
                    notificationTag: String,
                    notificationId: Int,
                ) {
                    val written =
                        op == ConversationCardOp.SHOW_NOTIFY && barrier == ConversationCardBarrier.AFTER_WRITE
                    if (written && boundary.get() == null) {
                        boundary.set(retirement.captureConversationDismissal(ACCOUNT_REF, GROUP_ID, endsWaits = false))
                    }
                }
            }
        val kept =
            try {
                LocalNotificationPresenter(context).show(update, shortNpub = { "sender" })
            } finally {
                ConversationCardPostSynchronizer.testHook = null
            }
        val request = requireNotNull(boundary.get()) { "the sweep must meet the write" }
        fixture.appState.removePrunedNotificationContent(request)
        return kept
    }

    /** Leaves the message card as an earlier process posted it: another process's revision, and no record of it. */
    private fun restartProcess() {
        val card = requireNotNull(liveCard(cardKey)).clone()
        card.extras.putString(EXTRA_PAYLOAD_REVISION, "earlier-process:1")
        manager().notify(cardKey.tag, cardKey.id, card)
        ConversationCardPostedRegistry.resetForTests()
    }

    private fun liveCard(key: NotificationDismissalKey): Notification? =
        manager().activeNotifications.firstOrNull { it.tag == key.tag && it.id == key.id }?.notification

    /** Identifies one write of a card, so an untouched card can be told from a rewritten one. */
    private fun revision(card: Notification?): String? = requireNotNull(card).extras.getString(EXTRA_PAYLOAD_REVISION)

    private fun assertPrunedTextGone() = assertFalse(activeCardText().orEmpty().contains(PRUNED_TEXT))

    private companion object {
        const val PRUNED_TEXT = "expired text"
        const val OLDER_TEXT = "older unread text"
        const val NEWER_TEXT = "unread text"

        /** 1970 and 2096, so that no run of the test can fall on the other side. */
        const val PAST_DEADLINE = 60uL
        const val FUTURE_DEADLINE = 4_000_000_000uL
    }
}
