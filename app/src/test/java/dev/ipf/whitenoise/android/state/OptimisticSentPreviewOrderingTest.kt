package dev.ipf.whitenoise.android.state

import android.os.Looper
import dev.ipf.marmotkit.ChatListMessageDeliveryStateFfi
import dev.ipf.marmotkit.ChatListUpdateTriggerFfi
import dev.ipf.whitenoise.android.state.OptimisticSentPreviewFixtures.ACCOUNT_REF
import dev.ipf.whitenoise.android.state.OptimisticSentPreviewFixtures.appState
import dev.ipf.whitenoise.android.state.OptimisticSentPreviewFixtures.applySubscriptionChatListRow
import dev.ipf.whitenoise.android.state.OptimisticSentPreviewFixtures.controllerWithRows
import dev.ipf.whitenoise.android.state.OptimisticSentPreviewFixtures.preview
import dev.ipf.whitenoise.android.state.OptimisticSentPreviewFixtures.replaceRows
import dev.ipf.whitenoise.android.state.OptimisticSentPreviewFixtures.row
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
        assertEquals(ChatListMessageDeliveryStateFfi.PENDING, optimistic?.lastMessage?.deliveryState)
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
        assertEquals(
            ChatListMessageDeliveryStateFfi.PENDING,
            controller.items
                .first()
                .projection
                ?.lastMessage
                ?.deliveryState,
        )

        applySubscriptionChatListRow(
            controller,
            row("chat-b", "Zulu", 20uL).copy(
                lastMessage =
                    preview(
                        "confirmed-b",
                        "pending B",
                        20uL,
                        ChatListMessageDeliveryStateFfi.DELIVERED,
                    ),
            ),
            ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE,
        )
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))

        val delivered =
            controller.items
                .first()
                .projection
                ?.lastMessage
        assertEquals("confirmed-b", delivered?.messageIdHex)
        assertEquals(ChatListMessageDeliveryStateFfi.DELIVERED, delivered?.deliveryState)
    }

    /** A shape-only delivered row cannot settle a pending send without its canonical accepted ID. */
    @Test
    fun deliveredProjectionWithoutAcceptedPendingIdentityRemainsProvisional() {
        val controller = controllerWithRows(row("chat-b", "Zulu", 10uL))

        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-b", "same text", 20uL))
        applySubscriptionChatListRow(
            controller,
            row("chat-b", "Zulu", 20uL).copy(
                lastMessage =
                    preview(
                        "unrelated-confirmed-b",
                        "same text",
                        20uL,
                        ChatListMessageDeliveryStateFfi.DELIVERED,
                    ),
            ),
            ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE,
        )
        controller.setChatListVisible(true)

        val visible =
            controller.items
                .single()
                .projection
                ?.lastMessage
        assertEquals("temp-b", visible?.messageIdHex)
        assertEquals(ChatListMessageDeliveryStateFfi.PENDING, visible?.deliveryState)
        controller.rollbackOptimisticSentPreview("chat-b", "temp-b")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
        assertEquals(
            "unrelated-confirmed-b",
            controller.items
                .single()
                .projection
                ?.lastMessage
                ?.messageIdHex,
        )
        assertEquals(
            ChatListMessageDeliveryStateFfi.DELIVERED,
            controller.items
                .single()
                .projection
                ?.lastMessage
                ?.deliveryState,
        )
    }

    @Test
    fun authoritativeEchoWhileSendIsPendingStillRollsBackOnFailure() {
        val controller = controllerWithRows(row("chat-a", "Alpha", 20uL), row("chat-b", "Zulu", 10uL))

        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-b", "pending B", 20uL))
        controller.applyChatListRow(
            row("chat-b", "Zulu", 20uL).copy(
                lastMessage =
                    preview(
                        "confirmed-b",
                        "pending B",
                        20uL,
                        ChatListMessageDeliveryStateFfi.NOT_APPLICABLE,
                    ),
            ),
        )
        controller.rollbackOptimisticSentPreview("chat-b", "temp-b")
        controller.setChatListVisible(true)

        assertEquals(listOf("chat-a", "chat-b"), controller.items.map { it.id })
        assertEquals(
            "message-chat-b",
            controller.items
                .last()
                .projection
                ?.lastMessage
                ?.messageIdHex,
        )
    }

    @Test
    fun deletingAnInterveningNewerMessageRestoresThePendingPreview() {
        val controller = controllerWithRows(row("chat-a", "Alpha", 20uL), row("chat-b", "Zulu", 10uL))

        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-b", "last chat-b", 10uL))
        applySubscriptionChatListRow(
            controller,
            row("chat-b", "Zulu", 30uL).copy(
                lastMessage =
                    preview(
                        "incoming-b",
                        "newer B",
                        30uL,
                        ChatListMessageDeliveryStateFfi.NOT_APPLICABLE,
                    ),
            ),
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
        assertEquals(ChatListMessageDeliveryStateFfi.PENDING, visiblePreview?.deliveryState)
    }

    @Test
    fun authoritativeEchoWhileSendIsPendingReconcilesAfterSuccess() {
        val controller = controllerWithRows(row("chat-a", "Alpha", 20uL), row("chat-b", "Zulu", 10uL))

        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-b", "pending B", 20uL))
        controller.applyChatListRow(
            row("chat-b", "Zulu", 20uL).copy(
                lastMessage =
                    preview(
                        "confirmed-b",
                        "pending B",
                        20uL,
                        ChatListMessageDeliveryStateFfi.NOT_APPLICABLE,
                    ),
            ),
        )
        controller.commitOptimisticSentPreview("chat-b", "temp-b", "confirmed-b")
        controller.setChatListVisible(true)

        assertEquals(listOf("chat-b", "chat-a"), controller.items.map { it.id })
        assertEquals(
            "confirmed-b",
            controller.items
                .first()
                .projection
                ?.lastMessage
                ?.messageIdHex,
        )
        assertEquals(
            ChatListMessageDeliveryStateFfi.NOT_APPLICABLE,
            controller.items
                .first()
                .projection
                ?.lastMessage
                ?.deliveryState,
        )
    }

    @Test
    fun lateEchoCannotMoveTheSameChatBehindANewerAuthoritativeMessage() {
        val controller = controllerWithRows(row("chat-b", "Zulu", 10uL))

        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-b", "pending B", 20uL))
        controller.applyChatListRow(
            row("chat-b", "Zulu", 20uL).copy(
                lastMessage =
                    preview(
                        "z-newer-b",
                        "newer B",
                        20uL,
                        ChatListMessageDeliveryStateFfi.NOT_APPLICABLE,
                    ),
            ),
        )
        controller.applyChatListRow(
            row("chat-b", "Zulu", 20uL).copy(
                lastMessage =
                    preview(
                        "zz-echo-b",
                        "pending B",
                        20uL,
                        ChatListMessageDeliveryStateFfi.NOT_APPLICABLE,
                    ),
            ),
        )
        controller.setChatListVisible(true)

        assertEquals(
            "z-newer-b",
            controller.items
                .single()
                .projection
                ?.lastMessage
                ?.messageIdHex,
        )
        assertEquals(
            "newer B",
            controller.items
                .single()
                .projection
                ?.lastMessage
                ?.plaintext,
        )
    }

    @Test
    fun lateAcceptedPendingSettlementCannotRestoreOverNewerUnreadActivity() {
        val controller = controllerWithRows(row("chat-b", "Zulu", 10uL))

        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-b", "pending B", 20uL))
        applySubscriptionChatListRow(
            controller,
            row("chat-b", "Zulu", 20uL).copy(
                lastMessage =
                    preview(
                        "confirmed-b",
                        "pending B",
                        20uL,
                        ChatListMessageDeliveryStateFfi.NOT_APPLICABLE,
                    ),
            ),
            ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE,
        )
        applySubscriptionChatListRow(
            controller,
            row("chat-b", "Zulu", 30uL).copy(
                lastMessage =
                    preview(
                        "incoming-b",
                        "newer unread B",
                        30uL,
                        ChatListMessageDeliveryStateFfi.NOT_APPLICABLE,
                    ),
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
        controller.applyChatListRow(
            row("chat-a", "Alpha", 20uL).copy(
                lastMessage =
                    preview(
                        "z-incoming-a",
                        "incoming A",
                        20uL,
                        ChatListMessageDeliveryStateFfi.NOT_APPLICABLE,
                    ),
            ),
        )
        controller.setChatListVisible(true)

        assertEquals(listOf("chat-a", "chat-b"), controller.items.map { it.id })
        assertEquals(
            "z-incoming-a",
            controller.items
                .first()
                .projection
                ?.lastMessage
                ?.messageIdHex,
        )
    }

    @Test
    fun earlierEchoCannotReplaceANewerRapidPreviewOrJumpAhead() {
        val controller = controllerWithRows(row("chat-a", "Alpha", 10uL), row("chat-b", "Zulu", 10uL))

        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-1", "pending 1", 20uL))
        controller.applyOptimisticSentPreview("chat-b", preview("temp-2", "pending 2", 20uL))
        controller.applyChatListRow(
            row("chat-a", "Alpha", 20uL).copy(
                lastMessage =
                    preview(
                        "z-incoming-a",
                        "incoming A",
                        20uL,
                        ChatListMessageDeliveryStateFfi.NOT_APPLICABLE,
                    ),
            ),
        )
        controller.applyChatListRow(
            row("chat-b", "Zulu", 20uL).copy(
                lastMessage =
                    preview(
                        "z-authoritative-1",
                        "pending 1",
                        20uL,
                        ChatListMessageDeliveryStateFfi.NOT_APPLICABLE,
                    ),
            ),
        )
        controller.setChatListVisible(true)

        assertEquals(listOf("chat-a", "chat-b"), controller.items.map { it.id })
        assertEquals(
            "temp-2",
            controller.items
                .last()
                .projection
                ?.lastMessage
                ?.messageIdHex,
        )
    }

    @Test
    fun identicalRapidSendEchoIsReassignedWhenItPrecedesCommitCallbacks() {
        val controller = controllerWithRows(row("chat-b", "Zulu", 10uL))

        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-1", "same text", 20uL))
        controller.applyOptimisticSentPreview("chat-b", preview("temp-2", "same text", 20uL))
        controller.applyChatListRow(
            row("chat-b", "Zulu", 20uL).copy(
                lastMessage =
                    preview(
                        "confirmed-2",
                        "same text",
                        20uL,
                        ChatListMessageDeliveryStateFfi.NOT_APPLICABLE,
                    ),
            ),
        )
        controller.commitOptimisticSentPreview("chat-b", "temp-1", "confirmed-1")
        controller.commitOptimisticSentPreview("chat-b", "temp-2", "confirmed-2")
        controller.applyChatListRow(
            row("chat-b", "Zulu", 20uL).copy(
                lastMessage =
                    preview(
                        "confirmed-1",
                        "same text",
                        20uL,
                        ChatListMessageDeliveryStateFfi.NOT_APPLICABLE,
                    ),
            ),
        )
        controller.setChatListVisible(true)

        assertEquals(
            "confirmed-2",
            controller.items
                .single()
                .projection
                ?.lastMessage
                ?.messageIdHex,
        )
    }

    @Test
    fun replacementSnapshotGivesANewSameSecondRowFreshOrder() {
        val controller = controllerWithRows(row("chat-b", "Zulu", 10uL))

        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-b", "pending B", 20uL))
        replaceRows(
            controller,
            listOf(
                row("chat-b", "Zulu", 20uL).copy(
                    lastMessage =
                        preview(
                            "z-authoritative-b",
                            "pending B",
                            20uL,
                            ChatListMessageDeliveryStateFfi.NOT_APPLICABLE,
                        ),
                ),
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
                row("chat-a", "Alpha", 20uL).copy(
                    lastMessage =
                        preview(
                            "z-incoming-a",
                            "incoming A",
                            20uL,
                            ChatListMessageDeliveryStateFfi.NOT_APPLICABLE,
                        ),
                ),
                row("chat-b", "Zulu", 20uL).copy(
                    lastMessage =
                        preview(
                            "z-authoritative-b",
                            "pending B",
                            20uL,
                            ChatListMessageDeliveryStateFfi.NOT_APPLICABLE,
                        ),
                ),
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
        controller.applyChatListRow(
            row("chat-a", "Alpha", 20uL).copy(
                lastMessage =
                    preview(
                        "z-incoming-a",
                        "incoming A",
                        20uL,
                        ChatListMessageDeliveryStateFfi.NOT_APPLICABLE,
                    ),
            ),
        )
        controller.setChatListVisible(true)
        assertEquals(listOf("chat-a", "chat-b"), controller.items.map { it.id })

        controller.setChatListVisible(false)
        controller.applyChatListRow(
            row("chat-b", "Zulu", 20uL).copy(
                lastMessage =
                    preview(
                        "z-authoritative-b",
                        "pending B",
                        20uL,
                        ChatListMessageDeliveryStateFfi.NOT_APPLICABLE,
                    ),
            ),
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
        val authoritativeRow =
            row("chat-b", "Zulu", 20uL).copy(
                lastMessage =
                    preview(
                        "z-authoritative-b",
                        "pending B",
                        20uL,
                        ChatListMessageDeliveryStateFfi.NOT_APPLICABLE,
                    ),
            )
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

        // The conversation shows a failed bubble — the row agrees instead of
        // silently reverting to the prior last message. This holds
        // until genuinely newer activity arrives in the group, which then
        // owns the row's last message as usual.
        val failedRow = controller.items.first()
        assertEquals("chat-b", failedRow.id)
        assertEquals("temp-b", failedRow.projection?.lastMessage?.messageIdHex)
        assertEquals(
            ChatListMessageDeliveryStateFfi.FAILED,
            failedRow.projection?.lastMessage?.deliveryState,
        )

        // Discarding the failed send is genuine abandonment: only then does
        // the row return to the pre-send baseline.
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
        assertEquals(ChatListMessageDeliveryStateFfi.FAILED, failedRow?.deliveryState)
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
        assertEquals(ChatListMessageDeliveryStateFfi.FAILED, failedRow?.deliveryState)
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
        assertEquals(ChatListMessageDeliveryStateFfi.DELIVERED, confirmedRow?.deliveryState)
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
            row("chat-b", "Zulu", 20uL).copy(
                lastMessage =
                    preview(
                        "echoed-1",
                        "pending 1",
                        20uL,
                        ChatListMessageDeliveryStateFfi.NOT_APPLICABLE,
                    ),
            ),
            ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE,
        )
        controller.setChatListVisible(true)

        val pendingRow =
            controller.items
                .single { it.id == "chat-b" }
                .projection
                ?.lastMessage
        assertEquals("temp-2", pendingRow?.messageIdHex)
        assertEquals(ChatListMessageDeliveryStateFfi.PENDING, pendingRow?.deliveryState)
    }

    @Test
    fun retryReappliesThePendingPreviewInPlace() {
        val controller = controllerWithRows(row("chat-a", "Alpha", 30uL), row("chat-b", "Zulu", 10uL))

        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-b", "pending B", 20uL))
        controller.failOptimisticSentPreview("chat-b", "temp-b")
        // A manual retry re-applies the same optimistic id with a fresh
        // timestamp: FAILED flips back to PENDING and the row re-bumps.
        controller.applyOptimisticSentPreview("chat-b", preview("temp-b", "pending B", 40uL))
        controller.setChatListVisible(true)

        val retriedRow = controller.items.first()
        assertEquals("chat-b", retriedRow.id)
        assertEquals(
            ChatListMessageDeliveryStateFfi.PENDING,
            retriedRow.projection?.lastMessage?.deliveryState,
        )
    }

    @Test
    fun replacementSnapshotKeepsAConfirmedSendAndItsFreshRowFields() {
        val controller = controllerWithRows(row("chat-a", "Alpha", 30uL), row("chat-b", "Zulu", 10uL))

        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-b", "pending B", 40uL))
        controller.commitOptimisticSentPreview("chat-b", "temp-b", "confirmed-b")
        // The engine echo lands and retires the committed entry, so from here
        // the confirmed send lives only in the baseline row.
        controller.applyChatListRow(
            row("chat-b", "Zulu", 40uL).copy(
                lastMessage =
                    preview(
                        "confirmed-b",
                        "pending B",
                        40uL,
                        ChatListMessageDeliveryStateFfi.NOT_APPLICABLE,
                    ),
            ),
        )
        // A reconnect replays a coalesced snapshot that predates the send but
        // carries fresh unread state. The row must keep the confirmed send as
        // its last message and position while taking the newer unread count —
        // rewinding loses the send, rejecting the row loses the badge.
        replaceRows(
            controller,
            listOf(
                row("chat-a", "Alpha", 30uL),
                row("chat-b", "Zulu", 10uL).copy(unreadCount = 3uL, hasUnread = true),
            ),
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
            row("chat-b", "Zulu", 20uL).copy(
                lastMessage =
                    preview(
                        "echoed-b",
                        "pending B",
                        20uL,
                        ChatListMessageDeliveryStateFfi.NOT_APPLICABLE,
                    ),
            ),
            ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE,
        )
        controller.setChatListVisible(true)

        val echoedRow = controller.items.single { it.id == "chat-b" }
        assertEquals("echoed-b", echoedRow.projection?.lastMessage?.messageIdHex)
        assertEquals(
            ChatListMessageDeliveryStateFfi.NOT_APPLICABLE,
            echoedRow.projection?.lastMessage?.deliveryState,
        )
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
        assertEquals(
            "message-chat-b",
            controller.items
                .first()
                .projection
                ?.lastMessage
                ?.messageIdHex,
        )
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
            listOf(
                row("chat-b", "Zulu", 20uL).copy(
                    lastMessage =
                        preview(
                            "confirmed-2",
                            "pending 2",
                            20uL,
                            ChatListMessageDeliveryStateFfi.NOT_APPLICABLE,
                        ),
                ),
            ),
        )
        controller.applyChatListRow(
            row("chat-b", "Zulu", 20uL).copy(
                lastMessage =
                    preview(
                        "confirmed-1",
                        "pending 1",
                        20uL,
                        ChatListMessageDeliveryStateFfi.NOT_APPLICABLE,
                    ),
            ),
        )
        controller.setChatListVisible(true)

        assertEquals(
            "confirmed-2",
            controller.items
                .single()
                .projection
                ?.lastMessage
                ?.messageIdHex,
        )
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

        assertEquals(
            "confirmed-2",
            controller.items
                .single()
                .projection
                ?.lastMessage
                ?.messageIdHex,
        )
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
            listOf(
                row("chat-b", "Zulu", 20uL).copy(
                    lastMessage =
                        preview(
                            "confirmed-2",
                            "pending 2",
                            20uL,
                            ChatListMessageDeliveryStateFfi.NOT_APPLICABLE,
                        ),
                ),
            ),
        )

        controller.setChatListVisible(true)
        assertEquals(
            "confirmed-2",
            controller.items
                .single()
                .projection
                ?.lastMessage
                ?.messageIdHex,
        )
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
        val committed =
            controller.items
                .first()
                .projection
                ?.lastMessage
        assertEquals("confirmed-1", committed?.messageIdHex)
        assertEquals(ChatListMessageDeliveryStateFfi.DELIVERED, committed?.deliveryState)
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
        assertEquals(
            "message-chat-b",
            controller.items
                .last()
                .projection
                ?.lastMessage
                ?.messageIdHex,
        )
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
        assertEquals(
            "message-chat-b",
            controller.items
                .last()
                .projection
                ?.lastMessage
                ?.messageIdHex,
        )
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
        assertEquals(
            "temp-b",
            controller.items
                .first()
                .projection
                ?.lastMessage
                ?.messageIdHex,
        )

        controller.setChatListVisible(false)
        controller.rollbackOptimisticSentPreview("chat-b", "temp-b")
        controller.setChatListVisible(true)

        assertEquals(listOf("chat-a", "chat-b"), controller.items.map { it.id })
        assertEquals(
            "message-chat-b",
            controller.items
                .last()
                .projection
                ?.lastMessage
                ?.messageIdHex,
        )
    }
}
