package dev.ipf.whitenoise.android.state

import android.os.Looper
import dev.ipf.marmotkit.ChatListMessageDeliveryStateFfi.DELIVERED
import dev.ipf.marmotkit.ChatListMessageDeliveryStateFfi.FAILED
import dev.ipf.marmotkit.ChatListMessageDeliveryStateFfi.NOT_APPLICABLE
import dev.ipf.marmotkit.ChatListMessageDeliveryStateFfi.PENDING
import dev.ipf.marmotkit.ChatListUpdateTriggerFfi
import dev.ipf.whitenoise.android.state.OptimisticSentPreviewFixtures.ACCOUNT_REF
import dev.ipf.whitenoise.android.state.OptimisticSentPreviewFixtures.appState
import dev.ipf.whitenoise.android.state.OptimisticSentPreviewFixtures.applySubscriptionChatListRow
import dev.ipf.whitenoise.android.state.OptimisticSentPreviewFixtures.controllerWithRows
import dev.ipf.whitenoise.android.state.OptimisticSentPreviewFixtures.firstPreview
import dev.ipf.whitenoise.android.state.OptimisticSentPreviewFixtures.lastPreview
import dev.ipf.whitenoise.android.state.OptimisticSentPreviewFixtures.preview
import dev.ipf.whitenoise.android.state.OptimisticSentPreviewFixtures.replaceRows
import dev.ipf.whitenoise.android.state.OptimisticSentPreviewFixtures.row
import dev.ipf.whitenoise.android.state.OptimisticSentPreviewFixtures.singlePreview
import dev.ipf.whitenoise.android.state.OptimisticSentPreviewFixtures.withLast
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@Suppress("LargeClass") // Optimistic-preview interleavings share one controller fixture.
class OptimisticSentPreviewOrderingTest {
    @Test
    fun firstReturnFramePublishesOptimisticPreviewAtFinalSameSecondIndex() {
        val controller = controllerWithRows(row("chat-a", "Alpha", 20uL), row("chat-b", "Zulu", 10uL))
        assertEquals(listOf("chat-a", "chat-b"), controller.items.map { it.id })
        controller.setChatListVisible(false)
        assertTrue(controller.applyOptimisticSentPreview("chat-b", preview("temp-b", "pending B", 20uL)))
        controller.setChatListVisible(true)
        assertEquals(listOf("chat-b", "chat-a"), controller.items.map { it.id })
        val optimistic = controller.items.first().projection
        assertEquals("pending B", optimistic?.lastMessage?.plaintext)
        assertEquals(PENDING, optimistic?.lastMessage?.deliveryState)
        assertEquals(20uL, optimistic?.activitySortAt)
        assertEquals(20uL, controller.items.first().latestAt)
    }

    /** A delivered projection must refresh a list that became visible before native settlement completed. */
    @Test
    fun deliveredProjectionRefreshesPendingPreviewWhileChatListIsAlreadyVisible() {
        val appState = appState()
        val controller = controllerWithRows(appState, row("chat-a", "Alpha", 20uL), row("chat-b", "Zulu", 10uL))
        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-b", "pending B", 20uL))
        appState.acceptedPendingTextOptimisticIds(ACCOUNT_REF, "chat-b")["confirmed-b"] = "temp-b"
        controller.setChatListVisible(true)
        assertEquals(PENDING, controller.firstPreview()?.deliveryState)
        applySubscriptionChatListRow(
            controller,
            row("chat-b", "Zulu", 20uL).withLast("confirmed-b", "pending B", DELIVERED),
            ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE,
        )
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
        val delivered = controller.firstPreview()
        assertEquals("confirmed-b", delivered?.messageIdHex)
        assertEquals(DELIVERED, delivered?.deliveryState)
    }

