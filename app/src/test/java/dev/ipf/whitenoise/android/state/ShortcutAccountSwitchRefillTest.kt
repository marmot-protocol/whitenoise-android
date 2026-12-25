package dev.ipf.whitenoise.android.state

import android.app.KeyguardManager
import android.os.Looper
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.whitenoise.android.notifications.NotificationScenario
import dev.ipf.whitenoise.android.state.AccountSwitchPreloadPolicy.INTERACTIVE_LOCAL_ROWS
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Exercises refill through the real unread publisher and App Lock callbacks. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class ShortcutAccountSwitchRefillTest {
    /** A changed unread total alone drops the prepared list and prepares it again with the new count. */
    @Test
    fun changedUnreadTotalEvictsAndRefillsWithoutAProjectionEvent() =
        runBlocking {
            val row = AtomicReference(presentedRow(GROUP_B))
            val reads = AtomicInteger()
            fixture {
                reads.incrementAndGet()
                row.get()
            }.use { fixture ->
                val app = warmShortcut(fixture)
                passTime(READ_GAP_MS)
                val beforeUnreadChange = reads.get()
                row.updateAndGet { it.copy(row = it.row.copy(unreadCount = 3uL)) }
                app.updateAccountUnreadCount(ACCOUNT_B, 3uL)

                assertEquals(0, app.shortcutSwitchWarmCache.sizeForTest())
                awaitMainLooper { app.shortcutSwitchWarmCache.sizeForTest() == 1 }
                assertEquals(ACCOUNT_A, app.activeAccountRef)
                assertEquals(beforeUnreadChange + 1, reads.get())
                assertTrue(
                    fixture.runOnMainLooperPumping {
                        withTimeout(FIXTURE_AWAIT_TIMEOUT_MS) {
                            app.setActiveAccount(ACCOUNT_B, preloadPolicy = INTERACTIVE_LOCAL_ROWS)
                        }
                    },
                )
                val switched = checkNotNull(app.consumeAccountSwitchLocalSnapshot(ACCOUNT_B))
                assertEquals(3uL, switched.rows.single().unreadCount)
                assertEquals(beforeUnreadChange + 1, reads.get())
            }
        }

    /** A read overtaken by an unread publication is discarded and read again after the gap. */
    @Test
    fun sameUnreadTotalDuringAReadRequeuesTheRejectedSnapshot() =
        runBlocking {
            val reads = AtomicInteger()
            val whileReading = AtomicReference<(() -> Unit)?>()
            fixture {
                reads.incrementAndGet()
                whileReading.getAndSet(null)?.invoke()
                presentedRow(GROUP_B)
            }.use { fixture ->
                val app = warmShortcut(fixture) { updateAccountUnreadCount(ACCOUNT_B, 3uL) }
                passTime(READ_GAP_MS)
                val originalRevision = app.accountUnreadStore.revisionFor(ACCOUNT_B)
                val beforeInvalidation = reads.get()
                whileReading.set { app.updateAccountUnreadCount(ACCOUNT_B, 3uL) }
                app.invalidateShortcutWarmCacheForEvent(
                    MarmotEventFfi.GroupStateUpdated(
                        accountIdHex = ACCOUNT_B_ID,
                        accountLabel = ACCOUNT_B,
                        groupIdHex = GROUP_B,
                    ),
                )
                val invalidationVersion = app.shortcutSwitchWarmCache.invalidationVersion(ACCOUNT_B)

                passTime(2 * READ_GAP_MS)
                assertEquals(1, app.shortcutSwitchWarmCache.sizeForTest())
                assertTrue(app.accountUnreadStore.revisionFor(ACCOUNT_B) > originalRevision)
                assertEquals(invalidationVersion, app.shortcutSwitchWarmCache.invalidationVersion(ACCOUNT_B))
                assertEquals(beforeInvalidation + 2, reads.get())
                assertEquals(ACCOUNT_A, app.activeAccountRef)
            }
        }

    @Test
    fun appLockEvictsAndRefusesReadsUntilUnlockRefillsWithoutSwitching() =
        runBlocking {
            val reads = AtomicInteger()
            fixture {
                reads.incrementAndGet()
                presentedRow(GROUP_B)
            }.use { fixture ->
                val app = warmShortcut(fixture)
                val keyguard = RuntimeEnvironment.getApplication().getSystemService(KeyguardManager::class.java)
                shadowOf(keyguard).setIsDeviceSecure(true)
                app.appLock.updateRequired(true)
                awaitMainLooper { app.appLock.screenVisible }
                val beforeLockedChange = reads.get()

                assertEquals(0, app.shortcutSwitchWarmCache.sizeForTest())
                app.updateAccountUnreadCount(ACCOUNT_B, 3uL)
                assertFalse(app.warmShortcutAccountSnapshot(ACCOUNT_B))
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
                assertEquals(beforeLockedChange, reads.get())
                assertEquals(0, app.shortcutSwitchWarmCache.sizeForTest())

                app.appLock.markUnlockSucceeded(dismissRetainedVisibleConversation = false)
                assertFalse(app.appLock.screenVisible)
                awaitMainLooper { app.shortcutSwitchWarmCache.sizeForTest() == 1 }
                assertEquals(beforeLockedChange + 1, reads.get())
                assertEquals(ACCOUNT_A, app.activeAccountRef)
            }
        }

    /** Steady traffic shares reads of the whole list, and the last message is read after the traffic stops. */
    @Test
    fun steadyMessagesShareReadsAndTheLastOneIsPrepared() =
        runBlocking {
            val row = AtomicReference(presentedRow(GROUP_B))
            val reads = AtomicInteger()
            fixture {
                reads.incrementAndGet()
                row.get()
            }.use { fixture ->
                val app = warmShortcut(fixture)
                passTime(READ_GAP_MS)
                val beforeTraffic = reads.get()
                repeat(5) { index ->
                    app.receiveChange(row, unreadCount = (index + 1).toULong())
                    passTime(2_500L)
                }
                passTime(READ_GAP_MS)

                assertEquals("whole-list reads for 5 messages", 2, reads.get() - beforeTraffic)
                assertEquals(1, app.shortcutSwitchWarmCache.sizeForTest())
                assertEquals(5uL, fixture.unreadCountAfterSwitch())
                assertEquals("the switch used the prepared list", beforeTraffic + 2, reads.get())
            }
        }

    /** A single message after a quiet time gets no added delay. */
    @Test
    fun aMessageAfterAQuietTimeIsPreparedAtTheIdleDelay() =
        runBlocking {
            val row = AtomicReference(presentedRow(GROUP_B))
            fixture { row.get() }.use { fixture ->
                val app = warmShortcut(fixture)
                passTime(READ_GAP_MS)

                app.receiveChange(row, unreadCount = 1uL)
                assertEquals(0, app.shortcutSwitchWarmCache.sizeForTest())
                passTime(2_000L)
                assertEquals(1, app.shortcutSwitchWarmCache.sizeForTest())
                assertEquals(1uL, fixture.unreadCountAfterSwitch())
            }
        }

    /** A switch does not wait for the gap and never shows the rows from before the message. */
    @Test
    fun switchingWhileARefillWaitsReadsTheCurrentRows() =
        runBlocking {
            val row = AtomicReference(presentedRow(GROUP_B))
            val reads = AtomicInteger()
            fixture {
                reads.incrementAndGet()
                row.get()
            }.use { fixture ->
                val app = warmShortcut(fixture)
                app.receiveChange(row, unreadCount = 4uL)
                val beforeSwitch = reads.get()

                assertEquals(0, app.shortcutSwitchWarmCache.sizeForTest())
                assertEquals(4uL, fixture.unreadCountAfterSwitch())
                assertTrue(reads.get() > beforeSwitch)
            }
        }

    /** A failed read keeps nothing, so a switch reads normally, and the next message prepares the list again. */
    @Test
    fun aFailedReadLeavesNoPreparedListAndTheNextMessageIsPrepared() =
        runBlocking {
            val row = AtomicReference(presentedRow(GROUP_B))
            val fail = AtomicBoolean()
            fixture {
                check(!fail.get()) { "read failed" }
                row.get()
            }.use { fixture ->
                val app = warmShortcut(fixture)
                passTime(READ_GAP_MS)
                fail.set(true)
                app.receiveChange(row, unreadCount = 1uL)
                passTime(2_000L)
                assertEquals(0, app.shortcutSwitchWarmCache.sizeForTest())

                fail.set(false)
                app.receiveChange(row, unreadCount = 2uL)
                passTime(READ_GAP_MS)
                assertEquals(1, app.shortcutSwitchWarmCache.sizeForTest())
                assertEquals(2uL, fixture.unreadCountAfterSwitch())
            }
        }

    /** A failed read that took over a waiting refill is tried once more after the gap, without a new message. */
    @Test
    fun aFailedReadThatCoveredAWaitingRefillIsReadAgainAfterTheGap() =
        runBlocking {
            val row = AtomicReference(presentedRow(GROUP_B))
            val reads = AtomicInteger()
            val failNext = AtomicBoolean()
            fixture {
                reads.incrementAndGet()
                check(!failNext.getAndSet(false)) { "read failed" }
                row.get()
            }.use { fixture ->
                val app = warmShortcut(fixture)
                passTime(READ_GAP_MS)
                val beforeChanges = reads.get()
                val target = NotificationScenario.target(accountRef = ACCOUNT_B, groupIdHex = GROUP_B)
                app.notificationOpenPriority.beginRoute(requestId = 1L, target = target, stageColdStart = false)
                app.receiveChange(row, unreadCount = 1uL)
                passTime(1_600L)
                app.receiveChange(row, unreadCount = 2uL)
                passTime(100L)
                assertEquals("reads while the notification opens", beforeChanges, reads.get())

                failNext.set(true)
                app.notificationOpenPriority.releaseRoute(requestId = 1L)
                passTime(READ_GAP_MS / 2)
                assertEquals("the failed read", beforeChanges + 1, reads.get())
                assertEquals(0, app.shortcutSwitchWarmCache.sizeForTest())

                passTime(READ_GAP_MS)
                assertEquals("one more read", beforeChanges + 2, reads.get())
                assertEquals(1, app.shortcutSwitchWarmCache.sizeForTest())
                assertEquals(2uL, fixture.unreadCountAfterSwitch())
            }
        }

    /** The background reads nothing, and returning prepares the list without waiting for the old gap. */
    @Test
    fun backgroundDropsAWaitingRefillAndReturningPreparesAtTheIdleDelay() =
        runBlocking {
            val row = AtomicReference(presentedRow(GROUP_B))
            val reads = AtomicInteger()
            fixture {
                reads.incrementAndGet()
                row.get()
            }.use { fixture ->
                val app = warmShortcut(fixture)
                app.receiveChange(row, unreadCount = 1uL)
                val beforeBackground = reads.get()
                app.setAppInForeground(false)
                app.receiveChange(row, unreadCount = 2uL)
                passTime(2 * READ_GAP_MS)
                assertEquals(beforeBackground, reads.get())
                assertEquals(0, app.shortcutSwitchWarmCache.sizeForTest())

                app.setAppInForeground(true)
                passTime(4_000L)
                assertEquals(1, app.shortcutSwitchWarmCache.sizeForTest())
                assertEquals(2uL, fixture.unreadCountAfterSwitch())
            }
        }

    /** A signed-out account's waiting refill reads nothing, and signing in again does not wait for its old one. */
    @Test
    fun signOutDropsAWaitingRefillAndSigningInAgainPreparesAtTheIdleDelay() =
        runBlocking {
            val row = AtomicReference(presentedRow(GROUP_B))
            val reads = AtomicInteger()
            val accounts = signedInAccounts().toMutableList()
            fixture(accounts) {
                reads.incrementAndGet()
                row.get()
            }.use { fixture ->
                val app = warmShortcut(fixture)
                app.receiveChange(row, unreadCount = 1uL)
                val removed = accounts.removeAt(1)
                fixture.runOnMainLooperPumping { app.refreshAccounts() }
                val afterSignOut = reads.get()
                app.receiveChange(row, unreadCount = 2uL)
                passTime(2 * READ_GAP_MS)
                assertEquals(0, app.shortcutSwitchWarmCache.sizeForTest())
                assertEquals(afterSignOut, reads.get())

                accounts += removed
                fixture.runOnMainLooperPumping { app.refreshAccounts() }
                passTime(2_000L)
                assertEquals(1, app.shortcutSwitchWarmCache.sizeForTest())
                assertEquals(2uL, fixture.unreadCountAfterSwitch())
            }
        }

    /** Stores a message's new [unreadCount] in [row] and delivers the event that names account B as changed. */
    private fun WhiteNoiseAppState.receiveChange(
        row: AtomicReference<PresentedChatRowFfi>,
        unreadCount: ULong,
    ) {
        row.updateAndGet { it.copy(row = it.row.copy(unreadCount = unreadCount)) }
        invalidateShortcutWarmCacheForEvent(
            MarmotEventFfi.GroupStateUpdated(
                accountIdHex = ACCOUNT_B_ID,
                accountLabel = ACCOUNT_B,
                groupIdHex = GROUP_B,
            ),
        )
    }

    /** Switches to account B and returns the unread count of the row its first frame uses. */
    private suspend fun NotificationBootstrapTestFixture.unreadCountAfterSwitch(): ULong {
        val switched =
            runOnMainLooperPumping {
                withTimeout(FIXTURE_AWAIT_TIMEOUT_MS) {
                    appState.setActiveAccount(ACCOUNT_B, preloadPolicy = INTERACTIVE_LOCAL_ROWS)
                }
            }
        assertTrue(switched)
        return checkNotNull(appState.consumeAccountSwitchLocalSnapshot(ACCOUNT_B)).rows.single().unreadCount
    }

    /** Advances the main clock by [durationMs] in steps, leaving real time for reads on worker threads to finish. */
    private suspend fun passTime(durationMs: Long) {
        repeat((durationMs / CLOCK_STEP_MS).toInt()) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(CLOCK_STEP_MS))
            delay(1L)
        }
        repeat(20) {
            shadowOf(Looper.getMainLooper()).idle()
            delay(5L)
        }
    }

    /** Accounts A and B, both able to sign. */
    private fun signedInAccounts() =
        listOf(
            StateRecords.accountSummary(ACCOUNT_A, "0a".repeat(32)),
            StateRecords.accountSummary(ACCOUNT_B, ACCOUNT_B_ID),
        )

    /** App state with account A active and account B behind the shortcut; [onInactiveRead] serves each read of B. */
    private fun fixture(
        accounts: List<AccountSummaryFfi> = signedInAccounts(),
        onInactiveRead: () -> PresentedChatRowFfi,
    ) = NotificationBootstrapTestFixture(
        context = RuntimeEnvironment.getApplication(),
        accounts = accounts,
        emitStartupNotification = false,
        onPresentedRows = { label -> if (label == ACCOUNT_B) listOf(onInactiveRead()) else emptyList() },
    )

    private suspend fun warmShortcut(
        fixture: NotificationBootstrapTestFixture,
        beforeForeground: WhiteNoiseAppState.() -> Unit = {},
    ): WhiteNoiseAppState {
        fixture.bootstrap()
        val appState = fixture.appState
        appState.beforeForeground()
        appState.updateQuickAccountSwitching(true)
        appState.setAppInForeground(true)
        awaitMainLooper { appState.shortcutSwitchWarmCache.sizeForTest() == 1 }
        return appState
    }

    private companion object {
        const val READ_GAP_MS = 10_000L
        const val CLOCK_STEP_MS = 50L
        const val ACCOUNT_A = "account-a"
        const val ACCOUNT_B = "account-b"
        val ACCOUNT_B_ID = "0b".repeat(32)
        val GROUP_B = "db".repeat(32)
    }
}
