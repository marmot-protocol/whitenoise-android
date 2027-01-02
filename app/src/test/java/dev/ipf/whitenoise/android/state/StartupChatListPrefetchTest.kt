package dev.ipf.whitenoise.android.state

import android.app.Application
import android.content.Context
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ChatNotificationModeFfi
import dev.ipf.marmotkit.ChatNotificationSettingsFfi
import dev.ipf.marmotkit.MarmotEventFfi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Exercises the remembered account's chat-list read that runs beside native startup. */
@RunWith(RobolectricTestRunner::class)
class StartupChatListPrefetchTest {
    private val context: Application = RuntimeEnvironment.getApplication()

    /** The remembered account's rows are read while `start()` is still blocked, and activation does not read again. */
    @Test
    fun rememberedRowsAreReadBeforeRuntimeStartReturnsAndSeedActivation() =
        runBlocking {
            val reads = Collections.synchronizedList(mutableListOf<String>())
            fixture(blockStart = true) { accountRef -> reads += accountRef }.use { fixture ->
                val bootstrap = async { fixture.bootstrap() }
                try {
                    // Both happen while the held start() has not returned.
                    withTimeout(5_000) { while (reads.isEmpty() || fixture.runtimeStartCalls.get() == 0) yield() }
                    assertEquals(listOf("self"), reads.toList())
                    assertFalse(bootstrap.isCompleted)
                } finally {
                    fixture.allowRuntimeStart()
                }
                bootstrap.await()
                assertEquals(AppPhase.Ready, fixture.appState.phase)
                assertEquals(listOf("self"), reads.toList())
                assertEquals(listOf(GROUP), seededGroupIds(fixture))
            }
        }

    /** A prefetch for an account that startup does not activate is dropped, and the activated account reads its own. */
    @Test
    fun prefetchForAnotherAccountIsDiscarded() =
        runBlocking {
            val reads = Collections.synchronizedList(mutableListOf<String>())
            val speculativeRead = CompletableDeferred<Unit>()
            fixture(blockStart = true, rememberedAccount = "removed") { accountRef ->
                reads += accountRef
                if (accountRef == "removed") speculativeRead.complete(Unit)
            }.use { fixture ->
                val bootstrap = async { fixture.bootstrap() }
                try {
                    withTimeout(5_000) { speculativeRead.await() }
                } finally {
                    fixture.allowRuntimeStart()
                }
                bootstrap.await()
                assertEquals(AppPhase.Ready, fixture.appState.phase)
                assertEquals("self", fixture.appState.activeAccountRef)
                assertEquals(listOf("removed", "self"), reads.toList())
                assertEquals(listOf(GROUP), seededGroupIds(fixture))
            }
        }

    /** A failed prefetch leaves activation's own read in place. */
    @Test
    fun failedPrefetchFallsBackToTheActivationRead() =
        runBlocking {
            val reads = Collections.synchronizedList(mutableListOf<String>())
            fixture { accountRef ->
                reads += accountRef
                if (reads.size == 1) error("synthetic prefetch failure")
            }.use { fixture ->
                fixture.bootstrap()
                assertEquals(AppPhase.Ready, fixture.appState.phase)
                assertEquals(listOf("self", "self"), reads.toList())
                assertEquals(listOf(GROUP), seededGroupIds(fixture))
            }
        }

    /** Rows prefetched before a legacy mute write cannot seed the first frame after the write. */
    @Test
    fun legacyMuteMigrationRefreshesTheFirstRow() =
        runBlocking {
            val prefs = context.getSharedPreferences("whitenoise.chat_mute", Context.MODE_PRIVATE)
            prefs.edit().putStringSet("mutedConversations", setOf("self|$GROUP")).commit()
            val firstRead = CompletableDeferred<Unit>()
            val muted = AtomicBoolean()
            val fixture =
                fixture(
                    blockStart = true,
                    rowMuted = muted::get,
                    onSetChatMuted = { account, group, until ->
                        muted.set(true)
                        ChatNotificationSettingsFfi(account, SELF, group, true, until, 1L, ChatNotificationModeFfi.ALL)
                    },
                ) { firstRead.complete(Unit) }
            try {
                val bootstrap = async { fixture.bootstrap() }
                try {
                    withTimeout(5_000) { firstRead.await() }
                } finally {
                    fixture.allowRuntimeStart()
                }
                bootstrap.await()
                assertEquals(AppPhase.Ready, fixture.appState.phase)
                val snapshot = checkNotNull(fixture.appState.consumeAccountSwitchLocalSnapshot("self"))
                assertTrue(snapshot.rows.single().muted)
                val mutePreferences = fixture.appState.chatMutePreferences
                assertTrue(mutePreferences.legacyMuteEntries().isEmpty())
            } finally {
                fixture.close()
                prefs.edit().remove("mutedConversations").commit()
            }
        }