    /** A shape-only delivered row cannot settle a pending send without its canonical accepted ID. */
    @Test
    fun deliveredProjectionWithoutAcceptedPendingIdentityRemainsProvisional() {
        val controller = controllerWithRows(row("chat-b", "Zulu", 10uL))
        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-b", "same text", 20uL))
        applySubscriptionChatListRow(
            controller,
            row("chat-b", "Zulu", 20uL).withLast("unrelated-confirmed-b", "same text", DELIVERED),
            ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE,
        )
        controller.setChatListVisible(true)
        val visible = controller.singlePreview()
        assertEquals("temp-b", visible?.messageIdHex)
        assertEquals(PENDING, visible?.deliveryState)
        controller.rollbackOptimisticSentPreview("chat-b", "temp-b")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
        assertEquals("unrelated-confirmed-b", controller.singlePreview()?.messageIdHex)
        assertEquals(DELIVERED, controller.singlePreview()?.deliveryState)
    }

    @Test
    fun authoritativeEchoWhileSendIsPendingStillRollsBackOnFailure() {
        val controller = controllerWithRows(row("chat-a", "Alpha", 20uL), row("chat-b", "Zulu", 10uL))
        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-b", "pending B", 20uL))
        controller.applyChatListRow(row("chat-b", "Zulu", 20uL).withLast("confirmed-b", "pending B", NOT_APPLICABLE))
        controller.rollbackOptimisticSentPreview("chat-b", "temp-b")
        controller.setChatListVisible(true)
        assertEquals(listOf("chat-a", "chat-b"), controller.items.map { it.id })
        assertEquals("message-chat-b", controller.lastPreview()?.messageIdHex)
    }

    @Test
    fun deletingAnInterveningNewerMessageRestoresThePendingPreview() {
        val controller = controllerWithRows(row("chat-a", "Alpha", 20uL), row("chat-b", "Zulu", 10uL))
        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-b", "last chat-b", 10uL))
        applySubscriptionChatListRow(
            controller,
            row("chat-b", "Zulu", 30uL).withLast("incoming-b", "newer B", NOT_APPLICABLE),
            ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE,
        )
        applySubscriptionChatListRow(
            controller,
            row("chat-b", "Zulu", 10uL).copy(activitySortAt = 30uL, updatedAt = 30uL),
            ChatListUpdateTriggerFfi.LAST_MESSAGE_DELETED,
        )
        controller.setChatListVisible(true)
        val chatB = controller.items.single { it.id == "chat-b" }
        val visiblePreview = chatB.projection?.lastMessage
        assertEquals("temp-b", visiblePreview?.messageIdHex)
        assertEquals("last chat-b", visiblePreview?.plaintext)
        assertEquals(PENDING, visiblePreview?.deliveryState)
    }

    @Test
    fun authoritativeEchoWhileSendIsPendingReconcilesAfterSuccess() {
        val controller = controllerWithRows(row("chat-a", "Alpha", 20uL), row("chat-b", "Zulu", 10uL))
        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-b", "pending B", 20uL))
        controller.applyChatListRow(row("chat-b", "Zulu", 20uL).withLast("confirmed-b", "pending B", NOT_APPLICABLE))
        controller.commitOptimisticSentPreview("chat-b", "temp-b", "confirmed-b")
        controller.setChatListVisible(true)
        assertEquals(listOf("chat-b", "chat-a"), controller.items.map { it.id })
        assertEquals("confirmed-b", controller.firstPreview()?.messageIdHex)
        assertEquals(NOT_APPLICABLE, controller.firstPreview()?.deliveryState)
    }

