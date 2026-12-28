package dev.ipf.whitenoise.android.state

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import androidx.compose.runtime.mutableStateOf
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AvatarAcquisitionStateFfi
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.marmotkit.AvatarAvailabilityFfi
import dev.ipf.marmotkit.AvatarBytesFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListAnchorOutcomeFfi
import dev.ipf.marmotkit.ChatListPageDirectionFfi
import dev.ipf.marmotkit.ChatListViewFfi
import dev.ipf.marmotkit.ChatListWindowSnapshotFfi
import dev.ipf.marmotkit.ConversationPresentationFfi
import dev.ipf.marmotkit.LocalCleanupReportFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.PresentationResolutionFfi
import dev.ipf.marmotkit.PresentationSourceFfi
import dev.ipf.marmotkit.PresentationTextFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.marmotkit.SelectedAvatarFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.marmotkit.WipeOutcomeFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.TestMediaDecodeTransport
import dev.ipf.whitenoise.android.notifications.UserEventNotificationGroup
import dev.ipf.whitenoise.android.state.AccountSwitchPreloadPolicy.INTERACTIVE_LOCAL_ROWS
import dev.ipf.whitenoise.android.ui.onboarding.setup.markPendingForAccount
import dev.ipf.whitenoise.android.ui.onboarding.setup.setupSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Hardening regression tests for #5690: complete-window/optimistic capture, T0 picker revisions, post-publish
 * avatar prewarm, inactive wipe eviction, lock/background fences, setup-eligibility fences, and shortcut hide order.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class ShortcutAccountSwitchHardeningTest {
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

    /**
     * Departing capture skips partial/scrolled windows and in-flight local removals, and unwraps optimistic rows
     * to their confirmed baseline.
     */
    @Test
    fun departingCaptureSkipsIncompleteWindowsAndUnwrapsOptimisticRows() =
        runBlocking {
            val rowA = presentedRow(ACCOUNT_A).let { it.copy(row = it.row.copy(unreadCount = 3u)) }
            val optimisticRow = rowA.row.copy(unreadCount = 0u)
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    accounts = listOf(account(ACCOUNT_A, ACCOUNT_A_ID), account(ACCOUNT_B, ACCOUNT_B_ID)),
                    emitStartupNotification = false,
                    onPresentedRows = { label -> listOf(if (label == ACCOUNT_A) rowA else presentedRow(label)) },
                )
            fixture.use {
                fixture.bootstrap()
                val app = fixture.appState
                app.setAppInForeground(true)
                withBoundControllerWindow(app, rowA, hasMoreBefore = false, hasMoreAfter = true) { partialAfter ->
                    app.attachChatsController(partialAfter)
                    app.captureDepartingShortcutAccountSnapshot(ACCOUNT_A)
                    assertEquals(0, app.shortcutSwitchWarmCache.sizeForTest())
                }
                withBoundControllerWindow(app, rowA, hasMoreBefore = true, hasMoreAfter = false) { scrolledBefore ->
                    app.attachChatsController(scrolledBefore)
                    app.captureDepartingShortcutAccountSnapshot(ACCOUNT_A)
                    assertEquals(0, app.shortcutSwitchWarmCache.sizeForTest())
                }
                withBoundControllerWindow(app, rowA, hasMoreBefore = false, hasMoreAfter = false) { complete ->
                    val rowKey = complete.chatRowKey(rowA.row.groupIdHex)
                    complete.optimisticChatListPreviewByGroup[rowKey] =
                        OptimisticChatListPreviewState(baselineRow = rowA.row, baselineActivitySequence = 1uL)
                    complete.chatRowsByGroup[rowKey] = optimisticRow
                    app.attachChatsController(complete)
                    // A newer complete page installed while its rows still prepare avatars leaves the maps behind.
                    val windows = checkNotNull(complete.chatListWindows)
                    val staged = checkNotNull(complete.stagedChatListFrame)
                    assertEquals(windows.currentRevision, staged.revision)
                    complete.stagedChatListFrame = staged.copy(revision = staged.revision - 1)
                    app.captureDepartingShortcutAccountSnapshot(ACCOUNT_A)
                    assertEquals(0, app.shortcutSwitchWarmCache.sizeForTest())
                    complete.stagedChatListFrame = staged
                    // An admitted local chat removal holds this lock until MDK commits or rolls back.
                    app.localGroupDeleteCleanupMutex.withLock {
                        app.captureDepartingShortcutAccountSnapshot(ACCOUNT_A)
                        assertEquals(0, app.shortcutSwitchWarmCache.sizeForTest())
                    }
                    app.captureDepartingShortcutAccountSnapshot(ACCOUNT_A)
                    val plan = interactivePreloadPlan()
                    val captured = checkNotNull(app.takeWarmShortcutAccountSwitchSnapshot(ACCOUNT_A, plan))
                    assertEquals(3uL, captured.rows.single().unreadCount)
                }
            }
        }

    /** Warm snapshots keep capture-time picker revisions so later edits win, and skip uncached profile seeds. */
    @Test
    fun warmSnapshotPreservesCaptureTimePickerRevisionsAndSkipsUncachedProfiles() =
        runBlocking {
            val rowA = presentedRow(ACCOUNT_A)
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    accounts = listOf(account(ACCOUNT_A, ACCOUNT_A_ID), account(ACCOUNT_B, ACCOUNT_B_ID)),
                    emitStartupNotification = false,
                    onPresentedRows = { label -> listOf(if (label == ACCOUNT_A) rowA else presentedRow(label)) },
                )
            fixture.use {
                fixture.bootstrap()
                val app = fixture.appState
                app.setAppInForeground(true)
                val oldProfile = testProfile("Old Name", "https://example.invalid/old.png")
                app.applyAccountSwitchProfileSeed(accountSwitchProfileSeed(ACCOUNT_A_ID, oldProfile, null))
                withBoundControllerWindow(app, rowA, hasMoreBefore = false, hasMoreAfter = false) { controller ->
                    app.attachChatsController(controller)
                    app.captureDepartingShortcutAccountSnapshot(ACCOUNT_A)
                }

                val newProfile = testProfile("New Name", "https://example.invalid/new.png")
                app.applyAccountSwitchProfileSeed(accountSwitchProfileSeed(ACCOUNT_A_ID, newProfile, null))

                val warm = checkNotNull(app.takeWarmShortcutAccountSwitchSnapshot(ACCOUNT_A, interactivePreloadPlan()))
                assertFalse(
                    "uncached profile must not be synthesized with avatarUrl = null",
                    warm.profiles.any { it.accountIdHex == ACCOUNT_B_ID },
                )
                val resolved = app.latestPickerProfiles(warm)
                val updatedSeed = checkNotNull(resolved.profiles.firstOrNull { it.accountIdHex == ACCOUNT_A_ID })
                assertEquals("New Name", updatedSeed.displayName)
                assertEquals("https://example.invalid/new.png", updatedSeed.avatarUrl)
            }
        }

    /** Departing capture keeps resolved preview mentions so switching back restores `@name` on publish (#5792). */
    @Test
    fun departingCaptureRestoresResolvedPreviewMentionsAfterSwitchCacheClear() =
        runBlocking {
            val rowA = withPreviewMention(presentedRow(ACCOUNT_A))
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    accounts = listOf(account(ACCOUNT_A, ACCOUNT_A_ID), account(ACCOUNT_B, ACCOUNT_B_ID)),
                    emitStartupNotification = false,
                    onPresentedRows = { label -> listOf(if (label == ACCOUNT_A) rowA else presentedRow(label)) },
                )
            fixture.use {
                fixture.bootstrap()
                val app = fixture.appState
                app.setAppInForeground(true)
                app.profiles.publishNostrEntityAccountId(PREVIEW_MENTION_NPUB, PREVIEW_MENTION_ID)
                app.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(PREVIEW_MENTION_ID, null, "Mallory", null))
                assertEquals("Mallory", app.mentionDisplayNameFor(ACCOUNT_A, PREVIEW_MENTION_NPUB))
                withBoundControllerWindow(app, rowA, hasMoreBefore = false, hasMoreAfter = false) { controller ->
                    app.attachChatsController(controller)
                    app.captureDepartingShortcutAccountSnapshot(ACCOUNT_A)
                }

                app.clearCrossAccountCaches(interactiveSwitch = true)
                val warm = checkNotNull(app.takeWarmShortcutAccountSwitchSnapshot(ACCOUNT_A, interactivePreloadPlan()))
                app.stageAccountSwitchLocalSnapshot(ACCOUNT_A, switchingAccounts = true, requestGeneration = 0L, warm)
                assertEquals(
                    "switching back must show the mention name on the first frame",
                    "Mallory",
                    app.mentionDisplayNameFor(ACCOUNT_A, PREVIEW_MENTION_NPUB),
                )
            }
        }

    /** Cold interactive switch runs avatar prewarm after publish clears caches so decoded bitmaps survive. */
    @Test
    fun coldInteractiveSwitchAvatarPrewarmRunsAfterPublishAndSurvivesCacheClear() =
        runBlocking {
            val avatarAsset = directAvatarAsset(ACCOUNT_B)
            val rowB = directRowWithAvatar(ACCOUNT_B, avatarAsset)
            val totalReads = AtomicInteger(0)
            val readObservedLifetime = AtomicLong(-1L)
            val publishLifetime = AtomicLong(-1L)
            val readHappened = CountDownLatch(1)
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    accounts = listOf(account(ACCOUNT_A, ACCOUNT_A_ID), account(ACCOUNT_B, ACCOUNT_B_ID)),
                    emitStartupNotification = false,
                    onPresentedRows = { label -> listOf(if (label == ACCOUNT_B) rowB else presentedRow(label)) },
                    onReadAvatarAssets = { accountRef, refs ->
                        if (accountRef == ACCOUNT_B) {
                            totalReads.incrementAndGet()
                            readObservedLifetime.set(AvatarImageLoader.currentCacheLifetime())
                            readHappened.countDown()
                        }
                        refs.map(::storedAvatarBytes)
                    },
                )
            fixture.use {
                fixture.bootstrap()
                val preClearLifetime = AvatarImageLoader.currentCacheLifetime()
                val switched =
                    withTimeout(SWITCH_TIMEOUT_MS) {
                        fixture.appState.setActiveAccount(
                            ACCOUNT_B,
                            preloadPolicy = INTERACTIVE_LOCAL_ROWS,
                            onActivated = { publishLifetime.set(AvatarImageLoader.currentCacheLifetime()) },
                        )
                    }
                assertTrue(switched)
                assertTrue(publishLifetime.get() > preClearLifetime)
                assertTrue(
                    "post-publish avatar prewarm must read target avatar",
                    readHappened.await(3, TimeUnit.SECONDS),
                )
                assertEquals(publishLifetime.get(), readObservedLifetime.get())
                assertEquals(1, totalReads.get())
                val key = checkNotNull(avatarAsset.cacheKey(ACCOUNT_B))
                withTimeout(SWITCH_TIMEOUT_MS) { while (AvatarImageLoader.cachedImage(key) == null) yield() }
                assertNotNull(AvatarImageLoader.cachedImage(key))
            }
        }

    /** Inactive account wipe (retireSession = false) evicts wiped account from warm cache and actionColors only. */
    @Test
    fun inactiveAccountWipeEvictsWarmCacheAndActionColors() =
        runBlocking {
            val unlinkedB = account(ACCOUNT_B, ACCOUNT_B_ID).copy(unlinked = true)
            val accounts = mutableListOf(account(ACCOUNT_A, ACCOUNT_A_ID), unlinkedB)
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    accounts = accounts,
                    emitStartupNotification = false,
                    onPresentedRows = { label -> listOf(presentedRow(label)) },
                    onSignOutAndWipe = { wiped ->
                        accounts.removeAll { it.label == wiped }
                        completedWipeOutcome()
                    },
                )
            fixture.use {
                fixture.bootstrap()
                val app = fixture.appState
                // Foreground reconciliation can suspend on Main while holding the native push sync lock that the
                // wipe takes, so pump the paused looper until the wipe returns, and fail instead of hanging.
                fixture.runOnMainLooperPumping {
                    withTimeout(FIXTURE_AWAIT_TIMEOUT_MS) {
                        app.setAppInForeground(true)
                        assertTrue(app.warmShortcutAccountSnapshot(ACCOUNT_B))
                        assertEquals(1, app.shortcutSwitchWarmCache.sizeForTest())

                        app.updateActionColor(BubbleTheme.Light, 0xFF112233L)
                        app.actionColors.put(
                            AccountActionColorSlot(ACCOUNT_B, BubbleTheme.Light),
                            mutableStateOf(0xFF445566L),
                        )
                        assertEquals(2, app.actionColors.size)

                        assertTrue(app.removeUnlinkedAccount(ACCOUNT_B))
                        assertEquals(ACCOUNT_A, app.activeAccountRef)
                        assertEquals(0, app.shortcutSwitchWarmCache.sizeForTest())
                        assertNull(app.actionColors[AccountActionColorSlot(ACCOUNT_B, BubbleTheme.Light)])
                        assertNotNull(app.actionColors[AccountActionColorSlot(ACCOUNT_A, BubbleTheme.Light)])
                    }
                }
            }
        }

    /** Warm cache clears on background/task-removed and blocks reads or commits when backgrounded or lock-pending. */
    @Test
    fun warmCacheClearsOnBackgroundTaskRemovedAndBlocksWhileLockEvaluationPending() =
        runBlocking {
            val actionDuringRead = AtomicReference<(() -> Unit)?>(null)
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    accounts = listOf(account(ACCOUNT_A, ACCOUNT_A_ID), account(ACCOUNT_B, ACCOUNT_B_ID)),
                    emitStartupNotification = false,
                    onPresentedRows = { label ->
                        actionDuringRead.getAndSet(null)?.invoke()
                        listOf(presentedRow(label))
                    },
                )
            fixture.use {
                fixture.bootstrap()
                val app = fixture.appState
                app.setAppInForeground(true)

                assertTrue(app.warmShortcutAccountSnapshot(ACCOUNT_B))
                app.setAppInForeground(false)
                assertEquals(0, app.shortcutSwitchWarmCache.sizeForTest())
                assertFalse(app.warmShortcutAccountSnapshot(ACCOUNT_B))

                app.setAppInForeground(true)
                assertTrue(app.warmShortcutAccountSnapshot(ACCOUNT_B))
                app.onTaskRemoved()
                assertEquals(0, app.shortcutSwitchWarmCache.sizeForTest())

                app.setAppInForeground(true)
                actionDuringRead.set { app.setAppInForeground(false) }
                assertFalse(app.warmShortcutAccountSnapshot(ACCOUNT_B))
                assertEquals(0, app.shortcutSwitchWarmCache.sizeForTest())

                app.setAppInForeground(true)
                setAppLockEvaluationPending(app.appLock, true)
                assertFalse(app.warmShortcutAccountSnapshot(ACCOUNT_B))
                setAppLockEvaluationPending(app.appLock, false)
                actionDuringRead.set { setAppLockEvaluationPending(app.appLock, true) }
                assertFalse(app.warmShortcutAccountSnapshot(ACCOUNT_B))
                assertEquals(0, app.shortcutSwitchWarmCache.sizeForTest())
                setAppLockEvaluationPending(app.appLock, false)
            }
        }

    /** A real foreground return and an inactive account event independently refill its shortcut snapshot. */
    @Test
    fun returningToForegroundAndInactiveAccountChangesRefillWithoutSwitching() =
        runBlocking {
            val inactiveRow = AtomicReference(presentedRow(ACCOUNT_B))
            val inactiveReads = AtomicInteger()
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    accounts = listOf(account(ACCOUNT_A, ACCOUNT_A_ID), account(ACCOUNT_B, ACCOUNT_B_ID)),
                    emitStartupNotification = false,
                    onPresentedRows = { label ->
                        if (label == ACCOUNT_B) {
                            inactiveReads.incrementAndGet()
                            listOf(inactiveRow.get())
                        } else {
                            listOf(presentedRow(label))
                        }
                    },
                )
            fixture.use {
                fixture.bootstrap()
                val app = fixture.appState
                app.updateQuickAccountSwitching(true)
                app.setAppInForeground(true)
                awaitMainLooper { app.shortcutSwitchWarmCache.sizeForTest() == 1 }
                app.setAppInForeground(false)
                assertEquals(0, app.shortcutSwitchWarmCache.sizeForTest())
                app.setAppInForeground(true)
                awaitMainLooper { app.shortcutSwitchWarmCache.sizeForTest() == 1 }

                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(SHORTCUT_CHANGE_READ_GAP_MS))
                val updated = inactiveRow.updateAndGet { it.copy(row = it.row.copy(unreadCount = 3uL)) }
                app.invalidateShortcutWarmCacheForEvent(
                    MarmotEventFfi.GroupStateUpdated(
                        accountIdHex = ACCOUNT_B_ID,
                        accountLabel = ACCOUNT_B,
                        groupIdHex = updated.row.groupIdHex,
                    ),
                )
                assertEquals(0, app.shortcutSwitchWarmCache.sizeForTest())
                awaitMainLooper { app.shortcutSwitchWarmCache.sizeForTest() == 1 }
                assertEquals(ACCOUNT_A, app.activeAccountRef)
                val readsBeforeSwitch = inactiveReads.get()
                assertTrue(
                    fixture.runOnMainLooperPumping {
                        withTimeout(FIXTURE_AWAIT_TIMEOUT_MS) {
                            app.setActiveAccount(ACCOUNT_B, preloadPolicy = INTERACTIVE_LOCAL_ROWS)
                        }
                    },
                )
                val warmed = checkNotNull(app.consumeAccountSwitchLocalSnapshot(ACCOUNT_B))
                assertEquals(3uL, warmed.rows.single().unreadCount)
                assertEquals(readsBeforeSwitch, inactiveReads.get())
            }
        }

    /** Setup eligibility aligns label/id keys and rejects stale acceptAccounts after a newer invalidation. */
    @Test
    fun setupEligibilityAlignsLabelIdKeysAndRejectsStaleAcceptAccounts() =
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
                val app = fixture.appState
                val runtime = app.marmot()
                val eligibility = app.accountSetup.eligibilityState
                assertTrue(eligibility.isConfirmedReady(ACCOUNT_B, app.runtimeGeneration, runtime))

                app.accountSetup.markPendingForAccount(ACCOUNT_B_ID)
                assertFalse(app.accountSetup.eligible(account(ACCOUNT_B, ACCOUNT_B_ID)))
                recoveryReads.set(0)
                snapshotReads.set(0)
                assertFalse(app.accountSetup.routeIfPending(ACCOUNT_B, allowConfirmedReadyFastPath = true))
                assertEquals(1, recoveryReads.get())
                assertEquals(1, snapshotReads.get())

                val staleReady = app.accountSetup.accountsState(app.accounts)
                app.accountSetup.markPendingForAccount(ACCOUNT_B)
                app.accountSetup.acceptAccounts(staleReady)
                assertFalse(app.accountSetup.eligible(account(ACCOUNT_B, ACCOUNT_B_ID)))
                assertFalse(eligibility.isConfirmedReady(ACCOUNT_B, app.runtimeGeneration, runtime))
            }
        }

    /** begin() withdraws confirmedReady before persisting an onboarding checkpoint even if cancelled immediately. */
    @Test
    fun setupBeginInvalidatesConfirmedReadyBeforeCheckpointPersistence() =
        runBlocking {
            val observedReadyDuringBegin = AtomicBoolean(true)
            lateinit var appRef: WhiteNoiseAppState
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    accounts = listOf(account(ACCOUNT_A, ACCOUNT_A_ID), account(ACCOUNT_B, ACCOUNT_B_ID)),
                    emitStartupNotification = false,
                    onBeginOnboarding = {
                        observedReadyDuringBegin.set(
                            appRef.accountSetup.eligibilityState.isConfirmedReady(
                                ACCOUNT_B,
                                appRef.runtimeGeneration,
                                appRef.marmot(),
                            ),
                        )
                        throw CancellationException("cancelled after checkpoint persistence")
                    },
                    onPresentedRows = { label -> listOf(presentedRow(label)) },
                )
            fixture.use {
                fixture.bootstrap()
                val app = fixture.appState
                appRef = app
                val eligibility = app.accountSetup.eligibilityState
                assertTrue(eligibility.isConfirmedReady(ACCOUNT_B, app.runtimeGeneration, app.marmot()))

                val caught = runCatching { app.accountSetup.begin("nsec1test") }.exceptionOrNull()
                assertTrue(caught is CancellationException)
                assertFalse(observedReadyDuringBegin.get())
                assertFalse(eligibility.isConfirmedReady(ACCOUNT_B, app.runtimeGeneration, app.marmot()))
            }
        }

    /** A begin() cancelled while MDK persists the checkpoint still publishes the returned account as pending. */
    @Test
    fun setupBeginCancelledDuringCheckpointPersistenceStillMarksPending() =
        runBlocking {
            val beginEntered = CountDownLatch(1)
            val allowBeginReturn = CountDownLatch(1)
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    accounts = listOf(account(ACCOUNT_A, ACCOUNT_A_ID), account(ACCOUNT_B, ACCOUNT_B_ID)),
                    emitStartupNotification = false,
                    onBeginOnboarding = {
                        beginEntered.countDown()
                        check(allowBeginReturn.await(2, TimeUnit.SECONDS)) { "begin was never released" }
                        setupSnapshot().copy(accountIdHex = ACCOUNT_B_ID)
                    },
                    onPresentedRows = { label -> listOf(presentedRow(label)) },
                )
            fixture.use {
                fixture.bootstrap()
                val app = fixture.appState
                assertTrue(app.accountSetup.eligible(account(ACCOUNT_B, ACCOUNT_B_ID)))

                val job = launch { runCatching { app.accountSetup.begin("nsec1test") } }
                assertTrue(withContext(Dispatchers.IO) { beginEntered.await(2, TimeUnit.SECONDS) })
                job.cancel()
                allowBeginReturn.countDown()
                withTimeout(2_000) { job.join() }
                assertFalse(app.accountSetup.eligible(account(ACCOUNT_B, ACCOUNT_B_ID)))
            }
        }

    /** scheduleHidePreviousAccountShortcuts waits for a cancelled publish job to finish before invoking hide(). */
    @Test
    fun scheduleHidePreviousAccountShortcutsJoinsCancelledPublishBeforeHiding() =
        runBlocking {
            val publishStarted = CountDownLatch(1)
            val allowPublishExit = CountDownLatch(1)
            val publishExited = AtomicBoolean(false)
            val hideSawPublishExited = AtomicBoolean(false)
            val hideRan = CountDownLatch(1)
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    accounts = listOf(account(ACCOUNT_A, ACCOUNT_A_ID), account(ACCOUNT_B, ACCOUNT_B_ID)),
                    emitStartupNotification = false,
                )
            fixture.use {
                fixture.bootstrap()
                val app = fixture.appState
                app.shortcuts.shareShortcutPublishJob =
                    app.mutationsScope.launch(Dispatchers.IO) {
                        publishStarted.countDown()
                        try {
                            awaitCancellation()
                        } finally {
                            check(allowPublishExit.await(5, TimeUnit.SECONDS))
                            publishExited.set(true)
                        }
                    }
                assertTrue(publishStarted.await(2, TimeUnit.SECONDS))
                app.shortcuts.hideShortcutsActionForTest = {
                    hideSawPublishExited.set(publishExited.get())
                    hideRan.countDown()
                }
                try {
                    app.shortcuts.scheduleHidePreviousAccountShortcuts {}
                    assertFalse(hideRan.await(150, TimeUnit.MILLISECONDS))
                    allowPublishExit.countDown()
                    assertTrue(hideRan.await(2, TimeUnit.SECONDS))
                    assertTrue(hideSawPublishExited.get())
                } finally {
                    allowPublishExit.countDown()
                }
            }
        }

    /** A departing-account hide waits for a Direct Share write already holding the publication lock. */
    @Test
    fun scheduleHidePreviousAccountShortcutsWaitsForAdmittedDirectShareWrite() =
        runBlocking {
            val writeHoldsLock = CountDownLatch(1)
            val releaseWrite = CountDownLatch(1)
            val writeFinished = AtomicBoolean(false)
            val hideSawWriteFinished = AtomicBoolean(false)
            val hideRan = CountDownLatch(1)
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    accounts = listOf(account(ACCOUNT_A, ACCOUNT_A_ID), account(ACCOUNT_B, ACCOUNT_B_ID)),
                    emitStartupNotification = false,
                )
            fixture.use {
                fixture.bootstrap()
                val app = fixture.appState
                val write =
                    Thread {
                        synchronized(UserEventNotificationGroup.mutationLock) {
                            writeHoldsLock.countDown()
                            check(releaseWrite.await(5, TimeUnit.SECONDS))
                            writeFinished.set(true)
                        }
                    }.apply { start() }
                assertTrue(writeHoldsLock.await(2, TimeUnit.SECONDS))
                app.shortcuts.hideShortcutsActionForTest = {
                    hideSawWriteFinished.set(writeFinished.get())
                    hideRan.countDown()
                }
                try {
                    app.shortcuts.scheduleHidePreviousAccountShortcuts {}
                    assertFalse(hideRan.await(150, TimeUnit.MILLISECONDS))
                    releaseWrite.countDown()
                    assertTrue(hideRan.await(2, TimeUnit.SECONDS))
                    assertTrue(hideSawWriteFinished.get())
                } finally {
                    releaseWrite.countDown()
                    write.join(2_000)
                }
            }
        }

    /** Binds a [ChatsController] with a live [ChatListWindowSet] reporting [hasMoreBefore]/[hasMoreAfter]. */
    private suspend fun CoroutineScope.withBoundControllerWindow(
        app: WhiteNoiseAppState,
        row: PresentedChatRowFfi,
        hasMoreBefore: Boolean,
        hasMoreAfter: Boolean,
        block: suspend (ChatsController) -> Unit,
    ) {
        val snapshot =
            ChatListWindowSnapshotFfi(
                subscriptionGeneration = "gen-1",
                sequence = 1uL,
                view = ChatListViewFfi.CHATS,
                rows = listOf(row),
                hasMoreBefore = hasMoreBefore,
                hasMoreAfter = hasMoreAfter,
                anchor = ChatListAnchorOutcomeFfi.Top,
            )
        app.liveSubscriptionOverrides.chatList = liveWindowSubscriptions(snapshot)
        val controller = ChatsController(app, ACCOUNT_A, { Long.MAX_VALUE }) { _, _ -> emptyList() }
        val bindJob = launch { controller.bind(ACCOUNT_A) }
        try {
            withTimeout(SWITCH_TIMEOUT_MS) {
                while (!controller.hasLoadedLocalSnapshot || controller.chatListWindows == null) yield()
            }
            block(controller)
        } finally {
            bindJob.cancel()
            controller.onCleared()
        }
    }

    /** Builds fake live subscriptions that serve [snapshot] for `CHATS` and empty complete frames for other views. */
    private fun liveWindowSubscriptions(snapshot: ChatListWindowSnapshotFfi): ChatListLiveSubscriptions =
        ChatListLiveSubscriptions(
            openChatListWindow = { _, view ->
                object : ChatListWindowHandle {
                    private var sent = false

                    override fun snapshot(): ChatListWindowSnapshotFfi? =
                        if (sent) {
                            null
                        } else {
                            sent = true
                            if (view == ChatListViewFfi.CHATS) {
                                snapshot
                            } else {
                                snapshot.copy(
                                    view = view,
                                    rows = emptyList(),
                                    hasMoreBefore = false,
                                    hasMoreAfter = false,
                                )
                            }
                        }

                    override suspend fun next(): ChatListWindowSnapshotFfi? = awaitCancellation()

                    override suspend fun page(
                        sequence: ULong,
                        direction: ChatListPageDirectionFfi,
                        count: UInt,
                    ): ChatListWindowSnapshotFfi = snapshot

                    override suspend fun setVisibleAnchor(
                        sequence: ULong,
                        groupIdHex: String,
                    ): ChatListWindowSnapshotFfi = snapshot

                    override suspend fun returnToTop(sequence: ULong): ChatListWindowSnapshotFfi = snapshot

                    override fun close() = Unit
                }
            },
            openChats = { _, _ ->
                object : ChatsSubscriptionHandle {
                    override fun snapshot(): List<AppGroupRecordFfi> = emptyList()

                    override suspend fun next(): AppGroupRecordFfi? = awaitCancellation()

                    override fun close() = Unit
                }
            },
        )

    /** Sets [AppLockController.evaluationPending] deterministically without racing background IO probes. */
    private fun setAppLockEvaluationPending(
        appLock: AppLockController,
        pending: Boolean,
    ) {
        AppLockController::class.java
            .getDeclaredMethod("setEvaluationPending", Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }
            .invoke(appLock, pending)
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

        /** Returns the standard interactive local-rows preload plan for switching accounts. */
        fun interactivePreloadPlan(): AccountSwitchPreloadPlan =
            accountSwitchPreloadPlan(
                switchingAccounts = true,
                activationStillWanted = true,
                preloadPolicy = INTERACTIVE_LOCAL_ROWS,
            )

        /** Creates one profile metadata entry with [name] and [picture]. */
        fun testProfile(
            name: String,
            picture: String,
        ) = UserProfileMetadataFfi(
            name = name,
            displayName = name,
            about = null,
            picture = picture,
            banner = null,
            nip05 = null,
            lud16 = null,
        )

        /** Creates one completed native wipe outcome. */
        fun completedWipeOutcome() =
            WipeOutcomeFfi(
                groupsLeft = 0u,
                groupLeaveFailures = emptyList(),
                keyPackagesDeleted = 1u,
                keyPackageFailures = emptyList(),
                localCleanup = LocalCleanupReportFfi(completed = true, reason = null),
                groupsLeftToSiblings = 0u,
                siblingsNotReached = false,
            )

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

        /** Creates one stored peer avatar asset for [accountRef]. */
        fun directAvatarAsset(accountRef: String) =
            AvatarAssetFfi(
                "peer-$accountRef",
                "stored-$accountRef",
                AvatarAvailabilityFfi.READY,
                AvatarAcquisitionStateFfi.IDLE,
                1uL,
                1_024uL,
            )

        /** Creates one direct-chat row with [avatarAsset] selected. */
        fun directRowWithAvatar(
            accountRef: String,
            avatarAsset: AvatarAssetFfi,
        ): PresentedChatRowFfi =
            presentedRow(accountRef).copy(
                row =
                    presentedRow(accountRef).row.copy(
                        conversationKind = ChatConversationKindFfi.DIRECT,
                        title = "",
                        groupName = "",
                    ),
                presentation =
                    ConversationPresentationFfi(
                        title = PresentationTextFfi.Literal("Peer $accountRef"),
                        avatar = SelectedAvatarFfi.RemoteImage("https://example.invalid/$accountRef.png", accountRef),
                        titleSource = PresentationSourceFfi.PEER_PROFILE,
                        avatarSource = PresentationSourceFfi.PEER_PROFILE,
                        peerId = "peer-$accountRef",
                        resolution = PresentationResolutionFfi.CACHED,
                    ),
                avatarAsset = avatarAsset,
            )

        /** Small opaque PNG bytes for stored avatar decode tests. */
        fun storedAvatarBytes(reference: String): AvatarBytesFfi {
            val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }
            val bytes =
                ByteArrayOutputStream().use { out ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                    out.toByteArray()
                }
            return AvatarBytesFfi(
                reference,
                AvatarAvailabilityFfi.READY,
                1uL,
                1_024uL,
                false,
                bytes,
                "image/png",
                32u,
                32u,
            )
        }
    }
}
