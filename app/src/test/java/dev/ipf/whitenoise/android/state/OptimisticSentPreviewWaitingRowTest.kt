package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatListMessageDeliveryStateFfi.FAILED
import dev.ipf.marmotkit.ChatListMessageDeliveryStateFfi.PENDING
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ChatListUpdateTriggerFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.state.OptimisticSentPreviewFixtures.applySubscriptionChatListRow
import dev.ipf.whitenoise.android.state.OptimisticSentPreviewFixtures.controllerWithRows
import dev.ipf.whitenoise.android.state.OptimisticSentPreviewFixtures.preview
import dev.ipf.whitenoise.android.state.OptimisticSentPreviewFixtures.replaceRows
import dev.ipf.whitenoise.android.state.OptimisticSentPreviewFixtures.row
import dev.ipf.whitenoise.android.state.OptimisticSentPreviewFixtures.withLast
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

/**
 * While a message waits to be sent, MarmotKit's row already carries it as pending. The list keeps its own preview and
 * holds that row's message back, but everything else on the row is settled and must show at once: marking the chat
 * unread, reading it, muting it or renaming it cannot wait for the network.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class OptimisticSentPreviewWaitingRowTest {
    @Test
    fun markUnreadShowsWhileTheMessageWaits() {
        val controller = controllerWithAWaitingSend()

        controller.applyChatListActionRow(waitingRow().copy(manuallyMarkedUnread = true, hasUnread = true))

        assertTrue(controller.projection().manuallyMarkedUnread)
        assertTrue(controller.projection().hasUnread)
        assertEquals("temp", controller.projection().lastMessage?.messageIdHex)
    }

    @Test
    fun markUnreadFromTheSubscriptionOrASnapshotShowsWhileTheMessageWaits() {
        val unread = waitingRow().copy(manuallyMarkedUnread = true, hasUnread = true)
        val subscribed = controllerWithAWaitingSend()
        applySubscriptionChatListRow(subscribed, unread, ChatListUpdateTriggerFfi.MANUAL_UNREAD_CHANGED)
        assertTrue(subscribed.projection().manuallyMarkedUnread)

        val refreshed = controllerWithAWaitingSend()
        refreshed.setChatListVisible(false)
        replaceRows(refreshed, listOf(unread))
        refreshed.setChatListVisible(true)
        assertTrue(refreshed.projection().manuallyMarkedUnread)
    }

    @Test
    fun clearingUnreadShowsWhileTheMessageWaits() {
        val controller = controllerWithAWaitingSend(before = { copy(manuallyMarkedUnread = true, hasUnread = true) })

        controller.applyChatListActionRow(waitingRow())

        assertFalse(controller.projection().manuallyMarkedUnread)
        assertFalse(controller.projection().hasUnread)
    }

    @Test
    fun aFailedSendKeepsTheUnreadMarkAndADiscardRestoresTheEarlierMessage() {
        val controller = controllerWithAWaitingSend()
        controller.applyChatListActionRow(waitingRow().copy(manuallyMarkedUnread = true, hasUnread = true))

        controller.failOptimisticSentPreview(CHAT, "temp")
        assertEquals(FAILED, controller.projection().lastMessage?.deliveryState)
        assertTrue(controller.projection().manuallyMarkedUnread)

        controller.rollbackOptimisticSentPreview(CHAT, "temp")
        assertEquals("message-$CHAT", controller.projection().lastMessage?.messageIdHex)
        assertEquals(10uL, controller.projection().activitySortAt)
        assertTrue(controller.projection().manuallyMarkedUnread)
    }

    @Test
    fun aConfirmedSendKeepsTheUnreadMark() {
        val controller = controllerWithAWaitingSend()
        controller.applyChatListActionRow(waitingRow().copy(manuallyMarkedUnread = true, hasUnread = true))

        controller.commitOptimisticSentPreview(CHAT, "temp", "native")

        assertEquals("native", controller.projection().lastMessage?.messageIdHex)
        assertTrue(controller.projection().manuallyMarkedUnread)
    }

    /** With two waiting sends, confirming the first keeps a newer unread mark even if the second later fails. */
    @Test
    fun confirmingAnOlderWaitingMessageKeepsANewerUnreadMark() {
        val controller = controllerWithAWaitingSend()
        controller.applyChatListActionRow(waitingRow())
        controller.applyOptimisticSentPreview(CHAT, preview("temp-2", "second", 30uL))
        val secondWaiting =
            row(CHAT, "Beta", 30uL)
                .withLast("native-2", "second", PENDING)
                .copy(manuallyMarkedUnread = true, hasUnread = true)
        controller.applyChatListActionRow(secondWaiting)

        controller.commitOptimisticSentPreview(CHAT, "temp", "native")
        assertTrue(controller.projection().manuallyMarkedUnread)
        assertTrue(controller.projection().hasUnread)

        controller.failOptimisticSentPreview(CHAT, "temp-2")
        assertTrue(controller.projection().manuallyMarkedUnread)
        controller.rollbackOptimisticSentPreview(CHAT, "temp-2")
        assertTrue(controller.projection().manuallyMarkedUnread)
    }

    /** Mark as read targets the native chat tail rather than the temporary waiting-send UUID, or clears the flag. */
    @Test
    fun markAllReadTargetsTheNativeMessageWhileASendWaits() =
        runBlocking {
            val readTargets = mutableListOf<String>()
            val manualClears = mutableListOf<Boolean>()
            val cleared = waitingRow()
            val withNativeTail =
                controllerWithFakeMarmot(
                    initialRow = row(CHAT, "Beta", 10uL).copy(manuallyMarkedUnread = true, hasUnread = true),
                    onMarkRead = {
                        readTargets += it
                        cleared
                    },
                    onSetManualUnread = {
                        manualClears += it
                        cleared
                    },
                )
            withNativeTail.applyOptimisticSentPreview(CHAT, preview("temp", "hello", 20uL))

            assertTrue(withNativeTail.markAllRead(withNativeTail.items.single()))
            assertEquals(listOf("message-$CHAT"), readTargets)
            assertEquals(emptyList<Boolean>(), manualClears)
            assertFalse(withNativeTail.projection().manuallyMarkedUnread)
            assertEquals("temp", withNativeTail.projection().lastMessage?.messageIdHex)

            readTargets.clear()
            manualClears.clear()
            val withoutNativeTail =
                controllerWithFakeMarmot(
                    initialRow =
                        row(CHAT, "Beta", 10uL).copy(
                            lastMessage = null,
                            manuallyMarkedUnread = true,
                            hasUnread = true,
                        ),
                    onMarkRead = {
                        readTargets += it
                        cleared
                    },
                    onSetManualUnread = {
                        manualClears += it
                        cleared
                    },
                )
            withoutNativeTail.applyOptimisticSentPreview(CHAT, preview("temp", "hello", 20uL))

            assertTrue(withoutNativeTail.markAllRead(withoutNativeTail.items.single()))
            assertEquals(emptyList<String>(), readTargets)
            assertEquals(listOf(false), manualClears)
            assertFalse(withoutNativeTail.projection().manuallyMarkedUnread)
            assertEquals("temp", withoutNativeTail.projection().lastMessage?.messageIdHex)
        }

    /** Once MDK folds a waiting row with unread messages past the baseline, Mark as read targets that native tail. */
    @Test
    fun markAllReadTargetsTheFoldedNativeWaitingTailIncludingEmptyBaseline() =
        runBlocking {
            val readTargets = mutableListOf<String>()
            val manualClears = mutableListOf<Boolean>()
            val cleared = waitingRow()
            val foldedWithUnread =
                waitingRow().copy(hasUnread = true, unreadCount = 2uL, manuallyMarkedUnread = false)

            val withBaseline =
                controllerWithFakeMarmot(
                    initialRow = row(CHAT, "Beta", 10uL),
                    onMarkRead = {
                        readTargets += it
                        cleared
                    },
                    onSetManualUnread = {
                        manualClears += it
                        cleared
                    },
                )
            withBaseline.applyOptimisticSentPreview(CHAT, preview("temp", "hello", 20uL))
            withBaseline.setChatListVisible(false)
            replaceRows(withBaseline, listOf(foldedWithUnread))
            withBaseline.setChatListVisible(true)

            assertTrue(withBaseline.markAllRead(withBaseline.items.single()))
            assertEquals(listOf("native"), readTargets)
            assertEquals(emptyList<Boolean>(), manualClears)

            readTargets.clear()
            manualClears.clear()
            val emptyBaseline =
                controllerWithFakeMarmot(
                    initialRow = row(CHAT, "Beta", 10uL).copy(lastMessage = null),
                    onMarkRead = {
                        readTargets += it
                        cleared
                    },
                    onSetManualUnread = {
                        manualClears += it
                        cleared
                    },
                )
            emptyBaseline.applyOptimisticSentPreview(CHAT, preview("temp", "hello", 20uL))
            emptyBaseline.setChatListVisible(false)
            replaceRows(emptyBaseline, listOf(foldedWithUnread))
            emptyBaseline.setChatListVisible(true)

            assertTrue(emptyBaseline.markAllRead(emptyBaseline.items.single()))
            assertEquals(listOf("native"), readTargets)
            assertEquals(emptyList<Boolean>(), manualClears)
        }

    /** Builds a controller backed by a fake native runtime that records read-action calls. */
    private fun controllerWithFakeMarmot(
        initialRow: ChatListRowFfi,
        onMarkRead: (String) -> ChatListRowFfi,
        onSetManualUnread: (Boolean) -> ChatListRowFfi,
    ): ChatsController {
        val marmot =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { proxy, method, args ->
                when (method.name) {
                    "markTimelineMessageRead" -> onMarkRead(args!![2] as String)
                    "setChatManuallyUnread" -> onSetManualUnread(args!![2] as Boolean)
                    "toString" -> "OptimisticSentPreviewWaitingRowFake"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    else -> throw UnsupportedOperationException("Unexpected Marmot call: ${method.name}")
                }
            } as MarmotInterface
        val app =
            WhiteNoiseAppState(
                context = RuntimeEnvironment.getApplication(),
                draftStore = DraftStore(StateBMemoryDrafts()),
                accountIdHexResolver = { null },
                accounts =
                    listOf(
                        stateBAccount(
                            OptimisticSentPreviewFixtures.ACCOUNT_REF,
                            OptimisticSentPreviewFixtures.ACCOUNT_ID,
                        ),
                    ),
                activeAccountRef = OptimisticSentPreviewFixtures.ACCOUNT_REF,
                initialMarmotRuntime = AppMarmotRuntime(rootPath = "test", marmot = marmot),
            )
        return controllerWithRows(app, initialRow).apply {
            boundAccountRef = OptimisticSentPreviewFixtures.ACCOUNT_REF
        }
    }

    /** A visible one-chat list whose newest message is still waiting to be sent. */
    private fun controllerWithAWaitingSend(before: ChatListRowFfi.() -> ChatListRowFfi = { this }): ChatsController =
        controllerWithRows(row(CHAT, "Beta", 10uL).before()).apply {
            applyOptimisticSentPreview(CHAT, preview("temp", "hello", 20uL))
        }

    /** MarmotKit's row for the same chat: it already holds the waiting message, under its own id. */
    private fun waitingRow(): ChatListRowFfi = row(CHAT, "Beta", 20uL).withLast("native", "hello", PENDING)

    /** The row the list shows, whatever the visible frame has recomposed. */
    private fun ChatsController.projection(): ChatListRowFfi {
        val rows = OptimisticSentPreviewFixtures.backingRows(this)
        return rows.getValue(CHAT)
    }

    private companion object {
        const val CHAT = "chat-b"
    }
}