    @Test
    fun lateEchoCannotMoveTheSameChatBehindANewerAuthoritativeMessage() {
        val controller = controllerWithRows(row("chat-b", "Zulu", 10uL))
        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-b", "pending B", 20uL))
        controller.applyChatListRow(
            row("chat-b", "Zulu", 20uL).withLast("z-newer-b", "newer B", NOT_APPLICABLE).copy(
                unreadCount = 1uL,
                hasUnread = true,
                firstUnreadMessageIdHex = "z-newer-b",
                manuallyMarkedUnread = true,
            ),
        )
        controller.applyChatListRow(row("chat-b", "Zulu", 20uL).withLast("zz-echo-b", "pending B", NOT_APPLICABLE))
        controller.setChatListVisible(true)
        assertEquals("z-newer-b", controller.singlePreview()?.messageIdHex)
        assertEquals("newer B", controller.singlePreview()?.plaintext)
        assertEquals(
            1uL,
            controller.items
                .single()
                .projection
                ?.unreadCount,
        )
        assertEquals(
            "z-newer-b",
            controller.items
                .single()
                .projection
                ?.firstUnreadMessageIdHex,
        )
        assertEquals(
            true,
            controller.items
                .single()
                .projection
                ?.manuallyMarkedUnread,
        )
    }

    /** Checks a waiting snapshot captured before a newer unread action with either same-second sort order. */
    @Test
    fun lateWaitingWindowPreservesAllUnreadStateInBothSameSecondIdOrders() {
        for (incomingId in listOf("aa-incoming", "zz-incoming")) {
            val controller = controllerWithRows(row("chat-b", "Zulu", 10uL))
            controller.setChatListVisible(false)
            controller.applyOptimisticSentPreview("chat-b", preview("temp-b", "pending B", 20uL))
            val waiting = row("chat-b", "Zulu", 20uL).withLast("mm-waiting", "pending B", PENDING)
            val incoming =
                row("chat-b", "Zulu", 20uL).withLast(incomingId, "newer B", NOT_APPLICABLE).copy(
                    unreadCount = 1uL,
                    hasUnread = true,
                    firstUnreadMessageIdHex = incomingId,
                    manuallyMarkedUnread = true,
                )
            applySubscriptionChatListRow(controller, incoming, ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE)
            replaceRows(controller, listOf(waiting))
            controller.setChatListVisible(true)

            val projection = requireNotNull(controller.items.single().projection)
            assertEquals(incomingId, projection.lastMessage?.messageIdHex)
            assertEquals(1uL, projection.unreadCount)
            assertTrue(projection.hasUnread)
            assertEquals(incomingId, projection.firstUnreadMessageIdHex)
            assertTrue(projection.manuallyMarkedUnread)
            controller.onCleared()
        }
    }

    @Test
    fun lateAcceptedPendingSettlementCannotRestoreOverNewerUnreadActivity() {
        val controller = controllerWithRows(row("chat-b", "Zulu", 10uL))
        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-b", "pending B", 20uL))
        applySubscriptionChatListRow(
            controller,
            row("chat-b", "Zulu", 20uL).withLast("confirmed-b", "pending B", NOT_APPLICABLE),
            ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE,
        )
        applySubscriptionChatListRow(
            controller,
            row("chat-b", "Zulu", 30uL).copy(
                lastMessage =
                    preview("incoming-b", "newer unread B", 30uL, NOT_APPLICABLE),
                unreadCount = 1uL,
                hasUnread = true,
                firstUnreadMessageIdHex = "incoming-b",
            ),
            ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE,
        )
        controller.commitOptimisticSentPreview("chat-b", "temp-b", "confirmed-b")
        controller.setChatListVisible(true)
        val converged = controller.items.single().projection
        assertEquals("incoming-b", converged?.lastMessage?.messageIdHex)
        assertEquals("newer unread B", converged?.lastMessage?.plaintext)
        assertEquals(1uL, converged?.unreadCount)
        assertEquals(true, converged?.hasUnread)
        assertEquals("incoming-b", converged?.firstUnreadMessageIdHex)
        assertEquals(30uL, converged?.activitySortAt)
    }

    @Test
    fun laterIncomingSameSecondActivitySupersedesTheOptimisticTieBreak() {
        val controller = controllerWithRows(row("chat-a", "Alpha", 20uL), row("chat-b", "Zulu", 10uL))
        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-b", "pending B", 20uL))
        controller.setChatListVisible(true)
        assertEquals(listOf("chat-b", "chat-a"), controller.items.map { it.id })
        controller.setChatListVisible(false)
        controller.applyChatListRow(row("chat-a", "Alpha", 20uL).withLast("z-incoming-a", "incoming A", NOT_APPLICABLE))
        controller.setChatListVisible(true)
        assertEquals(listOf("chat-a", "chat-b"), controller.items.map { it.id })
        assertEquals("z-incoming-a", controller.firstPreview()?.messageIdHex)
    }