    /**
     * Retrying after native startup succeeds reads the current rows instead of reusing the failed attempt. Account
     * reads fail until the retry, because startup reads the accounts during native start and again after it.
     */
    @Test
    fun retryAfterAccountRefreshFailureReadsRowsAgain() =
        runBlocking {
            val reads = Collections.synchronizedList(mutableListOf<String>())
            val firstRead = CompletableDeferred<Unit>()
            val failRefresh = AtomicBoolean(true)
            fixture(
                blockStart = true,
                onListAccountsAfterStart = {
                    if (failRefresh.get()) error("synthetic account refresh failure")
                },
            ) { accountRef ->
                reads += accountRef
                firstRead.complete(Unit)
            }.use { fixture ->
                val bootstrap = async { fixture.bootstrap() }
                try {
                    withTimeout(5_000) { firstRead.await() }
                } finally {
                    fixture.allowRuntimeStart()
                }
                bootstrap.await()
                assertTrue(fixture.appState.phase is AppPhase.Failed)
                assertEquals(listOf("self"), reads.toList())
                failRefresh.set(false)
                fixture.retryBootstrap()
                assertEquals(AppPhase.Ready, fixture.appState.phase)
                assertEquals(1, fixture.runtimeStartCalls.get())
                assertEquals(listOf("self", "self"), reads.toList())
                assertEquals(listOf(GROUP), seededGroupIds(fixture))
            }
        }

    /** Startup failure discards a pending read even if the native read returns later. */
    @Test
    fun failedRuntimeStartCancelsThePendingPrefetch() =
        runBlocking {
            val entered = CompletableDeferred<Unit>()
            val allowReadToFinish = CountDownLatch(1)
            fixture(blockStart = true, onRuntimeStart = { error("synthetic start failure") }) {
                entered.complete(Unit)
                check(allowReadToFinish.await(10, TimeUnit.SECONDS))
            }.use { fixture ->
                val bootstrap = async { fixture.bootstrap() }
                try {
                    withTimeout(5_000) { entered.await() }
                    val slot = fixture.appState.accountSwitchHandoff.startupPrefetch
                    val pending = checkNotNull(slot.take())
                    slot.replace(pending)
                    fixture.allowRuntimeStart()
                    bootstrap.await()
                    assertTrue(fixture.appState.phase is AppPhase.Failed)
                    assertNull(slot.take())
                    allowReadToFinish.countDown()
                    val cancellation = withTimeout(5_000) { runCatching { pending.await() }.exceptionOrNull() }
                    assertTrue(cancellation is CancellationException)
                } finally {
                    fixture.allowRuntimeStart()
                    allowReadToFinish.countDown()
                }
            }
        }

    /**
     * A start for a push or a job has nobody to draw rows for, so it reads none that would be old by the open. The
     * unread counts those rows would give come from MarmotKit's own query.
     */
    @Test
    fun startWithoutAScreenReadsNoRows() =
        runBlocking {
            val reads = Collections.synchronizedList(mutableListOf<String>())
            fixture { accountRef -> reads += accountRef }.use { fixture ->
                fixture.appState.accountSwitchHandoff.firstList.hasScreen = { false }
                fixture.bootstrap()
                assertEquals(AppPhase.Ready, fixture.appState.phase)
                assertEquals(emptyList<String>(), reads.toList())
                assertNull(seededGroupIds(fixture))
                withTimeout(5_000) { while (fixture.accountUnreadSummaryCalls.get() == 0) yield() }
            }
        }

    /** A waiter resumed inline observes the updated slot with no monitor held. */
    @Test
    fun replacingASkippedReadPublishesBeforeWakingItsWaiter() {
        fixture { }.use { fixture ->
            val slot = fixture.appState.accountSwitchHandoff.startupPrefetch
            slot.startWhenNeeded(fixture.marmot, hasScreen = { false }) { error("No screen needs a read") }
            var releasedBeforeWakeup = false
            checkNotNull(slot.awaitingScreen()).invokeOnCompletion {
                releasedBeforeWakeup = slot.awaitingScreen() == null && !Thread.holdsLock(slot)
            }
            slot.startWhenNeeded(runtime = null, hasScreen = { true }) { null }
            assertTrue(releasedBeforeWakeup)
        }
    }

    /** Opening the app while a background start is still running reads the rows then, once, for its first frame. */
    @Test
    fun screenOpenedDuringABackgroundStartReadsTheRowsOnce() =
        runBlocking {
            val reads = Collections.synchronizedList(mutableListOf<String>())
            fixture(blockStart = true) { accountRef -> reads += accountRef }.use { fixture ->
                val firstList = fixture.appState.accountSwitchHandoff.firstList
                firstList.hasScreen = { false }
                val bootstrap = async { fixture.bootstrap() }
                try {
                    awaitMainLooper { fixture.runtimeStartCalls.get() == 1 }
                    assertEquals(emptyList<String>(), reads.toList())
                    firstList.hasScreen = { true }
                    fixture.appState.onChatListScreenExpected(true)
                    awaitMainLooper { fixture.appState.phase == AppPhase.Ready && reads.isNotEmpty() }
                    assertFalse(bootstrap.isCompleted)
                    assertEquals(listOf("self"), reads.toList())
                } finally {
                    fixture.allowRuntimeStart()
                }
                bootstrap.await()
                assertEquals(listOf("self"), reads.toList())
                assertEquals(listOf(GROUP), seededGroupIds(fixture))
            }
        }

