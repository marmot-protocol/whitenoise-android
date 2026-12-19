package dev.ipf.whitenoise.android.notifications

import android.app.Notification
import android.app.NotificationManager
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker.Result
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.marmotkit.SendMaintenanceDispositionFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.audio.awaitCondition
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestDraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.NotificationBootstrapTestFixture
import dev.ipf.whitenoise.android.state.StartupNotificationRowPrefetch
import dev.ipf.whitenoise.android.state.advanceLocalDeleteTestRuntime
import dev.ipf.whitenoise.android.state.canQueueMediaForAccount
import dev.ipf.whitenoise.android.state.consumeStartupNotificationRowPrefetch
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.ensureNotificationActionRuntimeReady
import dev.ipf.whitenoise.android.state.localTimelineMessage
import dev.ipf.whitenoise.android.state.mediaUploadSessionEpoch
import dev.ipf.whitenoise.android.state.mediaUploadSessionStillCurrent
import dev.ipf.whitenoise.android.state.stateBChatRow
import dev.ipf.whitenoise.android.state.timelineAppMessage
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.conversation.ConversationScrollSnapshot
import dev.ipf.whitenoise.android.ui.conversation.conversationScrollKey
import dev.ipf.whitenoise.android.ui.navigation.ConversationOpenContext
import dev.ipf.whitenoise.android.ui.navigation.MainShellProcessState
import dev.ipf.whitenoise.android.ui.navigation.ShellNavEvent
import dev.ipf.whitenoise.android.ui.navigation.ShellRoute
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.spec.SecretKeySpec