    @Test
    fun earlierEchoCannotReplaceANewerRapidPreviewOrJumpAhead() {
        val controller = controllerWithRows(row("chat-a", "Alpha", 10uL), row("chat-b", "Zulu", 10uL))
        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-1", "pending 1", 20uL))
        controller.applyOptimisticSentPreview("chat-b", preview("temp-2", "pending 2", 20uL))
        controller.applyChatListRow(row("chat-a", "Alpha", 20uL).withLast("z-incoming-a", "incoming A", NOT_APPLICABLE))
        controller.applyChatListRow(
            row("chat-b", "Zulu", 20uL).withLast("z-authoritative-1", "pending 1", NOT_APPLICABLE),
        )
        controller.setChatListVisible(true)
        assertEquals(listOf("chat-a", "chat-b"), controller.items.map { it.id })
        assertEquals("temp-2", controller.lastPreview()?.messageIdHex)
    }

    @Test
    fun identicalRapidSendEchoIsReassignedWhenItPrecedesCommitCallbacks() {
        val controller = controllerWithRows(row("chat-b", "Zulu", 10uL))
        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-1", "same text", 20uL))
        controller.applyOptimisticSentPreview("chat-b", preview("temp-2", "same text", 20uL))
        controller.applyChatListRow(row("chat-b", "Zulu", 20uL).withLast("confirmed-2", "same text", NOT_APPLICABLE))
        controller.commitOptimisticSentPreview("chat-b", "temp-1", "confirmed-1")
        controller.commitOptimisticSentPreview("chat-b", "temp-2", "confirmed-2")
        controller.applyChatListRow(row("chat-b", "Zulu", 20uL).withLast("confirmed-1", "same text", NOT_APPLICABLE))
        controller.setChatListVisible(true)
        assertEquals("confirmed-2", controller.singlePreview()?.messageIdHex)
    }

    @Test
    fun replacementSnapshotGivesANewSameSecondRowFreshOrder() {
        val controller = controllerWithRows(row("chat-b", "Zulu", 10uL))
        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-b", "pending B", 20uL))
        replaceRows(
            controller,
            listOf(
                row("chat-b", "Zulu", 20uL).withLast("z-authoritative-b", "pending B", NOT_APPLICABLE),
                row("chat-c", "Omega", 20uL),
            ),
        )
        controller.setChatListVisible(true)
        assertEquals(listOf("chat-c", "chat-b"), controller.items.map { it.id })
    }

    @Test
    fun replacementSnapshotCannotReuseStaleSequenceForChangedActivity() {
        val controller = controllerWithRows(row("chat-a", "Alpha", 10uL), row("chat-b", "Zulu", 10uL))
        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-b", "pending B", 20uL))
        replaceRows(
            controller,
            listOf(
                row("chat-a", "Alpha", 20uL).withLast("z-incoming-a", "incoming A", NOT_APPLICABLE),
                row("chat-b", "Zulu", 20uL).withLast("z-authoritative-b", "pending B", NOT_APPLICABLE),
            ),
        )
        controller.setChatListVisible(true)
        assertEquals(listOf("chat-a", "chat-b"), controller.items.map { it.id })
    }

    @Test
    fun authoritativeEchoDoesNotJumpAheadOfLaterSameSecondActivity() {
        val controller = controllerWithRows(row("chat-a", "Alpha", 10uL), row("chat-b", "Zulu", 10uL))
        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-b", "pending B", 20uL))
        controller.applyChatListRow(row("chat-a", "Alpha", 20uL).withLast("z-incoming-a", "incoming A", NOT_APPLICABLE))
        controller.setChatListVisible(true)
        assertEquals(listOf("chat-a", "chat-b"), controller.items.map { it.id })
        controller.setChatListVisible(false)
        controller.applyChatListRow(
            row("chat-b", "Zulu", 20uL).withLast("z-authoritative-b", "pending B", NOT_APPLICABLE),
        )
        controller.setChatListVisible(true)
        assertEquals(listOf("chat-a", "chat-b"), controller.items.map { it.id })
    }