    /** An event that changes rows nobody is about to draw makes them old, so a later open cannot show them. */
    @Test
    fun rowsLeftWithoutAScreenAreDroppedWhenAChatChanges() =
        runBlocking {
            fixture { }.use { fixture ->
                fixture.bootstrap()
                val handoff = fixture.appState.accountSwitchHandoff
                fixture.appState.discardOutdatedFirstList(groupChanged("self"))
                val stored = checkNotNull(handoff.consume("self")) { "a waiting screen keeps its rows" }
                handoff.publish(handoff.capture(), stored)

                handoff.firstList.hasScreen = { false }
                fixture.appState.discardOutdatedFirstList(groupChanged("other"))
                assertEquals(listOf(GROUP), seededGroupIds(fixture))
                fixture.emitRuntimeEvent(groupChanged("self"))
                withTimeout(5_000) { while (handoff.firstList.isCurrent("self", 0L)) yield() }
                handoff.publish(handoff.capture(), stored)
                assertNull(seededGroupIds(fixture))
            }
        }

    /** Rows that went out of date while a screen was about to draw them are dropped when it is left before that. */
    @Test
    fun rowsKeptForAScreenAreDroppedWhenItIsLeft() =
        runBlocking {
            fixture { }.use { fixture ->
                fixture.bootstrap()
                val handoff = fixture.appState.accountSwitchHandoff
                fixture.appState.onChatListScreenExpected(false)
                val stored = checkNotNull(handoff.consume("self")) { "nothing went out of date yet" }
                handoff.publish(handoff.capture(), stored)
                fixture.appState.discardOutdatedFirstList(groupChanged("self"))
                fixture.appState.onChatListScreenExpected(false)
                assertNull(seededGroupIds(fixture))
            }
        }

    /** A screen that opens before App Lock decided may stay covered for long, so it keeps no old rows. */
    @Test
    fun rowsAreNotKeptBeforeAppLockDecided() =
        runBlocking {
            val preferences = context.getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
            preferences.edit().putBoolean(AppLockController.REQUIRE_APP_UNLOCK_KEY, true).commit()
            fixture { }.use { fixture ->
                fixture.bootstrap()
                val handoff = fixture.appState.accountSwitchHandoff
                val stored = checkNotNull(handoff.consume("self")) { "nothing went out of date yet" }
                handoff.publish(handoff.capture(), stored)
                val lock = fixture.appState.appLock
                assertTrue(lock.required && !lock.screenVisible && !lock.evaluationPending)
                fixture.appState.discardOutdatedFirstList(groupChanged("self"))
                assertNull(seededGroupIds(fixture))
            }
        }

    /** The event MarmotKit sends when a chat of [account] changes. */
    private fun groupChanged(account: String) = MarmotEventFfi.GroupStateUpdated(SELF, account, GROUP)

    /** Group ids of the one-shot snapshot that startup activation handed to the chat list. */
    private fun seededGroupIds(fixture: NotificationBootstrapTestFixture) =
        fixture.appState
            .consumeAccountSwitchLocalSnapshot("self")
            ?.rows
            ?.map(ChatListRowFfi::groupIdHex)

    /** A one-account bootstrap whose presented chat-list reads report their account to [onRead]. */
    @Suppress("LongParameterList") // Each case controls just the startup boundary it needs.
    private fun fixture(
        blockStart: Boolean = false,
        rememberedAccount: String = "self",
        onRuntimeStart: (() -> Unit)? = null,
        onListAccountsAfterStart: (() -> Unit)? = null,
        rowMuted: () -> Boolean = { false },
        onSetChatMuted: ((String, String, Long?) -> ChatNotificationSettingsFfi)? = null,
        onRead: (String) -> Unit,
    ) = NotificationBootstrapTestFixture(
        context = context,
        initiallyBlockRuntimeStartSynchronously = blockStart,
        accounts = listOf(AccountSummaryFfi("self", SELF, true, false, false, true, false)),
        initialActiveAccountRef = rememberedAccount,
        emitStartupNotification = false,
        localDisplayName = null,
        onRuntimeStart = onRuntimeStart,
        onListAccountsAfterStart = onListAccountsAfterStart,
        onUserProfile = { null },
        onSetChatMuted = onSetChatMuted,
        onPresentedChatList = { accountRef ->
            val presented = row().copy(muted = rowMuted())
            onRead(accountRef)
            listOf(presented)
        },
    )

    /** A minimal stored group row; its id is the only value these tests compare. */
    private fun row() =
        stateBChatRow().copy(
            groupIdHex = GROUP,
            title = "Stored",
            groupName = "Stored",
            updatedAt = 0uL,
            lifecycleState = dev.ipf.marmotkit.GroupLifecycleStateFfi.STABLE,
        )

    private companion object {
        val SELF = "11".repeat(32)
        val GROUP = "aa".repeat(32)
    }
}