/**
 * Invariant gate for #5691:
 * - Cross-account early-opened notification [ConversationController] survives owner replacement and the
 *   activation `mediaUploadSessionEpoch` bump, while other-account controllers and later session bumps clear.
 * - Cold-start message notifications prefetch `chatListRow` beside `Marmot.start()` and consume it once.
 * - Warm notification quick actions skip `refreshLocalNotificationSettings()` FFI and push-wake drains.
 * - [NotificationReactionWorker] fallback cleanup checks once without sleeping when the card is already gone.
 * - [NotificationActionReceiver] validates HMAC tokens off Main and Mark read dismisses only its card after
 *   durable enqueue without disturbing sibling cards in the shade.
 * - [PinnedConversationTokens.create] reuses one instance per `applicationContext` and key provider.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = dev.ipf.whitenoise.android.WorkerHostTestApplication::class)
class NotificationOpenAndActionPerfCoverageTest {
    private lateinit var application: WhiteNoiseApplication
    private lateinit var cipher: NotificationReplyCipher

    @Before
    fun setUp() {
        application = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(application)
        cipher = seedNotificationReplyCipherForTests()
        application.appState.setAppLockScreenVisibleForTest(false)
        PinnedConversationTokens.clearCacheForTest()
    }

    @After
    fun tearDown() {
        setPinnedConversationTestKey(null)
        PinnedConversationTokens.clearCacheForTest()
    }

    /**
     * (a) Cross-account early-open ConversationController and its scroll snapshot survive both
     * chatsController() owner replacement and activation's mediaUploadSessionEpoch bump, while
     * other-account controllers and subsequent session bumps are cleared.
     */
    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun crossAccountEarlyOpenControllerSurvivesOwnerReplacementAndActivationEpochBump() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val state = twoAccountAppState()
            val process = MainShellProcessState(state)
            try {
                val gen = state.runtimeGeneration
                process.chatsController(ACCOUNT_A, gen)
                val groupA = conversationTimelineTestGroup().copy(groupIdHex = GROUP_A)
                val groupB = conversationTimelineTestGroup().copy(groupIdHex = GROUP_B)
                val controllerA = getOrCreateController(process, state, ACCOUNT_A, gen, groupA)
                val priorOptimistic = localTimelineMessage(timelineAppMessage("prior-a"))
                controllerA.optimisticMessages[priorOptimistic.id] = priorOptimistic
                val scrollKeyA = conversationScrollKey(ACCOUNT_A, GROUP_A)
                val scrollKeyB = conversationScrollKey(ACCOUNT_B, GROUP_B)
                val scrollB = ConversationScrollSnapshot(4, 12, "msg:b", "b".repeat(64))
                process.conversationScrollSnapshots[scrollKeyA] =
                    ConversationScrollSnapshot(1, 0, "msg:a", "a".repeat(64))
                process.conversationScrollSnapshots[scrollKeyB] = scrollB

                val earlyOpen =
                    ConversationOpenContext(pinnedAccountRef = ACCOUNT_B, notificationRouteTraceRequestId = 77L)
                val earlyRoute =
                    ShellRoute.Conversation(ACCOUNT_B, GROUP_B, earlyOpen, ChatListItem(groupB, null, null, 2, null))
                process.shellNavigator.dispatch(ShellNavEvent.CommitNotificationRoute(earlyRoute))
                val earlyControllerB = getOrCreateController(process, state, ACCOUNT_B, gen, groupB)
                val earlyEpochBeforeActivation = earlyControllerB.mediaUploadSessionEpoch

                state.switchMediaSessionForTest(ACCOUNT_B)
                process.chatsController(ACCOUNT_B, gen)

                assertSame(earlyControllerB, getOrCreateController(process, state, ACCOUNT_B, gen, groupB))
                assertEquals(earlyEpochBeforeActivation + 1L, earlyControllerB.mediaUploadSessionEpoch)
                assertEquals(state.mediaUploadSessionEpoch(), earlyControllerB.mediaUploadSessionEpoch)
                assertTrue(earlyControllerB.canQueueMediaForAccount(ACCOUNT_B) { true })
                assertTrue(earlyControllerB.mediaUploadSessionStillCurrent(ACCOUNT_B))
                assertTrue(controllerA.optimisticMessages.isEmpty())
                assertNotSame(controllerA.optimisticMessages, state.optimisticMessages(ACCOUNT_A, GROUP_A))
                assertSame(state.optimisticMessages(ACCOUNT_B, GROUP_B), earlyControllerB.optimisticMessages)
                assertSame(state.retainedMediaUploads(ACCOUNT_B, GROUP_B), earlyControllerB.retainedMediaUploads)
                assertEquals(scrollB, process.conversationScrollSnapshots[scrollKeyB])
                assertNull(process.conversationScrollSnapshots[scrollKeyA])
                assertNotSame(controllerA, getOrCreateController(process, state, ACCOUNT_A, gen, groupA))

                // A later session bump after the early-open handoff landed must still wipe and clear controllers.
                val targetOptimistic = localTimelineMessage(timelineAppMessage("target-b"))
                earlyControllerB.optimisticMessages[targetOptimistic.id] = targetOptimistic
                state.switchMediaSessionForTest(ACCOUNT_B)
                assertTrue(earlyControllerB.optimisticMessages.isEmpty())
                assertNotSame(state.optimisticMessages(ACCOUNT_B, GROUP_B), earlyControllerB.optimisticMessages)
                assertNotSame(earlyControllerB, getOrCreateController(process, state, ACCOUNT_B, gen, groupB))
            } finally {
                try {
                    process.release()
                } finally {
                    Dispatchers.resetMain()
                }
            }
        }

    /** Creates an app state seeded with [ACCOUNT_A] active and [ACCOUNT_B] available for cross-account switches. */
    private fun twoAccountAppState() =
        listOf(accountSummary(ACCOUNT_A, "a"), accountSummary(ACCOUNT_B, "b")).let { accounts ->
            UiOtherFixtures.appState(
                application,
                ACCOUNT_A,
                accounts = accounts,
                accountIdHexResolver = { ref -> accounts.firstOrNull { it.label == ref }?.accountIdHex },
                draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
            )
        }

    /** Creates or reuses a conversation controller in [process] for [accountRef] and [group]. */
    private fun getOrCreateController(
        process: MainShellProcessState,
        state: dev.ipf.whitenoise.android.state.WhiteNoiseAppState,
        accountRef: String,
        runtimeGeneration: Int,
        group: dev.ipf.marmotkit.AppGroupRecordFfi,
    ): ConversationController =
        process.conversationController(group.groupIdHex, accountRef, runtimeGeneration, 0) {
            val memberId = state.accounts.first { it.label == accountRef }.accountIdHex
            ConversationController(
                state,
                group,
                initialMemberSnapshot =
                    GroupMemberSnapshot(
                        listOf(AppGroupMemberRecordFfi(memberIdHex = memberId, account = accountRef, local = true)),
                    ),
                accountRefOverride = accountRef.takeIf { it != state.activeAccountRef },
            ).apply { membersVerified = true }
        }

    /**
     * (b) An eligible cold-start message notification prefetches `chatListRow` beside `Marmot.start()`
     * and `loadNotificationChatListItem` consumes it once without a second native read.
     */
    @Test
    fun coldStartNotificationTargetPrefetchesChatListRowBesideStartAndConsumesOnce() =
        runBlocking {
            val prefetched = CompletableDeferred<Pair<String, String>>()
            val row = stableGroupRow("Prefetched")
            twoAccountFixture(blockStart = true) { accountRef, groupIdHex ->
                prefetched.complete(accountRef to groupIdHex)
                row.takeIf { accountRef == ACCOUNT_B && groupIdHex.equals(GROUP_B, ignoreCase = true) }
            }.use { fixture ->
                fixture.appState.notificationOpenPriority.beginRoute(
                    requestId = 91L,
                    target = NotificationTarget(ACCOUNT_B, GROUP_B, MESSAGE_HEX, NotificationTargetKind.MESSAGE),
                    stageColdStart = true,
                )
                val bootstrap = async { fixture.bootstrap() }
                try {
                    assertEquals(ACCOUNT_B to GROUP_B, withTimeout(5_000) { prefetched.await() })
                    assertEquals(AppPhase.Bootstrapping, fixture.appState.phase)
                    assertEquals(1, fixture.chatListRowCalls.get())
                } finally {
                    fixture.allowRuntimeStart()
                }
                bootstrap.await()
                val appState = fixture.appState
                assertEquals(AppPhase.Ready, appState.phase)
                assertEquals(ACCOUNT_B, appState.activeAccountRef)
                assertEquals(GROUP_B, appState.loadNotificationChatListItem(ACCOUNT_B, GROUP_B).group.groupIdHex)
                assertEquals(1, fixture.chatListRowCalls.get())
                assertEquals(GROUP_B, appState.preloadNotificationChatListItem(ACCOUNT_B, GROUP_B).group.groupIdHex)
                assertEquals(2, fixture.chatListRowCalls.get())
            }
        }

    /**
     * (c) Warm quick-action runtime readiness returns immediately without blocking on
     * `refreshLocalNotificationSettings()` FFI, while a cold unbootstrapped app still boots.
     */
    @Test
    fun warmQuickActionRuntimeReadySkipsNotificationSettingsFfi() =
        runBlocking {
            val settingsReads = AtomicInteger(0)
            val fixture =
                NotificationBootstrapTestFixture(
                    context = application,
                    accounts = listOf(accountSummary(ACCOUNT_A, "a")),
                    onNotificationSettings = { accountRef ->
                        settingsReads.incrementAndGet()
                        dev.ipf.marmotkit.NotificationSettingsFfi(
                            accountRef = accountRef,
                            accountIdHex = "a".repeat(64),
                            localNotificationsEnabled = true,
                            nativePushEnabled = false,
                        )
                    },
                )
            fixture.use {
                // Cold call must still bootstrap.
                pumpingMainLooper { fixture.appState.ensureNotificationActionRuntimeReady() }
                assertTrue(fixture.appState.bootstrapCompleted)
                val baselineSettingsReads = settingsReads.get()

                // Warm call returns immediately without reading notification settings over FFI.
                fixture.appState.ensureNotificationActionRuntimeReady()
                assertEquals(baselineSettingsReads, settingsReads.get())
            }
        }

    /**
     * (d) Reaction worker fallback cleanup checks once and does not sleep 500ms retrying when the
     * receiver has already dismissed the card.
     */
    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun reactionWorkerFallbackDismissalDoesNotSleepOrRetryWhenCardIsAlreadyDismissed() =
        runTest {
            val action = testNotificationAction(NotificationActionKind.REACT)
            val beforeVirtualMs = currentTime
            dismissReactedNotification(
                presenter = LocalNotificationPresenter(application),
                action = action,
                reaction = "👍",
                dismissalBaselineMs = 1_000L,
                restoreAttempts = 1,
            )
            assertEquals("absent card fallback must not sleep between retries", 0L, currentTime - beforeVirtualMs)

            // Also verify the full worker path finishes cleanly without sleeping on an already-dismissed card.
            val fixture =
                NotificationBootstrapTestFixture(
                    context = application,
                    accounts = listOf(accountSummary(action.target.accountRef, "a")),
                    onReactToMessage = {
                        SendSummaryFfi(
                            published = 1u,
                            messageIds = listOf("ab".repeat(32)),
                            acceptDisposition = SendAcceptDispositionFfi.PUBLISHED,
                            maintenanceDisposition = SendMaintenanceDispositionFfi.READY,
                        )
                    },
                )
            fixture.use {
                fixture.bootstrap()
                val workId = UUID.randomUUID()
                val workerContext = NotificationWorkerTestApplication(application, fixture.appState)
                val worker =
                    TestListenableWorkerBuilder
                        .from<NotificationReactionWorker>(workerContext, NotificationReactionWorker::class.java)
                        .setId(workId)
                        .setInputData(
                            NotificationReactionWorker.reactionInputData(
                                action = action,
                                encryptedReaction = cipher.encrypt("👍", workId, action),
                                actionStartedAtMs = System.currentTimeMillis(),
                            ),
                        ).build()
                val startedNs = System.nanoTime()
                val result = pumpingMainLooper { worker.doWork() }
                val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
                assertEquals(Result.success(), result)
                assertTrue(
                    "worker fallback must not stall for 500ms retrying an absent card (took ${elapsedMs}ms)",
                    elapsedMs < 400L,
                )
            }
        }

    /**
     * (e1) NotificationActionReceiver validates action tokens off Main and finishes PendingResult
     * even when verification rejects the broadcast.
     */
    @Test
    fun receiverValidatesTokensOffMainAndFinishesOnRejection() =
        runBlocking {
            val receiver = NotificationActionReceiver()
            val action = testNotificationAction(NotificationActionKind.MARK_READ)
            val parsedOnMain = AtomicBoolean(true)
            val finished = AtomicInteger(0)
            val dispatched = AtomicBoolean(false)

            receiver.launchInboundActionOrchestration(
                appContext = application,
                intent = signedActionIntent(action),
                finish = { finished.incrementAndGet() },
                parseAction = { _, _ ->
                    parsedOnMain.set(Looper.myLooper() == Looper.getMainLooper())
                    null
                },
                dispatchAction = { dispatched.set(true) },
            )
            awaitCondition("rejected off-main parse must still finish PendingResult") { finished.get() == 1 }
            assertFalse("token validation must execute off Main", parsedOnMain.get())
            assertFalse("rejected action must not dispatch", dispatched.get())
        }

    /**
     * (e2) Mark read never dismisses on enqueue failure, and on durable enqueue success dismisses
     * only the acted-on card promptly while keeping sibling cards visible in the shade.
     */
    @Test
    fun markReadDismissesOnlyTargetCardAfterDurableEnqueue() =
        runBlocking {
            val receiver = NotificationActionReceiver()
            val action = testNotificationAction(NotificationActionKind.MARK_READ)
            val dismissedOnFailure = AtomicBoolean(false)
            assertEquals(
                NotificationMarkReadSubmissionOutcome.PersistenceFailed,
                submitNotificationMarkRead(
                    action = action,
                    actionStartedAtMs = 1_000L,
                    notificationActionsAllowed = { true },
                    enqueueMarkRead = { _, _ -> false },
                    dismissNotification = { _, _ -> dismissedOnFailure.set(true) },
                ),
            )
            assertFalse(dismissedOnFailure.get())

            val manager = application.getSystemService(NotificationManager::class.java)
            val otherTag = "other-account|${"ff".repeat(32)}"
            val otherId = action.notificationId + 1
            val card = buildCard(action.target.messageIdHex.orEmpty())
            manager.notify(action.notificationTag, action.notificationId, card)
            manager.notify(otherTag, otherId, buildCard("ee".repeat(32)))

            val markReadFinished = AtomicInteger(0)
            val parsedOffMain = AtomicReference<Boolean?>(null)
            receiver.launchInboundActionOrchestration(
                appContext = application,
                intent = signedActionIntent(action),
                finish = { markReadFinished.incrementAndGet() },
                parseAction = { ctx, inbound ->
                    parsedOffMain.set(Looper.myLooper() != Looper.getMainLooper())
                    val tokens = NotificationTapTokens.create(ctx)
                    NotificationActions.parse(inbound, tokens::isValidAction)
                },
                deviceLocked = { false },
            )
            awaitCondition("mark-read orchestration must finish") {
                shadowOf(Looper.getMainLooper()).idle()
                markReadFinished.get() == 1
            }
            assertEquals(true, parsedOffMain.get())
            val activeTags = manager.activeNotifications.map { it.tag to it.id }.toSet()
            assertFalse(
                "acted-on card must be dismissed promptly after durable enqueue",
                (action.notificationTag to action.notificationId) in activeTags,
            )
            assertTrue("other conversation card must remain visible in the shade", (otherTag to otherId) in activeTags)
        }

    /**
     * (f) PinnedConversationTokens.create(context) reuses one cached instance per applicationContext
     * and invalidates when the key provider changes or cache is cleared for tests.
     */
    @Test
    fun pinnedConversationTokensReusesInstancePerApplicationContext() {
        val first = PinnedConversationTokens.create(application)
        val second = PinnedConversationTokens.create(application)
        val wrapped = PinnedConversationTokens.create(ContextWrapper(application))
        assertSame(first, second)
        assertSame(first, wrapped)

        setPinnedConversationTestKey(SecretKeySpec(ByteArray(32) { 7 }, "AES"))
        val afterProviderChange = PinnedConversationTokens.create(application)
        assertNotSame(first, afterProviderChange)
        assertSame(afterProviderChange, PinnedConversationTokens.create(application))

        PinnedConversationTokens.clearCacheForTest()
        assertNotSame(afterProviderChange, PinnedConversationTokens.create(application))
    }

    /**
     * (g) One shared broadcast deadline covers token validation and dispatch: a verifier blocked
     * past the deadline still finishes PendingResult once on expiry and never dispatches later.
     */
    @Test
    fun blockedTokenValidationFinishesOnceAtDeadlineAndNeverDispatches() =
        runBlocking {
            val receiver = NotificationActionReceiver()
            val action = testNotificationAction(NotificationActionKind.MARK_READ)
            val enteredParse = CountDownLatch(1)
            val releaseParse = CountDownLatch(1)
            val finishes = AtomicInteger(0)
            val dispatched = AtomicBoolean(false)

            receiver.launchInboundActionOrchestration(
                appContext = application,
                intent = signedActionIntent(action),
                finish = { finishes.incrementAndGet() },
                budgetMs = 60L,
                parseAction = { _, _ ->
                    enteredParse.countDown()
                    releaseParse.await(5, TimeUnit.SECONDS)
                    action
                },
                dispatchAction = { dispatched.set(true) },
            )
            assertTrue(enteredParse.await(2, TimeUnit.SECONDS))
            awaitCondition("expired blocked token verification must finish PendingResult once") {
                finishes.get() == 1
            }
            releaseParse.countDown()
            delay(80L)
            assertEquals("finish must still be invoked exactly once after late unblock", 1, finishes.get())
            assertFalse("action dispatch must never run after deadline expiry", dispatched.get())
        }

    /**
     * (h) An unrelated media-session reset while pinned (without a chatsController owner-replacement
     * transition) clears both the pinned ConversationController and its pending camera capture files.
     */
    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun unrelatedMediaSessionResetWhilePinnedClearsControllerAndPendingCaptures() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val state = twoAccountAppState()
            val process = MainShellProcessState(state)
            val captureFile = File.createTempFile("pinned-reset-", ".jpg", application.cacheDir)
            try {
                val gen = state.runtimeGeneration
                process.chatsController(ACCOUNT_A, gen)
                val groupB = conversationTimelineTestGroup().copy(groupIdHex = GROUP_B)
                val earlyOpen =
                    ConversationOpenContext(pinnedAccountRef = ACCOUNT_B, notificationRouteTraceRequestId = 88L)
                val earlyRoute =
                    ShellRoute.Conversation(ACCOUNT_B, GROUP_B, earlyOpen, ChatListItem(groupB, null, null, 2, null))
                process.shellNavigator.dispatch(ShellNavEvent.CommitNotificationRoute(earlyRoute))
                val earlyControllerB = getOrCreateController(process, state, ACCOUNT_B, gen, groupB)
                process.pendingCameraCaptureFiles.hold(
                    captureFile,
                    Uri.fromFile(captureFile),
                    "$ACCOUNT_B:$GROUP_B",
                )

                // Advance mediaUploadSessionEpoch without a chatsController() activation replacement.
                state.switchMediaSessionForTest(null)
                assertNotSame(earlyControllerB, getOrCreateController(process, state, ACCOUNT_B, gen, groupB))
                assertFalse("unrelated media session reset must release pending capture files", captureFile.exists())
            } finally {
                captureFile.delete()
                try {
                    process.release()
                } finally {
                    Dispatchers.resetMain()
                }
            }
        }

    /**
     * (i) Replacing the runtime generation while a consumer is suspended awaiting a prefetched
     * notification row discards the stale row when the old deferred later completes.
     */
    @Test
    fun runtimeReplacementWhileAwaitingNotificationRowPrefetchDiscardsStaleRow() =
        runBlocking {
            val row = stableGroupRow("Stale")
            twoAccountFixture().use { fixture ->
                fixture.bootstrap()
                val oldDeferred = CompletableDeferred<ChatListRowFfi?>()
                val oldRuntime = checkNotNull(fixture.appState.marmotOrNull())
                val oldGen = fixture.appState.runtimeGeneration
                fixture.appState.accountSwitchHandoff.startupNotificationRowPrefetch.replace(
                    StartupNotificationRowPrefetch(ACCOUNT_B, GROUP_B, oldGen, oldRuntime, oldDeferred),
                )

                // UNDISPATCHED runs synchronously into prefetch.await(), guaranteeing suspension before reset.
                val consumer =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        fixture.appState.consumeStartupNotificationRowPrefetch(ACCOUNT_B, GROUP_B)
                    }
                fixture.appState.advanceLocalDeleteTestRuntime()
                oldDeferred.complete(row)
                assertNull("stale prefetched row must be discarded after runtime replacement", consumer.await())
            }
        }

    /** Builds a two-account bootstrap fixture for cold-start notification row prefetch tests. */
    private fun twoAccountFixture(
        blockStart: Boolean = false,
        onChatListRow: ((String, String) -> ChatListRowFfi?)? = null,
    ) = NotificationBootstrapTestFixture(
        context = application,
        initiallyBlockRuntimeStartSynchronously = blockStart,
        accounts = listOf(accountSummary(ACCOUNT_A, "a"), accountSummary(ACCOUNT_B, "b")),
        initialActiveAccountRef = ACCOUNT_A,
        emitStartupNotification = false,
        localDisplayName = null,
        onUserProfile = { null },
        onChatListRow = onChatListRow,
    )

    /** Builds a stable [GROUP_B] chat-list row with [title]. */
    private fun stableGroupRow(title: String) =
        stateBChatRow().copy(
            groupIdHex = GROUP_B,
            title = title,
            groupName = title,
            lifecycleState = GroupLifecycleStateFfi.STABLE,
        )

    /** Builds a signed broadcast intent for [action]. */
    private fun signedActionIntent(action: NotificationAction): Intent {
        val target = NotificationActionTarget(action.target, action.notificationTag, action.notificationId)
        val signature =
            NotificationTapTokens.create(application).actionSignatureFor(
                kind = action.kind,
                actionTarget = target,
            )
        return Intent().also { intent ->
            NotificationActions.applyToIntent(intent, action.kind, target, signature = signature)
            intent.setClass(application, NotificationActionReceiver::class.java)
        }
    }

    /** Builds a minimal posted conversation notification stamped with [messageIdHex]. */
    private fun buildCard(messageIdHex: String): Notification =
        NotificationCompat
            .Builder(application, NotificationChannelSpec.DIRECT_MESSAGES.id)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Chat")
            .setContentText("Unread")
            .build()
            .apply {
                extras.putString(LocalNotificationFormatter.EXTRA_CONVERSATION_CARD_MESSAGE_ID_HEX, messageIdHex)
            }

    /** Builds a running local-signing account summary for [label]. */
    private fun accountSummary(
        label: String,
        hexByte: String,
    ) = AccountSummaryFfi(
        label = label,
        accountIdHex = hexByte.repeat(32),
        localSigning = true,
        externalSigning = false,
        signedOut = false,
        running = true,
        unlinked = false,
    )

    private companion object {
        const val ACCOUNT_A = "account-a"
        const val ACCOUNT_B = "account-b"
        val GROUP_A = "aa".repeat(32)
        val GROUP_B = "bb".repeat(32)
        val MESSAGE_HEX = "cc".repeat(32)
    }
}