    @Test
    fun sameSecondAuthoritativeEchoDoesNotMoveTheOptimisticRowAgain() {
        val controller = controllerWithRows(row("chat-a", "Alpha", 20uL), row("chat-b", "Zulu", 10uL))
        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-b", "pending B", 20uL))
        controller.setChatListVisible(true)
        assertEquals(listOf("chat-b", "chat-a"), controller.items.map { it.id })
        controller.setChatListVisible(false)
        val authoritativeRow = row("chat-b", "Zulu", 20uL).withLast("z-authoritative-b", "pending B", NOT_APPLICABLE)
        controller.applyChatListRow(authoritativeRow)
        controller.commitOptimisticSentPreview("chat-b", "temp-b", "z-authoritative-b")
        controller.applyChatListRow(authoritativeRow.copy(activitySortAt = 10uL, updatedAt = 10uL))
        controller.setChatListVisible(true)
        assertEquals(listOf("chat-b", "chat-a"), controller.items.map { it.id })
        val projection = controller.items.first().projection
        assertEquals("z-authoritative-b", projection?.lastMessage?.messageIdHex)
        assertEquals(20uL, projection?.activitySortAt)
    }

    @Test
    fun failedSendStaysVisibleAsFailedOnTheRow() {
        val controller = controllerWithRows(row("chat-a", "Alpha", 20uL), row("chat-b", "Zulu", 10uL))
        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-b", "pending B", 20uL))
        controller.failOptimisticSentPreview("chat-b", "temp-b")
        controller.setChatListVisible(true)

        // A failed bubble keeps the row's failed preview until genuinely newer group activity.
        val failedRow = controller.items.first()
        assertEquals("chat-b", failedRow.id)
        assertEquals("temp-b", failedRow.projection?.lastMessage?.messageIdHex)
        assertEquals(FAILED, failedRow.projection?.lastMessage?.deliveryState)

        // Only discarding the failed send returns the row to the pre-send baseline.
        controller.setChatListVisible(false)
        controller.rollbackOptimisticSentPreview("chat-b", "temp-b")
        controller.setChatListVisible(true)
        assertEquals(listOf("chat-a", "chat-b"), controller.items.map { it.id })
    }

    @Test
    fun abandonedSendFallsBackToTheStillFailedEarlierSend() {
        val controller = controllerWithRows(row("chat-a", "Alpha", 10uL), row("chat-b", "Zulu", 10uL))
        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-1", "pending 1", 20uL))
        controller.failOptimisticSentPreview("chat-b", "temp-1")
        controller.applyOptimisticSentPreview("chat-b", preview("temp-2", "pending 2", 30uL))
        controller.rollbackOptimisticSentPreview("chat-b", "temp-2")
        controller.setChatListVisible(true)
        val failedRow =
            controller.items
                .single { it.id == "chat-b" }
                .projection
                ?.lastMessage
        assertEquals("temp-1", failedRow?.messageIdHex)
        assertEquals(FAILED, failedRow?.deliveryState)
    }

    @Test
    fun abandonedNewerFailureFallsBackToTheStillFailedEarlierSend() {
        val controller = controllerWithRows(row("chat-a", "Alpha", 10uL), row("chat-b", "Zulu", 10uL))
        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-1", "pending 1", 20uL))
        controller.failOptimisticSentPreview("chat-b", "temp-1")
        controller.applyOptimisticSentPreview("chat-b", preview("temp-2", "pending 2", 30uL))
        controller.failOptimisticSentPreview("chat-b", "temp-2")
        controller.rollbackOptimisticSentPreview("chat-b", "temp-2")
        controller.setChatListVisible(true)
        val failedRow =
            controller.items
                .single { it.id == "chat-b" }
                .projection
                ?.lastMessage
        assertEquals("temp-1", failedRow?.messageIdHex)
        assertEquals(FAILED, failedRow?.deliveryState)
    }

