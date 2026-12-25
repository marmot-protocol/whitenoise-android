package dev.ipf.whitenoise.android.notifications

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The presenter posts a chat's first card at once and keeps pacing every write Android could shed as an update. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NotificationFirstCardPacingTest : LocalNotificationPresenterConversationHarness() {
    private var now = 0L
    private val waits = mutableListOf<Long>()
    private val pacer =
        NotificationPostPacer(
            nowMillis = { now },
            sleep = {
                waits += it
                now += it
            },
        )

    /** Gives the presenter a pacer on a fake clock that only its own waits advance. */
    @Before
    override fun setUp() {
        super.setUp()
        presenter = LocalNotificationPresenter(context = context, postPacer = pacer, groupReconciliation = {})
    }

    /** Ten chats get their first cards with no wait; a second message in one of them is an update and waits. */
    @Test
    fun tenChatsPostWithoutWaitingAndAnUpdateIsPaced() =
        runBlocking {
            repeat(10) { chat -> assertTrue(showMessage(chat, "first")) }

            assertEquals(emptyList<Long>(), waits)
            assertEquals(10, manager.activeNotifications.size)

            assertTrue(showMessage(chat = 0, message = "second"))

            assertEquals(listOf(5 * NotificationPostPacer.REFILL_INTERVAL_MILLIS), waits)
            assertEquals(10, manager.activeNotifications.size)
        }

    /** Android 16 can still count a swiped-away card as posted, so the chat's next card keeps its wait. */
    @Test
    fun aCardTheUserSwipedAwayStaysPaced() =
        runBlocking {
            repeat(10) { chat -> assertTrue(showMessage(chat, "first")) }
            manager.cancelAll()

            assertTrue(showMessage(chat = 0, message = "second"))

            assertEquals(1, waits.size)
        }

    /** Without a readable tray the card may already exist, so the write waits like an update. */
    @Test
    fun anUnreadableTrayStaysPaced() =
        runBlocking {
            val unreadable =
                LocalNotificationPresenter(
                    context = context,
                    postPacer = pacer,
                    groupReconciliation = {},
                    activeNotificationsProvider = { error("tray unavailable") },
                )
            repeat(NotificationPostPacer.BURST_CAPACITY) { pacer.recordUnpaced() }

            unreadable.publisher.takePostSlot(pacer, "chat", 0)

            assertEquals(listOf(NotificationPostPacer.REFILL_INTERVAL_MILLIS), waits)
        }

    /** Posts one message for a numbered chat. */
    private suspend fun showMessage(
        chat: Int,
        message: String,
    ): Boolean =
        presenter.show(
            alertBudgetUpdate("$message-$chat", timestampMs = System.currentTimeMillis(), groupIdHex = "group-$chat"),
            shortNpub = { it },
        )
}
