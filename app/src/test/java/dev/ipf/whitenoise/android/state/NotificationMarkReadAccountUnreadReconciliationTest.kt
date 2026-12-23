package dev.ipf.whitenoise.android.state

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.ChatListRowFfi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** A notification mark-read reconciles the secondary account's unread dot through the coalesced refresh path. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NotificationMarkReadAccountUnreadReconciliationTest {
    private val appContext: Context = ApplicationProvider.getApplicationContext()

    @Volatile
    private var backgroundRows: List<ChatListRowFfi> = listOf(unreadRow())

    @Volatile
    private var activeRows: List<ChatListRowFfi> = emptyList()

    @Volatile
    private var backgroundChatListFailure: Throwable? = null

    @Volatile
    private var markReadReturnsRow = true

    /** Runs inside the next background chat-list read, then is cleared, so a test can hold that read open. */
    @Volatile
    private var holdBackgroundChatList: (() -> Unit)? = null

    private val backgroundChatListCalls = AtomicInteger(0)
    private val activeChatListCalls = AtomicInteger(0)

    private fun fixture(emitStartupNotification: Boolean = true) =
        NotificationBootstrapTestFixture(
            context = appContext,
            emitStartupNotification = emitStartupNotification,
            accounts =
                listOf(account(ACTIVE_ACCOUNT, ACTIVE_ACCOUNT_ID), account(BACKGROUND_ACCOUNT, BACKGROUND_ACCOUNT_ID)),
            onChatList = { accountRef ->
                when (accountRef) {
                    BACKGROUND_ACCOUNT -> {
                        backgroundChatListCalls.incrementAndGet()
                        holdBackgroundChatList?.also { holdBackgroundChatList = null }?.invoke()
                        backgroundChatListFailure?.let { throw it }
                        backgroundRows
                    }
                    ACTIVE_ACCOUNT -> {
                        activeChatListCalls.incrementAndGet()
                        activeRows
                    }
                    else -> emptyList()
                }
            },
            onMarkTimelineMessageRead = { readRow().takeIf { markReadReturnsRow } },
        )

    /** A background mark-read converges its unread dot without switching accounts or receiving another event. */
    @Test
    fun backgroundAccountMarkReadClearsItsDotWithoutSwitchOrInboundNotification() =
        runTest {
            withLitBackgroundDot { appState ->
                backgroundRows = listOf(readRow())
                val markedRead =
                    pumpingMainLooper {
                        appState.markNotificationMessageRead(BACKGROUND_ACCOUNT, GROUP_ID, MESSAGE_ID)
                    }
                assertTrue(markedRead)
                assertEquals("no account switch may be required", ACTIVE_ACCOUNT, appState.activeAccountRef)
                awaitCondition("background dot clears from the authoritative refresh") {
                    !appState.accountShowsUnreadDot(BACKGROUND_ACCOUNT)
                }
                assertEquals(0uL, appState.confirmedUnreadCountForAccount(BACKGROUND_ACCOUNT))
            }
        }

    /** A background mark-read publishes the authoritative unread remainder instead of assuming zero. */
    @Test
    fun backgroundAccountMarkReadReflectsRemainingAuthoritativeUnread() =
        runTest {
            withLitBackgroundDot { appState ->
                backgroundRows = listOf(unreadRow(unreadCount = 1uL))
                val markedRead =
                    pumpingMainLooper {
                        appState.markNotificationMessageRead(BACKGROUND_ACCOUNT, GROUP_ID, MESSAGE_ID)
                    }
                assertTrue(markedRead)
                awaitCondition("the post-action count replaces the pre-action value") {
                    appState.confirmedUnreadCountForAccount(BACKGROUND_ACCOUNT) == 1uL
                }
                assertTrue(appState.accountShowsUnreadDot(BACKGROUND_ACCOUNT))
            }
        }

    /** A background-account action cannot clear independently retained manual attention on another account. */
    @Test
    fun markReadOnOneAccountNeverTouchesAnotherAccountsDot() =
        runTest {
            // Keep authoritative rows consistent with the manual-attention assertion, including late refreshes.
            activeRows = listOf(readRow().copy(manuallyMarkedUnread = true))
            withLitBackgroundDot { appState ->
                awaitCondition("active dot reflects its authoritative manual attention") {
                    appState.accountShowsUnreadDot(ACTIVE_ACCOUNT)
                }
                backgroundRows = listOf(readRow())
                pumpingMainLooper {
                    appState.markNotificationMessageRead(BACKGROUND_ACCOUNT, GROUP_ID, MESSAGE_ID)
                }
                awaitCondition("background dot clears") {
                    !appState.accountShowsUnreadDot(BACKGROUND_ACCOUNT)
                }
                assertTrue(
                    "an action on one account must not clear another account's dot",
                    appState.accountShowsUnreadDot(ACTIVE_ACCOUNT),
                )
            }
        }

    /** Failed reconciliation hides a known-stale badge while retaining its evidence for a later refresh. */
    @Test
    fun refreshFailureAfterMarkReadStopsPresentingTheStaleConfirmedCount() =
        runTest {
            withLitBackgroundDot { appState ->
                assertEquals(2uL, appState.confirmedUnreadCountForAccount(BACKGROUND_ACCOUNT))
                backgroundChatListFailure = RuntimeException("refresh unavailable")
                val markedRead =
                    pumpingMainLooper {
                        appState.markNotificationMessageRead(BACKGROUND_ACCOUNT, GROUP_ID, MESSAGE_ID)
                    }
                assertTrue(markedRead)
                // A known-stale value is retained-but-not-presented, so a failed refresh cannot keep a dot lit.
                assertFalse(appState.accountShowsUnreadDot(BACKGROUND_ACCOUNT))
                assertEquals(0uL, appState.confirmedUnreadCountForAccount(BACKGROUND_ACCOUNT))
                assertEquals(
                    "retained evidence must survive for reconciliation",
                    2uL,
                    appState.unreadCountForAccount(BACKGROUND_ACCOUNT),
                )
            }
        }

    /** A missing folded row still schedules authoritative reconciliation without a premature stale transition. */
    @Test
    fun nullMarkReadRowStillReconcilesWithoutDegradingPresentationFirst() =
        runTest {
            withLitBackgroundDot { appState ->
                markReadReturnsRow = false
                backgroundRows = listOf(readRow())
                val refreshesBefore = backgroundChatListCalls.get()
                val markedRead =
                    pumpingMainLooper {
                        appState.markNotificationMessageRead(BACKGROUND_ACCOUNT, GROUP_ID, MESSAGE_ID)
                    }
                assertTrue(markedRead)
                awaitCondition("an authoritative refresh still runs") {
                    backgroundChatListCalls.get() > refreshesBefore
                }
                awaitCondition("the refresh converges the dot") {
                    !appState.accountShowsUnreadDot(BACKGROUND_ACCOUNT)
                }
            }
        }

    /** An active account with a bound controller folds once and does not enqueue a duplicate refresh. */
    @Test
    fun activeAccountMarkReadFoldsTheRowOnceWithoutASecondScheduledRefresh() =
        runTest {
            activeRows = listOf(unreadRow())
            withFixture { fixture ->
                val appState = fixture.appState
                fixture.bootstrapAndRefresh()
                val controller =
                    ChatsController(
                        appState = appState,
                        initialAccountRef = ACTIVE_ACCOUNT,
                        memberSnapshotLoader = { _, _ -> emptyList() },
                    )
                appState.attachChatsController(controller)
                try {
                    controller.applyChatListRow(unreadRow())
                    awaitCondition("the active controller projects the seeded unread row") {
                        controller.items.singleOrNull()?.unreadCount == 2uL
                    }
                    // No subscription writer here; drain the seeded projection before measuring the mark-read fold.
                    pumpingMainLooper { delay(200L) }
                    val refreshesBefore = activeChatListCalls.get()
                    val projectionBefore = controller.forwardTargetsRevision
                    val markedRead =
                        pumpingMainLooper {
                            appState.markNotificationMessageRead(ACTIVE_ACCOUNT, GROUP_ID, MESSAGE_ID)
                        }
                    assertTrue(markedRead)
                    awaitCondition("the returned read row replaces the active unread row") {
                        controller.items.singleOrNull()?.unreadCount == 0uL
                    }
                    // Several drain windows: a second refresh for the folded account would surface here.
                    pumpingMainLooper { delay(200L) }
                    assertEquals(
                        "the returned row produces one controller projection",
                        projectionBefore + 1L,
                        controller.forwardTargetsRevision,
                    )
                    assertEquals(0uL, appState.confirmedUnreadCountForAccount(ACTIVE_ACCOUNT))
                    assertEquals(
                        "a bound-controller fold must not also schedule a per-account refresh",
                        refreshesBefore,
                        activeChatListCalls.get(),
                    )
                } finally {
                    appState.attachChatsController(null)
                    controller.onCleared()
                }
            }
        }

    /** A bulk refresh stops presenting unconfirmed counts first, then drops its stale exact fold. */
    @Test
    fun bulkRefreshPublishesFreshnessFirstAndDropsAnExactFoldFromAStaleList() =
        runTest {
            withLitBackgroundDot { appState ->
                backgroundRows = listOf(readRow())
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                holdBackgroundChatList = {
                    entered.countDown()
                    release.await()
                }
                val listCurrent = AtomicBoolean(true)
                coroutineScope {
                    val refresh =
                        async(Dispatchers.Default) {
                            appState.refreshAccountUnreadCounts(stillCurrent = listCurrent::get)
                        }
                    try {
                        awaitCondition("the exact fold reads the background rows") { entered.count == 0L }
                        // The summary query is unavailable, so its interim pass leaves the count unconfirmed.
                        assertFalse(
                            "interim freshness must land before the exact fold",
                            appState.accountShowsUnreadDot(BACKGROUND_ACCOUNT),
                        )
                        assertEquals(2uL, appState.unreadCountForAccount(BACKGROUND_ACCOUNT))
                        listCurrent.set(false)
                    } finally {
                        // A failed assertion must not leave the refresh parked on the held read.
                        release.countDown()
                    }
                    refresh.await()
                }
                assertEquals(
                    "an exact fold from a stale account list must not publish",
                    AccountUnreadFreshness.UNKNOWN,
                    appState.accountUnreadStore.values
                        .getValue(BACKGROUND_ACCOUNT)
                        .freshness,
                )
                assertEquals(2uL, appState.unreadCountForAccount(BACKGROUND_ACCOUNT))
            }
        }

    /** Failed unread reads log a fixed line, without the failure, its text or the account. */
    @Test
    fun failedUnreadReadsLogNoFailureDetailOrAccount() =
        runTest {
            // No startup notification, so every app-state line below comes from the refresh.
            withFixture(emitStartupNotification = false) { fixture ->
                val appState = fixture.appState
                fixture.bootstrapAndRefresh()
                backgroundChatListFailure = RuntimeException("private detail")
                ShadowLog.reset()
                pumpingMainLooper { appState.refreshAccountUnreadCounts() }

                // The refresh logs exactly the two fixed failure lines, with no throwable, so no other line can leak.
                // Attachment cleanup started by the bootstrap runs on its own time and may report here meanwhile.
                val logs =
                    ShadowLog
                        .getLogsForTag("DMAppState")
                        .filterNot { it.msg.startsWith("attachment derivative cleanup deferred: ") }
                assertEquals(
                    listOf("account unread refresh failed", "account unread summary refresh failed"),
                    logs.map { it.msg }.sorted(),
                )
                logs.forEach { assertNull(it.msg, it.throwable) }
            }
        }

    /** Background maintenance pause and resume calls succeed on the shared notification test double. */
    @Test
    fun fixtureRuntimeAcceptsMaintenancePauseAndResume() =
        runTest {
            withFixture(emitStartupNotification = false) { fixture ->
                fixture.bootstrapAndRefresh()
                fixture.marmot.pauseMaintenance(BACKGROUND_ACCOUNT)
                fixture.marmot.resumeMaintenance(BACKGROUND_ACCOUNT)
            }
        }

    /** Closes each fixture even when an assertion or awaited production callback fails. */
    private suspend fun withFixture(
        emitStartupNotification: Boolean = true,
        block: suspend (NotificationBootstrapTestFixture) -> Unit,
    ) {
        fixture(emitStartupNotification).use { fixture ->
            block(fixture)
        }
    }

    private suspend fun withLitBackgroundDot(block: suspend (WhiteNoiseAppState) -> Unit) =
        withFixture { fixture ->
            fixture.bootstrapAndRefresh()
            awaitCondition("background dot lights from its own unread") {
                fixture.appState.accountShowsUnreadDot(BACKGROUND_ACCOUNT)
            }
            block(fixture.appState)
        }

    /** Bootstraps the fixture and runs one explicit account refresh so the seeded chat-list truth is confirmed. */
    private suspend fun NotificationBootstrapTestFixture.bootstrapAndRefresh() {
        bootstrap()
        pumpingMainLooper { appState.refreshAccounts() }
    }

    /** Runs [block] off the main thread while pumping the paused main looper, like the bootstrap driver. */
    private suspend fun <T> pumpingMainLooper(block: suspend () -> T): T =
        coroutineScope {
            val call = async(Dispatchers.Default) { block() }
            try {
                while (!call.isCompleted) {
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1L))
                    delay(1L)
                }
                shadowOf(Looper.getMainLooper()).idle()
                call.await()
            } finally {
                call.cancel()
            }
        }

    private suspend fun awaitCondition(
        description: String,
        condition: () -> Boolean,
    ) {
        withTimeout(10_000L) {
            while (!condition()) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(5L))
                delay(5L)
            }
        }
        assertTrue(description, condition())
    }

    /** Builds a running, locally signing account summary with the given label and id. */
    private fun account(
        label: String,
        accountIdHex: String,
    ) = stateBAccount(label, accountIdHex)

    private fun unreadRow(unreadCount: ULong = 2uL) = chatRow(unreadCount = unreadCount)

    private fun readRow() = chatRow(unreadCount = 0uL)

    /** Builds the test group's chat list row with the given unread count. */
    private fun chatRow(unreadCount: ULong) =
        stateBChatRow().copy(
            groupIdHex = GROUP_ID,
            title = "Chat",
            lastMessage =
                stateBChatPreview().copy(
                    messageIdHex = MESSAGE_ID,
                    sender = "sender",
                    senderDisplayName = "Sender",
                    plaintext = "hello",
                ),
            unreadCount = unreadCount,
            hasUnread = unreadCount > 0uL,
            firstUnreadMessageIdHex = MESSAGE_ID.takeIf { unreadCount > 0uL },
            lastReadMessageIdHex = MESSAGE_ID.takeIf { unreadCount == 0uL },
            lastReadTimelineAt = 100uL.takeIf { unreadCount == 0uL },
            updatedAt = 100uL,
        )

    private companion object {
        const val ACTIVE_ACCOUNT = "account-a"
        const val BACKGROUND_ACCOUNT = "account-b"
        val ACTIVE_ACCOUNT_ID = "aa".repeat(32)
        val BACKGROUND_ACCOUNT_ID = "bb".repeat(32)
        val GROUP_ID = "cd".repeat(32)
        val MESSAGE_ID = "ef".repeat(32)
    }
}