    @Test
    fun confirmedNewerSendStillSupersedesTheEarlierFailure() {
        val controller = controllerWithRows(row("chat-a", "Alpha", 10uL), row("chat-b", "Zulu", 10uL))
        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-1", "pending 1", 20uL))
        controller.failOptimisticSentPreview("chat-b", "temp-1")
        controller.applyOptimisticSentPreview("chat-b", preview("temp-2", "pending 2", 30uL))
        controller.commitOptimisticSentPreview("chat-b", "temp-2", "confirmed-2")
        controller.setChatListVisible(true)
        val confirmedRow =
            controller.items
                .single { it.id == "chat-b" }
                .projection
                ?.lastMessage
        assertEquals("confirmed-2", confirmedRow?.messageIdHex)
        assertEquals(DELIVERED, confirmedRow?.deliveryState)
    }

    @Test
    fun authoritativeEchoForFailedFallbackDoesNotHideTheNewerPendingSend() {
        val controller = controllerWithRows(row("chat-a", "Alpha", 10uL), row("chat-b", "Zulu", 10uL))
        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-1", "pending 1", 20uL))
        controller.failOptimisticSentPreview("chat-b", "temp-1")
        controller.applyOptimisticSentPreview("chat-b", preview("temp-2", "pending 2", 30uL))
        applySubscriptionChatListRow(
            controller,
            row("chat-b", "Zulu", 20uL).withLast("echoed-1", "pending 1", NOT_APPLICABLE),
            ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE,
        )
        controller.setChatListVisible(true)
        val pendingRow =
            controller.items
                .single { it.id == "chat-b" }
                .projection
                ?.lastMessage
        assertEquals("temp-2", pendingRow?.messageIdHex)
        assertEquals(PENDING, pendingRow?.deliveryState)
    }

    @Test
    fun retryReappliesThePendingPreviewInPlace() {
        val controller = controllerWithRows(row("chat-a", "Alpha", 30uL), row("chat-b", "Zulu", 10uL))
        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-b", "pending B", 20uL))
        controller.failOptimisticSentPreview("chat-b", "temp-b")
        // A manual retry flips FAILED back to PENDING with a fresh timestamp and re-bumps the row.
        controller.applyOptimisticSentPreview("chat-b", preview("temp-b", "pending B", 40uL))
        controller.setChatListVisible(true)
        val retriedRow = controller.items.first()
        assertEquals("chat-b", retriedRow.id)
        assertEquals(PENDING, retriedRow.projection?.lastMessage?.deliveryState)
    }

    @Test
    fun replacementSnapshotKeepsAConfirmedSendAndItsFreshRowFields() {
        val controller = controllerWithRows(row("chat-a", "Alpha", 30uL), row("chat-b", "Zulu", 10uL))
        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-b", "pending B", 40uL))
        controller.commitOptimisticSentPreview("chat-b", "temp-b", "confirmed-b")
        // The echo retires the committed entry; the confirmed send now lives in the baseline row.
        controller.applyChatListRow(row("chat-b", "Zulu", 40uL).withLast("confirmed-b", "pending B", NOT_APPLICABLE))
        // A pre-send reconnect snapshot keeps the confirmed send's position but takes the newer unread count.
        replaceRows(
            controller,
            listOf(row("chat-a", "Alpha", 30uL), row("chat-b", "Zulu", 10uL).copy(unreadCount = 3uL, hasUnread = true)),
        )
        controller.setChatListVisible(true)
        val confirmedRow = controller.items.first()
        assertEquals("chat-b", confirmedRow.id)
        assertEquals("confirmed-b", confirmedRow.projection?.lastMessage?.messageIdHex)
        assertEquals(3uL, confirmedRow.projection?.unreadCount)
        assertEquals(true, confirmedRow.projection?.hasUnread)
    }

