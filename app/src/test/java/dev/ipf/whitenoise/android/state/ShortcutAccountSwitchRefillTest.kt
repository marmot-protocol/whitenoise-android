package dev.ipf.whitenoise.android.state

import android.app.KeyguardManager
import android.os.Looper
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.whitenoise.android.state.AccountSwitchPreloadPolicy.INTERACTIVE_LOCAL_ROWS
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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Exercises refill through the real unread publisher and App Lock callbacks. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class ShortcutAccountSwitchRefillTest {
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

                awaitMainLooper { app.shortcutSwitchWarmCache.sizeForTest() == 1 }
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

    private fun fixture(onInactiveRead: () -> PresentedChatRowFfi) =
        NotificationBootstrapTestFixture(
            context = RuntimeEnvironment.getApplication(),
            accounts =
                listOf(
                    StateRecords.accountSummary(ACCOUNT_A, "0a".repeat(32)),
                    StateRecords.accountSummary(ACCOUNT_B, ACCOUNT_B_ID),
                ),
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
        const val ACCOUNT_A = "account-a"
        const val ACCOUNT_B = "account-b"
        val ACCOUNT_B_ID = "0b".repeat(32)
        val GROUP_B = "db".repeat(32)
    }
}
