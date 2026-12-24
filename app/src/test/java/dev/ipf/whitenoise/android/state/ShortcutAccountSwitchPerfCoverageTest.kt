package dev.ipf.whitenoise.android.state

import android.app.Application
import android.os.Looper
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ConversationPresentationFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.PresentationResolutionFfi
import dev.ipf.marmotkit.PresentationSourceFfi
import dev.ipf.marmotkit.PresentationTextFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.marmotkit.SelectedAvatarFfi
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.media.PresentationMemoryTrim
import dev.ipf.whitenoise.android.media.sandbox.BindingFixture
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaTransport
import dev.ipf.whitenoise.android.media.sandbox.TestMediaDecodeTransport
import dev.ipf.whitenoise.android.media.sandbox.startDecode
import dev.ipf.whitenoise.android.state.AccountSwitchPreloadPolicy.INTERACTIVE_LOCAL_ROWS
import dev.ipf.whitenoise.android.ui.account.RetainedAccountAvatarPixels
import dev.ipf.whitenoise.android.ui.account.rememberRetainedAccountAvatarPixels
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Invariant gate for #5690: shortcut-bar and profile-switcher account swaps stay off blocking disk/FFI/IPC paths
 * while preserving wipe-journal fail-closed checks, isolated media domain separation, and privacy wipes.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class ShortcutAccountSwitchPerfCoverageTest {
    @get:Rule val composeRule = createComposeRule()
    private val context: Application = RuntimeEnvironment.getApplication()

    /** Resets shared image caches and journal directory before each test. */
    @Before
    fun setUp() {
        AvatarImageLoader.clear()
        IsolatedMediaDecoder.installTestTransport(TestMediaDecodeTransport)
        File(context.noBackupFilesDir, "account-wipe-cleanup").deleteRecursively()
    }

    /** Restores shared image caches and test codec transport after each test. */
    @After
    fun tearDown() {
        IsolatedMediaDecoder.installTestTransport(TestMediaDecodeTransport)
        AvatarImageLoader.clear()
        File(context.noBackupFilesDir, "account-wipe-cleanup").deleteRecursively()
    }

    /** Ready signed-in switches skip onboarding FFI and wipe-journal disk/mutex waits, failing closed on records. */
    @Test
    fun readyAccountSwitchSkipsOnboardingFfiAndWipeJournalDiskReads() =
        runBlocking {
            val recoveryReads = AtomicInteger()
            val snapshotReads = AtomicInteger()
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    accounts = listOf(account(ACCOUNT_A, ACCOUNT_A_ID), account(ACCOUNT_B, ACCOUNT_B_ID)),
                    emitStartupNotification = false,
                    onOnboardingRecoveryRequired = {
                        recoveryReads.incrementAndGet()
                        false
                    },
                    onOnboardingSnapshot = {
                        snapshotReads.incrementAndGet()
                        null
                    },
                    onPresentedRows = { label -> listOf(presentedRow(label)) },
                )
            fixture.use {
                fixture.bootstrap()
                assertTrue(fixture.appState.clearWipedDrafts(ACCOUNT_B))
                assertTrue(
                    "wipe index must be seeded after initial check",
                    fixture.appState.wipeJournalIndex.isSeeded(),
                )
                recoveryReads.set(0)
                snapshotReads.set(0)

                // Hold the wipe-cleanup mutex externally to prove the O(1) index skips mutex + disk I/O completely.
                val lockHeld = CompletableDeferred<Unit>()
                val releaseLock = CompletableDeferred<Unit>()
                val holder =
                    launch(Dispatchers.Default) {
                        accountWipeCleanupMutex.withLock {
                            lockHeld.complete(Unit)
                            releaseLock.await()
                        }
                    }
                try {
                    lockHeld.await()
                    val switched =
                        fixture.runOnMainLooperPumping {
                            withTimeout(SWITCH_TIMEOUT_MS) {
                                fixture.appState.setActiveAccount(ACCOUNT_B, preloadPolicy = INTERACTIVE_LOCAL_ROWS)
                            }
                        }
                    assertTrue("switch must succeed while wipe mutex is held", switched)
                    assertEquals(ACCOUNT_B, fixture.appState.activeAccountRef)
                    assertEquals(
                        "confirmed-ready account must skip onboardingRecoveryRequired FFI",
                        0,
                        recoveryReads.get(),
                    )
                    assertEquals("confirmed-ready account must skip onboardingSnapshot FFI", 0, snapshotReads.get())
                } finally {
                    releaseLock.complete(Unit)
                    holder.join()
                }
            }
        }

    /** Wipe-journal index fails closed on recorded entries and ready-eligibility invalidation rereads MDK. */
    @Test
    fun wipeJournalIndexAndSetupEligibilityFailClosedWhenInvalidated() =
        runBlocking {
            val recoveryReads = AtomicInteger()
            val snapshotReads = AtomicInteger()
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    accounts = listOf(account(ACCOUNT_A, ACCOUNT_A_ID), account(ACCOUNT_B, ACCOUNT_B_ID)),
                    emitStartupNotification = false,
                    onOnboardingRecoveryRequired = {
                        recoveryReads.incrementAndGet()
                        false
                    },
                    onOnboardingSnapshot = {
                        snapshotReads.incrementAndGet()
                        null
                    },
                    onPresentedRows = { label -> listOf(presentedRow(label)) },
                )
            fixture.use {
                fixture.bootstrap()
                assertTrue(fixture.appState.clearWipedDrafts(ACCOUNT_A))
                recoveryReads.set(0)
                snapshotReads.set(0)

                val app = fixture.appState
                accountWipeCleanupMutex.withLock {
                    val journal = app.accountWipeCleanupJournal()
                    assertTrue(journal.record(AccountWipeCleanup(ACCOUNT_A, shareAccount = null, removed = false)))
                    assertFalse(app.wipeJournalIndex.isKnownAbsent(ACCOUNT_A))
                    assertTrue(journal.finish(ACCOUNT_A))
                    assertTrue(app.wipeJournalIndex.isKnownAbsent(ACCOUNT_A))
                }

                app.accountSetup.eligibilityState.invalidateReady(ACCOUNT_A)
                assertFalse(app.accountSetup.routeIfPending(ACCOUNT_A))
                assertEquals(1, recoveryReads.get())
                assertEquals(1, snapshotReads.get())
            }
        }

    /** A listing taken before a record's write never seeds the index into reporting that record absent (#5780). */
    @Test
    fun wipeJournalIndexKeepsRecordedNamesAcrossStaleSeedsUntilFinished() {
        val index = AccountWipeJournalIndex()
        val journal = AccountWipeCleanupJournal(File(context.noBackupFilesDir, "account-wipe-cleanup"), index)

        // Unseeded at record time: the listing taken before the write seeds afterwards.
        assertTrue(journal.record(AccountWipeCleanup(ACCOUNT_A, shareAccount = null, removed = true)))
        index.seed(emptyList())
        assertFalse(index.isKnownAbsent(ACCOUNT_A))

        // Seeded at record time: a reseed from a listing taken before the write must not erase it.
        assertTrue(index.isKnownAbsent(ACCOUNT_B))
        assertTrue(journal.record(AccountWipeCleanup(ACCOUNT_B, shareAccount = null, removed = true)))
        index.seed(listOf(accountWipeJournalFileName(ACCOUNT_A)))
        assertFalse(index.isKnownAbsent(ACCOUNT_B))

        // An unrelated failure invalidates the index before another stale listing reseeds it.
        index.invalidate()
        index.seed(emptyList())
        assertFalse(index.isKnownAbsent(ACCOUNT_A))
        assertFalse(index.isKnownAbsent(ACCOUNT_B))

        // Only a confirmed delete clears a recorded name.
        assertTrue(journal.finish(ACCOUNT_A))
        assertTrue(index.isKnownAbsent(ACCOUNT_A))
        assertFalse(index.isKnownAbsent(ACCOUNT_B))
        assertTrue(journal.finish(ACCOUNT_B))
        assertTrue(index.isKnownAbsent(ACCOUNT_B))
    }

    /** Failed onboardingSnapshot reads and recovery-required accounts drop confirmed-ready and never fast-path. */
    @Test
    fun setupEligibilityRemovesConfirmedReadyOnSnapshotFailureAndRecoveryRequired() =
        runBlocking {
            val failSnapshot = AtomicBoolean(false)
            val requireRecovery = AtomicBoolean(false)
            val recoveryReads = AtomicInteger()
            val snapshotReads = AtomicInteger()
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    accounts = listOf(account(ACCOUNT_A, ACCOUNT_A_ID), account(ACCOUNT_B, ACCOUNT_B_ID)),
                    emitStartupNotification = false,
                    onOnboardingRecoveryRequired = { label ->
                        recoveryReads.incrementAndGet()
                        label == ACCOUNT_B && requireRecovery.get()
                    },
                    onOnboardingSnapshot = { label ->
                        snapshotReads.incrementAndGet()
                        if (label == ACCOUNT_B && failSnapshot.get()) error("snapshot read failed")
                        null
                    },
                    onPresentedRows = { label -> listOf(presentedRow(label)) },
                )
            fixture.use {
                fixture.bootstrap()
                val app = fixture.appState
                val runtime = app.marmot()
                val eligibility = app.accountSetup.eligibilityState
                assertTrue(eligibility.isConfirmedReady(ACCOUNT_B, app.runtimeGeneration, runtime))

                // Failed onboardingSnapshot removes ACCOUNT_B from confirmed-ready and blocks fast-path.
                failSnapshot.set(true)
                app.accountSetup.acceptAccounts(app.accountSetup.accountsState(app.accounts))
                assertFalse(
                    "failed onboardingSnapshot must remove confirmed-ready",
                    eligibility.isConfirmedReady(ACCOUNT_B, app.runtimeGeneration, runtime),
                )
                recoveryReads.set(0)
                snapshotReads.set(0)
                assertTrue("failed snapshot must divert routeIfPending", app.accountSetup.routeIfPending(ACCOUNT_B))
                assertEquals(1, recoveryReads.get())
                assertEquals(1, snapshotReads.get())

                // Recover snapshot reads, re-confirm ready, then flip to recovery-required.
                failSnapshot.set(false)
                assertFalse(app.accountSetup.routeIfPending(ACCOUNT_B))
                assertTrue(eligibility.isConfirmedReady(ACCOUNT_B, app.runtimeGeneration, runtime))

                requireRecovery.set(true)
                app.accountSetup.acceptAccounts(app.accountSetup.accountsState(app.accounts))
                assertFalse(
                    "recovery-required account must be removed from confirmed-ready",
                    eligibility.isConfirmedReady(ACCOUNT_B, app.runtimeGeneration, runtime),
                )
                assertTrue(app.accountSetup.needsRecovery(ACCOUNT_B))
                assertTrue(
                    "recovery-required account must divert routeIfPending",
                    app.accountSetup.routeIfPending(ACCOUNT_B),
                )
            }
        }

    /** Hiding prior Direct Share shortcuts runs off the pre-publish critical path without stalling publish(). */
    @Test
    fun hidePreviousAccountShortcutsDoesNotBlockPublish() =
        runBlocking {
            val hideStarted = CountDownLatch(1)
            val allowHideFinish = CountDownLatch(1)
            val hideFinished = CountDownLatch(1)
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    accounts = listOf(account(ACCOUNT_A, ACCOUNT_A_ID), account(ACCOUNT_B, ACCOUNT_B_ID)),
                    emitStartupNotification = false,
                    onPresentedRows = { label -> listOf(presentedRow(label)) },
                )
            fixture.use {
                fixture.bootstrap()
                fixture.appState.shortcuts.hideShortcutsActionForTest = {
                    hideStarted.countDown()
                    check(allowHideFinish.await(5, TimeUnit.SECONDS))
                    hideFinished.countDown()
                }
                try {
                    val published =
                        fixture.runOnMainLooperPumping {
                            withTimeout(SWITCH_TIMEOUT_MS) {
                                fixture.appState.setActiveAccount(ACCOUNT_B, preloadPolicy = INTERACTIVE_LOCAL_ROWS)
                            }
                        }
                    assertTrue("publish must complete without awaiting ShortcutManager IPC", published)
                    assertEquals(ACCOUNT_B, fixture.appState.activeAccountRef)
                    assertTrue("background hide job must start asynchronously", hideStarted.await(2, TimeUnit.SECONDS))
                    assertEquals("publish completed while hide IPC was still blocked", 1L, hideFinished.count)
                    allowHideFinish.countDown()
                    assertTrue("background hide job must finish cleanly", hideFinished.await(2, TimeUnit.SECONDS))

                    // Runtime replacement must never suppress hiding departing Direct Share targets.
                    val postResetHideRan = CountDownLatch(1)
                    val runtimeReplaced = CountDownLatch(1)
                    val app = fixture.appState
                    val replacedGeneration = app.runtimeGeneration + 1
                    app.shortcuts.hideShortcutsActionForTest = {
                        // Hold the hide until the replacement has landed so it must run against the new runtime.
                        check(runtimeReplaced.await(2, TimeUnit.SECONDS)) { "runtime replacement never landed" }
                        check(app.runtimeGeneration == replacedGeneration) { "hide ran before runtime replacement" }
                        postResetHideRan.countDown()
                    }
                    app.shortcuts.scheduleHidePreviousAccountShortcuts {}
                    val nextRuntime = DestructiveAccountWipeRuntimeState(ACCOUNT_B, null, null, replacedGeneration)
                    WhiteNoiseAppState::class.java
                        .getDeclaredMethod(
                            "applyDestructiveWipeRuntimeState",
                            DestructiveAccountWipeRuntimeState::class.java,
                        ).apply { isAccessible = true }
                        .invoke(app, nextRuntime)
                    runtimeReplaced.countDown()
                    assertTrue(
                        "hide must still run across runtime replacement",
                        postResetHideRan.await(2, TimeUnit.SECONDS),
                    )
                } finally {
                    allowHideFinish.countDown()
                }
            }
        }

    /** Account-switch media reset preserves clean unused spares while retiring dirty workers off the Main thread. */
    @Test
    fun mediaWorkerResetForAccountPreservesCleanSparesAndRetiresDirtyWorkersOffMain() {
        val fixture = BindingFixture(context, validReplyAt = { true })
        val transport = IsolatedMediaTransport(fixture, "images", spares = 1, deadlineMs = SWITCH_TIMEOUT_MS)
        val retireThreadName = AtomicReference<String?>(null)
        val mainThreadName = Looper.getMainLooper().thread.name
        val domainA = MediaTrustDomain.Conversation(ACCOUNT_A, "chat-a")
        val domainB = MediaTrustDomain.Conversation(ACCOUNT_B, "chat-b")
        try {
            // Decode once in domain A so worker 0 becomes dirty and worker 1 is warmed as a clean spare.
            val firstCall = startDecode(transport, 1, domainA, sized = true)
            val dirty = fixture.next()
            val spare = fixture.next()
            firstCall.join()
            firstCall.result.get()?.recycle()
            assertEquals(1, dirty.remote.requests)
            assertEquals(0, spare.remote.requests)
            dirty.remote.beforeRetire.set { retireThreadName.set(Thread.currentThread().name) }

            // Reset for account switch on Main: dirty worker retires off Main; clean spare survives.
            transport.resetForAccount()
            assertTrue(
                "dirty worker must be retired after account switch",
                dirty.remote.retired.await(2, TimeUnit.SECONDS),
            )
            val observedThread = checkNotNull(retireThreadName.get())
            assertFalse(
                "RETIRE Binder IPC must not run on Main thread ($observedThread)",
                observedThread == mainThreadName,
            )
            assertTrue(
                "RETIRE must run on media-decoder-ipc thread, was $observedThread",
                "media-decoder-ipc" in observedThread,
            )
            assertEquals("clean unused spare must stay alive across account switch", 1L, spare.remote.retired.count)
            dirty.remote.die()

            // Target account B claims the preserved clean spare immediately without spawning a new worker first.
            val secondCall = startDecode(transport, 2, domainB, sized = true)
            secondCall.join()
            secondCall.result.get()?.recycle()
            assertEquals("preserved clean spare must serve domain B", 1, spare.remote.requests)
        } finally {
            fixture.dieAll()
            transport.close()
        }
    }

    /** New-session requests for the same trust domain never claim a prior-session worker during resetForAccount(). */
    @Test
    fun mediaWorkerResetForAccountPreventsSameDomainClaimBeforePriorWorkerDies() {
        val fixture = BindingFixture(context, validReplyAt = { true })
        val transport = IsolatedMediaTransport(fixture, "images", spares = 1, deadlineMs = SWITCH_TIMEOUT_MS)
        val retireStarted = CountDownLatch(1)
        val allowRetireFinish = CountDownLatch(1)
        val domainA = MediaTrustDomain.Conversation(ACCOUNT_A, "chat-a")
        try {
            val firstCall = startDecode(transport, 1, domainA, sized = true)
            val dirty = fixture.next()
            val spare = fixture.next()
            firstCall.join()
            firstCall.result.get()?.recycle()
            assertEquals(1, dirty.remote.requests)
            assertEquals(0, spare.remote.requests)

            dirty.remote.beforeRetire.set {
                retireStarted.countDown()
                check(allowRetireFinish.await(5, TimeUnit.SECONDS))
            }

            // Reset detaches dirty BEFORE publishing the new session while RETIRE IPC is held off Main.
            transport.resetForAccount()
            assertTrue("retire IPC must start off Main", retireStarted.await(2, TimeUnit.SECONDS))
            assertFalse(
                "same domain must not be reported servable while prior worker is retiring",
                domainA in transport.servableNow(listOf(domainA)),
            )

            // Start a new-session decode in the exact same trust domain while dirty is still alive.
            val secondCall = startDecode(transport, 2, domainA, sized = true)
            Thread.sleep(50L)
            assertEquals("new-session request must never claim prior-session worker", 1, dirty.remote.requests)

            allowRetireFinish.countDown()
            assertTrue(dirty.remote.retired.await(2, TimeUnit.SECONDS))
            dirty.remote.die()
            secondCall.join()
            secondCall.result.get()?.recycle()
            assertEquals("prior-session worker must never receive second request", 1, dirty.remote.requests)
            assertEquals("new-session request must run on preserved clean spare after death", 1, spare.remote.requests)
        } finally {
            allowRetireFinish.countDown()
            fixture.dieAll()
            transport.close()
        }
    }

    /** Warm shortcut cache serves zero-FFI hits and clears on invalidation, App Lock, sign-out, and memory trim. */
    @Test
    fun warmShortcutCacheHitsImmediatelyAndClearsOnSecurityAndInvalidationBoundaries() =
        runBlocking {
            val rowReads = AtomicInteger()
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    accounts = listOf(account(ACCOUNT_A, ACCOUNT_A_ID), account(ACCOUNT_B, ACCOUNT_B_ID)),
                    emitStartupNotification = false,
                    onPresentedRows = { label ->
                        rowReads.incrementAndGet()
                        listOf(presentedRow(label))
                    },
                )
            fixture.useAndCancelAppScopes {
                fixture.bootstrap()
                val app = fixture.appState
                app.setAppInForeground(true)
                assertTrue(app.warmShortcutAccountSnapshot(ACCOUNT_B))
                assertEquals(1, app.shortcutSwitchWarmCache.sizeForTest())

                // Warm hit skips both presentedChatList and cachedIdentityProjections FFI calls completely.
                rowReads.set(0)
                fixture.identityProjectionPages.clear()
                // Pump Main so Play's foreground push reconcile cannot deadlock the switch on the delivery-mode mutex.
                val switched =
                    fixture.runOnMainLooperPumping {
                        withTimeout(SWITCH_TIMEOUT_MS) {
                            app.setActiveAccount(ACCOUNT_B, preloadPolicy = INTERACTIVE_LOCAL_ROWS)
                        }
                    }
                assertTrue(switched)
                assertEquals("warm hit must perform zero presentedChatList FFI reads", 0, rowReads.get())
                assertTrue(
                    "warm hit must perform zero identity projection reads",
                    fixture.identityProjectionPages.isEmpty(),
                )
                val handedOff = checkNotNull(app.consumeAccountSwitchLocalSnapshot(ACCOUNT_B))
                assertEquals(listOf(presentedRow(ACCOUNT_B).row.groupIdHex), handedOff.rows.map { it.groupIdHex })
            }
        }

    /** Warm shortcut cache invalidates on unread/MDK changes, clears on lock/teardown/trim, and stays bounded. */
    @Test
    fun warmShortcutCacheClearsOnInvalidationAppLockTeardownTrimAndRespectsBound() =
        runBlocking {
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    accounts = listOf(account(ACCOUNT_A, ACCOUNT_A_ID), account(ACCOUNT_B, ACCOUNT_B_ID)),
                    emitStartupNotification = false,
                    onPresentedRows = { label -> listOf(presentedRow(label)) },
                )
            fixture.useAndCancelAppScopes {
                fixture.bootstrap()
                val app = fixture.appState
                app.setAppInForeground(true)
                assertTrue(app.warmShortcutAccountSnapshot(ACCOUNT_B))
                app.accountUnreadStore.updateCount(ACCOUNT_B, 2uL)
                assertEquals(0, app.shortcutSwitchWarmCache.sizeForTest())

                assertTrue(app.warmShortcutAccountSnapshot(ACCOUNT_B))
                app.invalidateShortcutWarmCacheForEvent(
                    MarmotEventFfi.GroupStateUpdated(
                        accountIdHex = ACCOUNT_B_ID,
                        accountLabel = ACCOUNT_B,
                        groupIdHex = "aa".repeat(32),
                    ),
                )
                assertEquals(0, app.shortcutSwitchWarmCache.sizeForTest())

                assertTrue(app.warmShortcutAccountSnapshot(ACCOUNT_B))
                app.appLock.updateRequired(true)
                assertEquals(0, app.shortcutSwitchWarmCache.sizeForTest())
                app.appLock.updateRequired(false)

                assertTrue(app.warmShortcutAccountSnapshot(ACCOUNT_B))
                app.clearCrossAccountCaches(interactiveSwitch = false)
                assertEquals(0, app.shortcutSwitchWarmCache.sizeForTest())

                assertTrue(app.warmShortcutAccountSnapshot(ACCOUNT_B))
                app.trimPresentationMemory(PresentationMemoryTrim.WARM)
                assertEquals(0, app.shortcutSwitchWarmCache.sizeForTest())

                val cache = ShortcutAccountSwitchWarmCache()
                (1..5).forEach { idx ->
                    val label = "acct-$idx"
                    val snap =
                        AccountSwitchLocalSnapshot(label, null, emptyList(), emptyList(), emptyList(), emptyList())
                    cache.putIfUnchanged(
                        ShortcutAccountSwitchWarmCache.Entry(label, 0, 0, 0L, emptyList(), snap),
                        expectedVersion = cache.invalidationVersion(label),
                    )
                }
                assertEquals(MAX_TOP_BAR_OTHER_ACCOUNTS, cache.sizeForTest())
            }
        }

    /** An invalidation or clear firing between presentedChatList read and cache store drops the stale entry. */
    @Test
    fun warmShortcutCacheDropsStaleSnapshotWhenInvalidatedBetweenReadAndStore() =
        runBlocking {
            val invalidateDuringRead = AtomicReference<(() -> Unit)?>(null)
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    accounts = listOf(account(ACCOUNT_A, ACCOUNT_A_ID), account(ACCOUNT_B, ACCOUNT_B_ID)),
                    emitStartupNotification = false,
                    onPresentedRows = { label ->
                        invalidateDuringRead.getAndSet(null)?.invoke()
                        listOf(presentedRow(label))
                    },
                )
            fixture.useAndCancelAppScopes {
                fixture.bootstrap()
                val app = fixture.appState
                app.setAppInForeground(true)

                // Case 1: MDK event invalidates ACCOUNT_B after presentedChatList starts and before store.
                invalidateDuringRead.set {
                    app.invalidateShortcutWarmCacheForEvent(
                        MarmotEventFfi.GroupStateUpdated(
                            accountIdHex = ACCOUNT_B_ID,
                            accountLabel = ACCOUNT_B,
                            groupIdHex = "bb".repeat(32),
                        ),
                    )
                }
                assertFalse(
                    "stale read invalidated mid-flight must not be stored",
                    app.warmShortcutAccountSnapshot(ACCOUNT_B),
                )
                assertEquals(0, app.shortcutSwitchWarmCache.sizeForTest())

                // Case 2: Global clear fires mid-read and drops the stale entry.
                invalidateDuringRead.set { app.shortcutSwitchWarmCache.clear() }
                assertFalse(
                    "stale read cleared mid-flight must not be stored",
                    app.warmShortcutAccountSnapshot(ACCOUNT_B),
                )
                assertEquals(0, app.shortcutSwitchWarmCache.sizeForTest())
            }
        }

    /** Target self-profile is seeded before frame 1 and actionColors is the sole switch-preserved ScopedCache. */
    @Test
    fun targetSelfProfileSeedAndActionColorsStayAccountScopedAcrossSwitches() {
        val accounts = listOf(account(ACCOUNT_A, ACCOUNT_A_ID), account(ACCOUNT_B, ACCOUNT_B_ID))
        val seeds =
            accountSwitchProfileSeedIds(emptyList(), accounts, targetAccountRef = ACCOUNT_B, includeTargetSelf = true)
        assertTrue("target self-profile must be seeded before frame 1", ACCOUNT_B_ID in seeds)
        assertTrue("other top-bar account must also be seeded", ACCOUNT_A_ID in seeds)

        val fixture =
            NotificationBootstrapTestFixture(
                context = context,
                accounts = accounts,
                emitStartupNotification = false,
            )
        fixture.use {
            val app = fixture.appState
            assertEquals(
                "only actionColors may opt into preservation across interactive switches",
                setOf("action-colors"),
                app.accountScopedCaches.preservedOnInteractiveSwitchNames(),
            )
            app.updateActionColor(BubbleTheme.Light, 0xFF112233L)
            assertEquals(1, app.actionColors.size)
            assertEquals(0xFF112233L, app.actionColorArgb(BubbleTheme.Light, ACCOUNT_A))
            assertNull(
                "actionColors must stay isolated per owning account",
                app.actionColorArgb(BubbleTheme.Light, ACCOUNT_B),
            )
            app.clearCrossAccountCaches(interactiveSwitch = true)
            assertEquals("actionColors must survive interactive signed-in switches", 2, app.actionColors.size)
            app.clearCrossAccountCaches(interactiveSwitch = false)
            assertEquals("non-interactive teardown must clear actionColors", 0, app.actionColors.size)
        }
    }

    /** Retained top-bar avatars use public-profile URLs only and advance only on non-interactive resets. */
    @Test
    fun retainedTopBarAvatarsSurviveInteractiveSwitchAndUseIndependentResetEpoch() {
        val url = "https://example.invalid/b.png"
        val accounts = listOf(account(ACCOUNT_A, ACCOUNT_A_ID), account(ACCOUNT_B, ACCOUNT_B_ID))
        NotificationBootstrapTestFixture(context, accounts = accounts, emitStartupNotification = false).use { fixture ->
            val app = fixture.appState
            val initialResetEpoch = app.retainedTopBarAvatarResetEpoch()
            lateinit var retained: RetainedAccountAvatarPixels
            val image = ImageBitmap(4, 4)
            composeRule.setContent { retained = rememberRetainedAccountAvatarPixels(app) }
            composeRule.waitForIdle()
            composeRule.runOnIdle {
                retained.record(ACCOUNT_B_ID, url, unresolved = false, image = image)
                app.clearCrossAccountCaches(interactiveSwitch = true)
            }
            composeRule.waitForIdle()
            assertEquals(initialResetEpoch, app.retainedTopBarAvatarResetEpoch())
            assertSame(image, retained.imageFor(ACCOUNT_B_ID, url, unresolved = false))

            // Non-interactive profile publication and teardown advance retainedAvatarResetEpoch directly.
            composeRule.runOnIdle { app.profiles.notifyProfilesChanged() }
            composeRule.waitForIdle()
            assertEquals(initialResetEpoch + 1, app.retainedTopBarAvatarResetEpoch())
            assertNull(retained.imageFor(ACCOUNT_B_ID, url, unresolved = false))

            composeRule.runOnIdle {
                retained.record(ACCOUNT_B_ID, url, unresolved = false, image = image)
                app.appLock.updateRequired(true)
            }
            composeRule.waitForIdle()
            assertNull(retained.imageFor(ACCOUNT_B_ID, url, unresolved = false))
            composeRule.runOnIdle {
                app.appLock.updateRequired(false)
                app.clearCrossAccountCaches(interactiveSwitch = false)
            }
            composeRule.waitForIdle()
            assertEquals(initialResetEpoch + 2, app.retainedTopBarAvatarResetEpoch())

            val retainedSource =
                appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/account/RetainedAccountAvatarPixels.kt")
            assertTrue("pictureDomain = AvatarImageLoader.publicProfiles()" in retainedSource)
            assertFalse("storedAvatar" in retainedSource || "contactPicture" in retainedSource)
        }
    }

    /** Closes the fixture and cancels the app's background scopes so foreground work cannot outlive the test. */
    private inline fun <T> NotificationBootstrapTestFixture.useAndCancelAppScopes(block: () -> T): T =
        try {
            use { block() }
        } finally {
            appState.notificationScope.cancel()
            appState.mutationsScope.cancel()
        }

    private companion object {
        const val ACCOUNT_A = "account-a"
        const val ACCOUNT_B = "account-b"
        const val SWITCH_TIMEOUT_MS = 5_000L
        val ACCOUNT_A_ID = "0a".repeat(32)
        val ACCOUNT_B_ID = "0b".repeat(32)

        /** Creates one signed-in local-signing account summary. */
        fun account(
            label: String,
            id: String,
        ) = AccountSummaryFfi(label, id, true, false, false, true, false)

        /** Creates one minimal presented chat row for [accountRef]. */
        fun presentedRow(accountRef: String): PresentedChatRowFfi =
            PresentedChatRowFfi(
                draftVersion = null,
                preview = emptyChatRowPreview(),
                actions = noChatRowActions(),
                row =
                    notificationChatListRow().copy(
                        groupIdHex = (if (accountRef == ACCOUNT_A) "da" else "db").repeat(32),
                        title = "Chat $accountRef",
                        groupName = "Chat $accountRef",
                        conversationKind = ChatConversationKindFfi.GROUP,
                        lastMessage = null,
                    ),
                presentation =
                    ConversationPresentationFfi(
                        title = PresentationTextFfi.Literal("Chat $accountRef"),
                        avatar = SelectedAvatarFfi.Placeholder(accountRef, PresentationSourceFfi.GROUP_FALLBACK),
                        titleSource = PresentationSourceFfi.GROUP,
                        avatarSource = PresentationSourceFfi.GROUP_FALLBACK,
                        peerId = null,
                        resolution = PresentationResolutionFfi.CACHED,
                    ),
                avatarAsset = null,
            )
    }
}