    @Test
    fun authoritativeEchoAfterAFailedSendStillFoldsInsteadOfParking() {
        val controller = controllerWithRows(row("chat-a", "Alpha", 30uL), row("chat-b", "Zulu", 10uL))
        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-b", "pending B", 20uL))
        controller.failOptimisticSentPreview("chat-b", "temp-b")
        // A publish can fail locally after the relays accepted it, so the echo
        // arrives for a message the row shows as failed. Its content matches
        // the failed entry, but a failed send never reports a confirmed id, so
        // nothing would ever drain a park — the row would stay stranded on the
        // failed preview and every later update for it would be discarded
        // wholesale. The echo must fold instead.
        applySubscriptionChatListRow(
            controller,
            row("chat-b", "Zulu", 20uL).withLast("echoed-b", "pending B", NOT_APPLICABLE),
            ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE,
        )
        controller.setChatListVisible(true)
        val echoedRow = controller.items.single { it.id == "chat-b" }
        assertEquals("echoed-b", echoedRow.projection?.lastMessage?.messageIdHex)
        assertEquals(NOT_APPLICABLE, echoedRow.projection?.lastMessage?.deliveryState)
    }

    @Test
    fun staleLowerActivitySortAtIsNotRestoredByLateRollback() {
        val controller = controllerWithRows(row("chat-a", "Alpha", 20uL), row("chat-b", "Zulu", 10uL))
        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-b", "pending B", 20uL))
        controller.applyChatListRow(row("chat-b", "Zulu", 10uL).copy(activitySortAt = 30uL, updatedAt = 30uL))
        controller.applyChatListRow(row("chat-b", "Zulu", 10uL))
        controller.rollbackOptimisticSentPreview("chat-b", "temp-b")
        controller.setChatListVisible(true)
        assertEquals(listOf("chat-b", "chat-a"), controller.items.map { it.id })
        assertEquals("message-chat-b", controller.firstPreview()?.messageIdHex)
        assertEquals(
            30uL,
            controller.items
                .first()
                .projection
                ?.activitySortAt,
        )
    }

    @Test
    fun retiredFirstSuccessStillOwnsItsLateEcho() {
        val controller = controllerWithRows(row("chat-b", "Zulu", 10uL))
        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-1", "pending 1", 20uL))
        controller.applyOptimisticSentPreview("chat-b", preview("temp-2", "pending 2", 20uL))
        controller.commitOptimisticSentPreview("chat-b", "temp-1", "confirmed-1")
        controller.commitOptimisticSentPreview("chat-b", "temp-2", "confirmed-2")
        replaceRows(
            controller,
            listOf(row("chat-b", "Zulu", 20uL).withLast("confirmed-2", "pending 2", NOT_APPLICABLE)),
        )
        controller.applyChatListRow(row("chat-b", "Zulu", 20uL).withLast("confirmed-1", "pending 1", NOT_APPLICABLE))
        controller.setChatListVisible(true)
        assertEquals("confirmed-2", controller.singlePreview()?.messageIdHex)
    }

    @Test
    fun outOfOrderSuccessCallbacksKeepOnlyTheNewestCommittedPreview() {
        val controller = controllerWithRows(row("chat-b", "Zulu", 10uL))
        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-1", "pending 1", 20uL))
        controller.applyOptimisticSentPreview("chat-b", preview("temp-2", "pending 2", 20uL))
        controller.commitOptimisticSentPreview("chat-b", "temp-2", "confirmed-2")
        controller.commitOptimisticSentPreview("chat-b", "temp-1", "confirmed-1")
        controller.setChatListVisible(true)
        assertEquals("confirmed-2", controller.singlePreview()?.messageIdHex)
    }

    @Test
    fun coalescedNewestEchoRetiresSupersededCommittedPreviews() {
        val controller = controllerWithRows(row("chat-b", "Zulu", 10uL))
        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-1", "pending 1", 20uL))
        controller.applyOptimisticSentPreview("chat-b", preview("temp-2", "pending 2", 20uL))
        controller.commitOptimisticSentPreview("chat-b", "temp-1", "confirmed-1")
        controller.commitOptimisticSentPreview("chat-b", "temp-2", "confirmed-2")
        replaceRows(
            controller,
            listOf(row("chat-b", "Zulu", 20uL).withLast("confirmed-2", "pending 2", NOT_APPLICABLE)),
        )
        controller.setChatListVisible(true)
        assertEquals("confirmed-2", controller.singlePreview()?.messageIdHex)
    }

    @Test
    fun secondRapidFailureFallsBackToTheCommittedFirstPreview() {
        val controller = controllerWithRows(row("chat-a", "Alpha", 20uL), row("chat-b", "Zulu", 20uL))
        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-1", "pending 1", 20uL))
        controller.applyOptimisticSentPreview("chat-b", preview("temp-2", "pending 2", 20uL))
        controller.commitOptimisticSentPreview("chat-b", "temp-1", "confirmed-1")
        controller.rollbackOptimisticSentPreview("chat-b", "temp-2")
        controller.setChatListVisible(true)
        assertEquals(listOf("chat-b", "chat-a"), controller.items.map { it.id })
        val committed = controller.firstPreview()
        assertEquals("confirmed-1", committed?.messageIdHex)
        assertEquals(DELIVERED, committed?.deliveryState)
    }

    @Test
    fun twoRapidSameSecondFailuresDoNotResurrectTheFirstPreview() {
        val controller = controllerWithRows(row("chat-a", "Alpha", 20uL), row("chat-b", "Zulu", 20uL))
        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-1", "pending 1", 20uL))
        controller.applyOptimisticSentPreview("chat-b", preview("temp-2", "pending 2", 20uL))
        controller.rollbackOptimisticSentPreview("chat-b", "temp-1")
        controller.rollbackOptimisticSentPreview("chat-b", "temp-2")
        controller.setChatListVisible(true)
        assertEquals(listOf("chat-a", "chat-b"), controller.items.map { it.id })
        assertEquals("message-chat-b", controller.lastPreview()?.messageIdHex)
    }

    @Test
    fun failedSendRollsPreviewAndSameSecondOrderBackTogether() {
        val controller = controllerWithRows(row("chat-a", "Alpha", 20uL), row("chat-b", "Zulu", 20uL))
        assertEquals(listOf("chat-a", "chat-b"), controller.items.map { it.id })
        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-b", "pending B", 20uL))
        controller.setChatListVisible(true)
        assertEquals(listOf("chat-b", "chat-a"), controller.items.map { it.id })
        controller.setChatListVisible(false)
        controller.rollbackOptimisticSentPreview("chat-b", "temp-b")
        controller.setChatListVisible(true)
        assertEquals(listOf("chat-a", "chat-b"), controller.items.map { it.id })
        assertEquals("message-chat-b", controller.lastPreview()?.messageIdHex)
    }

    @Test
    fun failedRowRemovalRestoresThePreSendPreviewAndOrder() {
        val controller = controllerWithRows(row("chat-a", "Alpha", 20uL), row("chat-b", "Zulu", 10uL))
        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-b", "pending B", 20uL))
        val snapshot = requireNotNull(controller.removeChatRowOptimistically("chat-b"))
        controller.restoreRemovedChatRow(snapshot)
        controller.setChatListVisible(true)
        assertEquals(listOf("chat-b", "chat-a"), controller.items.map { it.id })
        assertEquals("temp-b", controller.firstPreview()?.messageIdHex)
        controller.setChatListVisible(false)
        controller.rollbackOptimisticSentPreview("chat-b", "temp-b")
        controller.setChatListVisible(true)
        assertEquals(listOf("chat-a", "chat-b"), controller.items.map { it.id })
        assertEquals("message-chat-b", controller.lastPreview()?.messageIdHex)
    }
}
