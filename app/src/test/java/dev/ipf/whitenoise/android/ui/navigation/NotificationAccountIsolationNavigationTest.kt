package dev.ipf.whitenoise.android.ui.navigation

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Bundle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.core.app.NotificationCompat
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.notifications.LocalNotificationFormatter
import dev.ipf.whitenoise.android.notifications.NotificationMessageDirectLoadOutcome
import dev.ipf.whitenoise.android.notifications.NotificationReplyDraft
import dev.ipf.whitenoise.android.notifications.NotificationScenario
import dev.ipf.whitenoise.android.notifications.NotificationTarget
import dev.ipf.whitenoise.android.notifications.loadNotificationMessageDirectly
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Full Compose-route coverage for inactive-account notification navigation. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en")
@Suppress("LargeClass") // The 0.10.0 fixtures add two engine cases; the scenarios themselves are unchanged.
class NotificationAccountIsolationNavigationTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val manager = context.getSystemService(NotificationManager::class.java)

    @Before
    fun setUp() {
        manager.cancelAll()
        manager.createNotificationChannel(
            NotificationChannel(TEST_CHANNEL, "Test", NotificationManager.IMPORTANCE_DEFAULT),
        )
    }

    @After
    fun tearDown() {
        manager.cancelAll()
        manager.deleteNotificationChannel(TEST_CHANNEL)
    }

    @Test
    fun inactiveAccountTap_preloadOpensBeforeBroadActivationWork_preservesSourceAccountCards() {
        verifyInactiveAccountTapIsolation(preloadFinishesFirst = true)
    }

    /** The previous account landing and a new tap can reach the shell in the same composition. */
    @Test
    fun sameFrameAccountChangeDoesNotRetireNewerNotificationSwitch() {
        verifySameFrameTap(SOURCE_ACCOUNT)
    }

    /** A tap for the arriving account must survive the reset even when no second switch is needed. */
    @Test
    fun sameFrameTapForArrivingAccountKeepsItsChatOpen() {
        verifySameFrameTap(TARGET_ACCOUNT)
    }

    /** Deliver both inputs in one frame and verify the tap does not take over a later manual switch. */
    private fun verifySameFrameTap(tappedAccount: String) {
        val gate = AccountRouteOrderGate(preloadFinishesFirst = true)
        gate.releaseActivation.countDown()
        val state = appState(fakeMarmot(gate))
        state.setAppInForeground(true)
        val holder = MainShellStateHolder(state, SavedStateHandle())
        val routed = routedTarget(tappedAccount)
        val inbound = mutableStateOf<NotificationTarget?>(null)
        val requestId = mutableLongStateOf(0L)
        val handled = CopyOnWriteArrayList<Long>()
        composeRule.setContent {
            WhiteNoiseTheme {
                MainShell(
                    appState = state,
                    stateHolder = holder,
                    inboundNotificationTarget = inbound.value,
                    inboundNotificationRequestId = requestId.longValue,
                    onNotificationTargetHandled = { _, handledRequestId ->
                        handled += handledRequestId
                        inbound.value = null
                    },
                )
            }
        }
        try {
            composeRule.runOnIdle {
                setActiveAccountRefForTest(state, TARGET_ACCOUNT)
                inbound.value = routed.notificationTarget
                requestId.longValue = routed.notificationRequestId
            }
            awaitCondition(
                failureMessage = { "new tap lost ownership: " + HeldRouteSnapshot.of(holder, state, handled) },
            ) {
                handled.isNotEmpty() &&
                    holder.notificationFirstFrame.gate == null &&
                    state.activeAccountRef == tappedAccount
            }
            assertEquals(listOf(routed.notificationRequestId), handled.toList())
            assertEquals(SHARED_GROUP, holder.selectedChat.value?.id)
            val opened = holder.selectedChatOpenContext.value
            assertEquals(routed.notificationRequestId, opened.notificationRouteTraceRequestId)
            assertEquals(tappedAccount, opened.notificationTarget?.accountRef)
            if (tappedAccount == SOURCE_ACCOUNT) assertEquals(tappedAccount, opened.pinnedAccountRef)

            val other = if (tappedAccount == SOURCE_ACCOUNT) TARGET_ACCOUNT else SOURCE_ACCOUNT
            composeRule.runOnIdle { setActiveAccountRefForTest(state, other) }
            awaitCondition { holder.selectedChat.value == null && state.activeAccountRef == other }
            assertEquals(listOf(routed.notificationRequestId), handled.toList())
        } finally {
            composeRule.runOnIdle { holder.release() }
        }
    }

    /** A failed draft read still opens and consumes the route, and later navigation is not hijacked. */
    @Test
    fun failedNotificationDraftStillOpensAndConsumesItsRouteWithoutLaterNavigationHijack() {
        val gate = AccountRouteOrderGate(preloadFinishesFirst = true)
        gate.releaseActivation.countDown()
        val state = appState(fakeMarmot(gate))
        state.setAppInForeground(true)
        val holder = MainShellStateHolder(state, SavedStateHandle())
        val routed = routedTarget(SOURCE_ACCOUNT)
        val target =
            checkNotNull(routed.notificationTarget).copy(
                replyDraft = NotificationReplyDraft("failed-route", "partial reply"),
            )
        val inbound = mutableStateOf<NotificationTarget?>(target)
        val handled = AtomicInteger()
        composeRule.setContent {
            WhiteNoiseTheme {
                MainShell(
                    appState = state,
                    stateHolder = holder,
                    inboundNotificationTarget = inbound.value,
                    inboundNotificationRequestId = routed.notificationRequestId,
                    onNotificationTargetHandled = { _, _ ->
                        handled.incrementAndGet()
                        inbound.value = null
                    },
                )
            }
        }
        awaitCondition { handled.get() == 1 }
        assertEquals(SHARED_GROUP, holder.selectedChat.value?.id)
        awaitCondition { gate.draftReadCount.get() >= 6 }
        composeRule.runOnIdle {
            holder.closeForTest()
            state.setAppInForeground(false)
            state.setAppInForeground(true)
        }
        composeRule.waitForIdle()
        assertEquals(1, handled.get())
        assertEquals(null, holder.selectedChat.value)
        composeRule.runOnIdle {
            state.mutationsScope.cancel()
            holder.release()
        }
        awaitCondition { state.mutationsScope.coroutineContext[Job]?.isCompleted != false }
    }

    /**
     * The production seam at MainShell: a newer tap for the source account opens its conversation while the older
     * inactive-account tap's exact preload is still held. Releasing that retired read afterwards must leave the
     * current selection, its open context, every handled request id, the first-frame gate owner and the active
     * account unchanged. The older tap may already have activated the target account, and the newer tap's early
     * open is handled before its own switch back lands, so the newer route counts as settled only once the source
     * account is active again — still while the retired preload is held.
     */
    @Test
    fun heldInactivePreloadReleasedAfterANewerTapLeavesTheNewerRouteUnchanged() {
        val gate = AccountRouteOrderGate(preloadFinishesFirst = false)
        val state = appState(fakeMarmot(gate))
        state.setAppInForeground(true)
        val holder = MainShellStateHolder(state, SavedStateHandle())
        var routing = routedTarget(TARGET_ACCOUNT)
        val inbound = mutableStateOf(routing.notificationTarget)
        val requestId = mutableLongStateOf(routing.notificationRequestId)
        val handled = CopyOnWriteArrayList<Long>()
        composeRule.setContent {
            WhiteNoiseTheme {
                MainShell(
                    appState = state,
                    stateHolder = holder,
                    inboundNotificationTarget = inbound.value,
                    inboundNotificationRequestId = requestId.longValue,
                    onNotificationTargetHandled = { _, handledRequestId ->
                        handled += handledRequestId
                        if (handledRequestId == requestId.longValue) inbound.value = null
                    },
                )
            }
        }
        try {
            awaitCondition { gate.preloadStarted.count == 0L }
            routing = NotificationRouteHarness.routedTarget(SOURCE_ACCOUNT, current = routing)
            val newerRequestId = routing.notificationRequestId
            composeRule.runOnIdle {
                inbound.value = routing.notificationTarget
                requestId.longValue = newerRequestId
            }
            awaitCondition(
                failureMessage = {
                    "the newer route did not settle while the retired preload was held: " +
                        HeldRouteSnapshot.of(holder, state, handled)
                },
            ) {
                newerRequestId in handled &&
                    holder.selectedChatOpenContext.value.notificationRouteTraceRequestId == newerRequestId &&
                    holder.notificationFirstFrame.gate == null &&
                    state.activeAccountRef == SOURCE_ACCOUNT
            }
            val before = HeldRouteSnapshot.of(holder, state, handled)

            gate.releasePreload.countDown()
            check(gate.preloadCompleted.await(ROUTE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) {
                "the retired preload never completed"
            }

            assertStaysUnchanged(before) { HeldRouteSnapshot.of(holder, state, handled) }
            assertEquals(listOf(newerRequestId), handled.toList())
        } finally {
            composeRule.runOnIdle { holder.release() }
        }
    }

    @Test
    fun inactiveAccountTap_activationFinishesBeforePreload_preservesSourceAccountCards() {
        verifyInactiveAccountTapIsolation(preloadFinishesFirst = false)
    }

    /** The exact preload reads the target's production projection while the source account stays active. */
    @Test
    fun inactiveAccountPreload_readsExactProductionProjectionWhileSourceAccountIsActive() {
        val gate = AccountRouteOrderGate(preloadFinishesFirst = true)
        val appState = appState(fakeMarmot(gate))

        val item =
            runBlocking {
                appState.preloadNotificationChatListItem(TARGET_ACCOUNT, SHARED_GROUP)
            }

        assertEquals(SOURCE_ACCOUNT, appState.activeAccountRef)
        assertEquals(3uL, item.projection?.unreadCount)
        assertEquals(OLDEST_UNREAD_ID, item.projection?.firstUnreadMessageIdHex)
        assertEquals(1, gate.projectionReadCount.get())
    }

    /** The preload opens from its projection when roster enrichment is unavailable. */
    @Test
    fun inactiveAccountPreloadOpensFromProjectionWhenRosterEnrichmentIsUnavailable() {
        val gate =
            AccountRouteOrderGate(
                preloadFinishesFirst = true,
                rosterReadFails = true,
            )
        val appState = appState(fakeMarmot(gate))

        val item =
            runBlocking {
                appState.preloadNotificationChatListItem(TARGET_ACCOUNT, SHARED_GROUP)
            }

        assertEquals(SHARED_GROUP, item.id)
        assertEquals(3uL, item.projection?.unreadCount)
        assertEquals(0, gate.rosterReadCount.get())
    }

    /** A missing projection is inconclusive and waits for the broad chat list. */
    @Test
    fun inactiveAccountPreload_missingProjectionWaitsForBroadList() {
        val gate =
            AccountRouteOrderGate(
                preloadFinishesFirst = true,
                projectionAvailable = false,
            )
        val appState = appState(fakeMarmot(gate))

        val outcome =
            runBlocking {
                loadNotificationMessageDirectly {
                    appState.preloadNotificationChatListItem(TARGET_ACCOUNT, SHARED_GROUP)
                }
            }

        assertEquals(NotificationMessageDirectLoadOutcome.AwaitChatList, outcome)
        assertEquals(SOURCE_ACCOUNT, appState.activeAccountRef)
        assertEquals(1, gate.projectionReadCount.get())
    }

    /** A foreground resume does not dismiss the retained source conversation's cards. */
    @Test
    fun notificationForegroundResumeDoesNotDismissRetainedSourceConversationCards() {
        val gate = AccountRouteOrderGate(preloadFinishesFirst = true)
        val appState = appState(fakeMarmot(gate))
        appState.setAppInForeground(true)
        runBlocking { appState.setActiveConversation(SOURCE_ACCOUNT, SHARED_GROUP) }
        appState.setAppInForeground(false)
        val sourceKeys = postConversationCards(SOURCE_ACCOUNT, "source-invite")
        postConversationCards(TARGET_ACCOUNT, "target-invite")
        val routed = routedTarget(TARGET_ACCOUNT)
        val handled = AtomicBoolean(false)

        // MainActivity defers the retained A-conversation cleanup for a
        // notification-owned foreground entry. MainShell must then clear only
        // B's destination cards, even if its local preload wins activation.
        appState.setAppInForeground(
            foreground = true,
            dismissRetainedVisibleConversation = false,
        )
        composeRule.setContent {
            var inboundTarget by remember { mutableStateOf(routed.notificationTarget) }
            WhiteNoiseTheme {
                MainShell(
                    appState = appState,
                    inboundNotificationTarget = inboundTarget,
                    inboundNotificationRequestId = routed.notificationRequestId,
                    onNotificationTargetHandled = { _, _ ->
                        handled.set(true)
                        inboundTarget = null
                    },
                )
            }
        }

        awaitCondition { handled.get() }
        awaitCondition {
            activeUserCardKeys() == sourceKeys.toSet()
        }
        gate.releaseActivation.countDown()
    }

    @Test
    fun ordinaryConversation_accountSwitchInvalidatesOwnershipBeforeDestinationDismissal() {
        val renderedAccount = mutableStateOf<String?>(SOURCE_ACCOUNT)
        val navigationAccountStable = mutableStateOf(true)
        val observedOwnership = CopyOnWriteArrayList<Pair<String?, String?>>()

        composeRule.setContent {
            ConversationNotificationOwnershipEffect(
                selectedChatId = SHARED_GROUP,
                selectedGroupIdHex = SHARED_GROUP,
                renderedChatId = SHARED_GROUP,
                renderedAccountRef = renderedAccount.value,
                navigationAccountStable = navigationAccountStable.value,
                timelineVisible = true,
                onOwnershipChanged = { accountRef, groupIdHex, _ ->
                    observedOwnership += accountRef to groupIdHex
                },
            )
        }

        awaitCondition { observedOwnership.lastOrNull() == (SOURCE_ACCOUNT to SHARED_GROUP) }
        composeRule.runOnIdle {
            // The active account has flipped, but MainShell has not yet cleared
            // the ordinary selection. Its new controller/account calculation
            // must not turn that stale selection into destination ownership.
            renderedAccount.value = TARGET_ACCOUNT
            navigationAccountStable.value = false
        }
        awaitCondition { observedOwnership.lastOrNull() == (null to null) }
        assertFalse(observedOwnership.contains(TARGET_ACCOUNT to SHARED_GROUP))
    }

    @Test
    fun hiddenTimeline_staysUnownedWhenNavigationBecomesStable() {
        val navigationAccountStable = mutableStateOf(false)
        val timelineVisible = mutableStateOf(false)
        val observedOwnership = CopyOnWriteArrayList<Pair<String?, String?>>()

        composeRule.setContent {
            ConversationNotificationOwnershipEffect(
                selectedChatId = SHARED_GROUP,
                selectedGroupIdHex = SHARED_GROUP,
                renderedChatId = SHARED_GROUP,
                renderedAccountRef = TARGET_ACCOUNT,
                navigationAccountStable = navigationAccountStable.value,
                timelineVisible = timelineVisible.value,
                onOwnershipChanged = { accountRef, groupIdHex, _ ->
                    observedOwnership += accountRef to groupIdHex
                },
            )
        }

        awaitCondition { observedOwnership.lastOrNull() == (null to null) }
        composeRule.runOnIdle { navigationAccountStable.value = true }
        awaitCondition { observedOwnership.lastOrNull() == (null to null) }
        assertFalse(observedOwnership.contains(TARGET_ACCOUNT to SHARED_GROUP))

        composeRule.runOnIdle { timelineVisible.value = true }
        awaitCondition { observedOwnership.lastOrNull() == (TARGET_ACCOUNT to SHARED_GROUP) }
    }

    @Test
    fun backFromTargetConversationClearsOwnershipWithoutPublishingSourceAccount() {
        val selectedChatId = mutableStateOf<String?>(SHARED_GROUP)
        val observedOwnership = CopyOnWriteArrayList<Pair<String?, String?>>()

        composeRule.setContent {
            ConversationNotificationOwnershipEffect(
                selectedChatId = selectedChatId.value,
                selectedGroupIdHex = selectedChatId.value,
                renderedChatId = SHARED_GROUP,
                renderedAccountRef = TARGET_ACCOUNT,
                navigationAccountStable = true,
                timelineVisible = true,
                onOwnershipChanged = { accountRef, groupIdHex, _ ->
                    observedOwnership += accountRef to groupIdHex
                },
            )
        }

        awaitCondition { observedOwnership.lastOrNull() == (TARGET_ACCOUNT to SHARED_GROUP) }

        composeRule.runOnIdle { selectedChatId.value = null }

        awaitCondition { observedOwnership.lastOrNull() == (null to null) }
        assertFalse(observedOwnership.contains(SOURCE_ACCOUNT to SHARED_GROUP))
    }

    /**
     * While an inbound chat link resolves, a shell that remounts after unlock publishes the still-open chat without
     * dismissing its cards. Releasing the hold dismisses nothing, and the link's destination dismisses as usual
     * (#4186).
     */
    @Test
    fun pendingChatLinkPublishesTheOpenChatWithoutDismissingIt() {
        val selectedChatId = mutableStateOf(SHARED_GROUP)
        val dismissalHeld = mutableStateOf(true)
        val observed = CopyOnWriteArrayList<Triple<String?, String?, Boolean>>()

        composeRule.setContent {
            ConversationNotificationOwnershipEffect(
                selectedChatId = selectedChatId.value,
                selectedGroupIdHex = selectedChatId.value,
                renderedChatId = selectedChatId.value,
                renderedAccountRef = TARGET_ACCOUNT,
                navigationAccountStable = true,
                timelineVisible = true,
                openDismissalHeld = dismissalHeld.value,
                onOwnershipChanged = { accountRef, groupIdHex, dismissOpened ->
                    observed += Triple(accountRef, groupIdHex, dismissOpened)
                },
            )
        }

        awaitCondition { observed.lastOrNull() == Triple(TARGET_ACCOUNT, SHARED_GROUP, false) }
        composeRule.runOnIdle { dismissalHeld.value = false }
        composeRule.waitForIdle()
        assertEquals(1, observed.size)

        composeRule.runOnIdle { selectedChatId.value = LINKED_GROUP }
        awaitCondition { observed.lastOrNull() == Triple(TARGET_ACCOUNT, LINKED_GROUP, true) }
    }

    /**
     * Hiding the timeline for Details or Members clears notification ownership while keeping the open conversation
     * route published. An unstable account or leaving composition clears the published route too.
     */
    @Test
    fun ownershipEffectKeepsRouteWhenTimelineHidesAndClearsOnUnstableAccountOrDispose() {
        val timelineVisible = mutableStateOf(true)
        val navigationAccountStable = mutableStateOf(true)
        val composed = mutableStateOf(true)
        val routes = CopyOnWriteArrayList<Pair<String?, String?>>()
        val ownership = CopyOnWriteArrayList<Triple<String?, String?, Boolean>>()

        composeRule.setContent {
            if (composed.value) {
                ConversationNotificationOwnershipEffect(
                    selectedChatId = SHARED_GROUP,
                    selectedGroupIdHex = SHARED_GROUP,
                    renderedChatId = SHARED_GROUP,
                    renderedAccountRef = TARGET_ACCOUNT,
                    navigationAccountStable = navigationAccountStable.value,
                    timelineVisible = timelineVisible.value,
                    onRouteChanged = { accountRef, groupIdHex ->
                        routes += accountRef to groupIdHex
                    },
                    onOwnershipChanged = { accountRef, groupIdHex, dismissOpened ->
                        ownership += Triple(accountRef, groupIdHex, dismissOpened)
                    },
                )
            }
        }

        awaitCondition {
            routes.lastOrNull() == (TARGET_ACCOUNT to SHARED_GROUP) &&
                ownership.lastOrNull() == Triple(TARGET_ACCOUNT, SHARED_GROUP, true)
        }

        composeRule.runOnIdle { timelineVisible.value = false }
        awaitCondition { ownership.lastOrNull() == Triple(null, null, true) }
        assertEquals(TARGET_ACCOUNT to SHARED_GROUP, routes.lastOrNull())

        composeRule.runOnIdle { navigationAccountStable.value = false }
        awaitCondition { routes.lastOrNull() == (null to null) }
        assertEquals(Triple(null, null, true), ownership.lastOrNull())

        composeRule.runOnIdle {
            navigationAccountStable.value = true
            timelineVisible.value = true
        }
        awaitCondition { routes.lastOrNull() == (TARGET_ACCOUNT to SHARED_GROUP) }

        composeRule.runOnIdle { composed.value = false }
        awaitCondition { routes.lastOrNull() == (null to null) }
    }

    /**
     * A notification route whose exact read stays inconclusive drops its overlay and keeps the tap for a later
     * chat-list update. The chat underneath reads again while it waits, instead of staying held by the retry (#4186).
     */
    @Test
    fun inconclusiveRouteReleasesHeldReadsWhileItsTapWaits() {
        val gate = AccountRouteOrderGate(preloadFinishesFirst = false, projectionAvailable = false)
        val appState = appState(fakeMarmot(gate))
        val routed = routedTarget(TARGET_ACCOUNT)
        val handled = AtomicBoolean(false)

        appState.setAppInForeground(true)
        composeRule.setContent {
            WhiteNoiseTheme {
                MainShell(
                    appState = appState,
                    inboundNotificationTarget = routed.notificationTarget,
                    inboundNotificationRequestId = routed.notificationRequestId,
                    onNotificationTargetHandled = { _, _ -> handled.set(true) },
                )
            }
        }

        awaitCondition { gate.preloadStarted.count == 0L }
        assertTrue(appState.suppression.readsHeld)
        gate.releasePreload.countDown()
        awaitCondition(failureMessage = { "projection reads=${gate.projectionReadCount.get()}" }) {
            gate.projectionReadCount.get() >= 2 && !appState.suppression.readsHeld
        }
        assertFalse(handled.get())
    }

    /** An ordinary account switch dismisses source cards and keeps the destination's. */
    @Test
    fun mainShell_ordinaryConversationAccountSwitchPreservesDestinationCards() {
        val gate =
            AccountRouteOrderGate(
                preloadFinishesFirst = true,
                holdSourceBroadList = true,
            )
        // This case does not exercise inactive-account activation ordering.
        // Let the destination broad bind complete after the explicit switch;
        // the source broad bind stays held only until the direct route commits.
        gate.releaseActivation.countDown()
        val appState = appState(fakeMarmot(gate))
        val sourceKeys = postConversationCards(SOURCE_ACCOUNT, "source-invite")
        val targetKeys = postConversationCards(TARGET_ACCOUNT, "target-invite")
        val routed = routedTarget(SOURCE_ACCOUNT)
        val handled = AtomicBoolean(false)

        appState.setAppInForeground(true)
        composeRule.setContent {
            var inboundTarget by remember { mutableStateOf(routed.notificationTarget) }
            WhiteNoiseTheme {
                MainShell(
                    appState = appState,
                    inboundNotificationTarget = inboundTarget,
                    inboundNotificationRequestId = routed.notificationRequestId,
                    onNotificationTargetHandled = { _, _ ->
                        handled.set(true)
                        gate.releaseSourceBroadList.countDown()
                        inboundTarget = null
                    },
                )
            }
        }

        awaitCondition { handled.get() }
        awaitCondition(
            failureMessage = {
                val activeKeys = activeUserCardKeys()
                "source cards were not dismissed while destination cards remained: " +
                    "active=$activeKeys source=${sourceKeys.toSet()} target=${targetKeys.toSet()}"
            },
        ) {
            val activeKeys = activeUserCardKeys()
            sourceKeys.none { it in activeKeys } && targetKeys.all { it in activeKeys }
        }
        assertEquals(SOURCE_ACCOUNT, appState.activeAccountRef)

        composeRule.runOnIdle { setActiveAccountRefForTest(appState, TARGET_ACCOUNT) }
        awaitCondition { appState.activeAccountRef == TARGET_ACCOUNT }
        awaitCondition {
            val activeKeys = activeUserCardKeys()
            targetKeys.all { it in activeKeys }
        }
    }

    /** Cancelling cards for a visible conversation never waits on the listener dispatcher. */
    @Test
    fun visibleConversationCancellationDoesNotWaitForNotificationListenerDispatcher() {
        val listenerExecutor = Executors.newSingleThreadExecutor()
        val listenerDispatcher = listenerExecutor.asCoroutineDispatcher()
        val listenerStarted = CountDownLatch(1)
        val releaseListener = CountDownLatch(1)

        try {
            listenerExecutor.execute {
                listenerStarted.countDown()
                releaseListener.await(ROUTE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
            }
            check(listenerStarted.await(ROUTE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) {
                "notification listener dispatcher did not start"
            }

            val sourceKeys = postConversationCards(SOURCE_ACCOUNT, "source-invite")
            val appState =
                appState(
                    marmot = fakeMarmot(AccountRouteOrderGate(preloadFinishesFirst = true)),
                    notificationDispatcher = listenerDispatcher,
                )

            appState.setActiveConversationFromUi(SOURCE_ACCOUNT, SHARED_GROUP)

            awaitCondition(composed = false) {
                val activeKeys = activeUserCardKeys()
                sourceKeys.none { it in activeKeys }
            }
        } finally {
            releaseListener.countDown()
            listenerDispatcher.close()
        }
    }

    /** Routes a tap for the inactive account and checks only its cards are dismissed in either activation order. */
    private fun verifyInactiveAccountTapIsolation(preloadFinishesFirst: Boolean) {
        val gate = AccountRouteOrderGate(preloadFinishesFirst)
        val appState = appState(fakeMarmot(gate))
        val sourceKeys = postConversationCards(SOURCE_ACCOUNT, "source-invite")
        val targetKeys = postConversationCards(TARGET_ACCOUNT, "target-invite")
        val lateSource = "source-during-route" to 52
        val routed = routedTarget(TARGET_ACCOUNT)
        val handled = AtomicBoolean(false)

        appState.setAppInForeground(true)
        composeRule.setContent {
            var inboundTarget by remember { mutableStateOf(routed.notificationTarget) }
            WhiteNoiseTheme {
                MainShell(
                    appState = appState,
                    inboundNotificationTarget = inboundTarget,
                    inboundNotificationRequestId = routed.notificationRequestId,
                    onNotificationTargetHandled = { _, _ ->
                        handled.set(true)
                        inboundTarget = null
                    },
                )
            }
        }

        awaitCondition { gate.preloadStarted.count == 0L }
        manager.notify(lateSource.first, lateSource.second, notification(SOURCE_ACCOUNT))

        if (preloadFinishesFirst) {
            awaitCondition(
                failureMessage = {
                    "destination cards were not dismissed before activation: " +
                        "active=${activeUserCardKeys()} " +
                        "expected=${(sourceKeys + lateSource).toSet()}"
                },
            ) {
                activeUserCardKeys() ==
                    (sourceKeys + lateSource).toSet()
            }
            // setActiveAccount publishes the target ref before the gated broad
            // chat-list subscription finishes. The direct conversation can
            // already own and dismiss only its target cards in that window, and
            // the commit may land a frame before or after the ref flips, so wait
            // for the ref while the activation gate still holds the broad bind.
            awaitCondition(
                failureMessage = {
                    "target account was not published before the gated broad bind: " +
                        "active=${appState.activeAccountRef} broadBindStarted=${gate.broadBindStarted.count == 0L}"
                },
            ) {
                appState.activeAccountRef == TARGET_ACCOUNT && gate.broadBindStarted.count == 0L
            }
            gate.releaseActivation.countDown()
        } else {
            awaitCondition {
                appState.activeAccountRef == TARGET_ACCOUNT
            }
            assertEquals(1L, gate.broadBindStarted.count)
            assertEquals(
                (sourceKeys + targetKeys + lateSource).toSet(),
                activeUserCardKeys(),
            )
            gate.releasePreload.countDown()
        }

        verifyRouteCompletion(appState, gate, handled, (sourceKeys + lateSource).toSet())
    }

    /** What a retired route must never change once a newer route owns the shell. */
    private data class HeldRouteSnapshot(
        val selectedChatId: String?,
        val openContext: ConversationOpenContext,
        val handled: List<Long>,
        val gateRequestId: Long?,
        val activeAccountRef: String?,
    ) {
        companion object {
            /** Reads the shell selection, the acknowledgements and the first-frame owner together. */
            fun of(
                holder: MainShellStateHolder,
                state: WhiteNoiseAppState,
                handled: List<Long>,
            ) = HeldRouteSnapshot(
                selectedChatId = holder.selectedChat.value?.id,
                openContext = holder.selectedChatOpenContext.value,
                handled = handled.toList(),
                gateRequestId = holder.notificationFirstFrame.gate?.requestId,
                activeAccountRef = state.activeAccountRef,
            )
        }
    }

    /** Lets the released work run to completion and fails if [current] ever differs from [expected]. */
    private fun assertStaysUnchanged(
        expected: HeldRouteSnapshot,
        current: () -> HeldRouteSnapshot,
    ) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SETTLE_MILLIS)
        while (System.nanoTime() <= deadline) {
            composeRule.waitForIdle()
            ShadowLooper.idleMainLooper()
            assertEquals("a retired callback changed the newer route", expected, current())
            Thread.sleep(POLL_INTERVAL_MILLIS)
        }
    }

    /** The app summary has no account ownership; every actual child key still participates. */
    private fun activeUserCardKeys(): Set<Pair<String?, Int>> =
        manager.activeNotifications
            .filterNot {
                it.tag == dev.ipf.whitenoise.android.notifications.UserEventNotificationGroup.SUMMARY_TAG &&
                    it.id == dev.ipf.whitenoise.android.notifications.UserEventNotificationGroup.SUMMARY_ID
            }.map { it.tag to it.id }
            .toSet()

    /** Asserts the route preloaded, was handled, activated the target and dismissed only the destination cards. */
    private fun verifyRouteCompletion(
        appState: WhiteNoiseAppState,
        gate: AccountRouteOrderGate,
        handled: AtomicBoolean,
        expectedNotificationKeys: Set<Pair<String?, Int>>,
    ) {
        check(gate.preloadCompleted.await(ROUTE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) {
            "notification preload did not complete"
        }
        awaitCondition { handled.get() }
        awaitCondition { appState.activeAccountRef == TARGET_ACCOUNT }
        awaitCondition(
            failureMessage = {
                "destination cards were not dismissed after the routed open: " +
                    "active=${activeUserCardKeys()} " +
                    "expected=$expectedNotificationKeys runtimeGeneration=${appState.runtimeGeneration} " +
                    "projectionReads=${gate.projectionReadCount.get()} handled=${handled.get()}"
            },
        ) {
            activeUserCardKeys() == expectedNotificationKeys
        }
        assertEquals(TARGET_ACCOUNT, appState.activeAccountRef)
    }

    /** One parsed tap for [accountRef], built by the shared route harness. */
    private fun routedTarget(accountRef: String) = NotificationRouteHarness.routedTarget(accountRef)

    private fun setActiveAccountRefForTest(
        appState: WhiteNoiseAppState,
        accountRef: String,
    ) {
        WhiteNoiseAppState::class.java
            .getDeclaredMethod("setActiveAccountRef", String::class.java)
            .apply { isAccessible = true }
            .invoke(appState, accountRef)
    }

    /** The two-account app state around [marmot], built by the shared route harness. */
    private fun appState(
        marmot: MarmotInterface,
        notificationDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): WhiteNoiseAppState = NotificationRouteHarness.appState(context, marmot, notificationDispatcher)

    /** The account-isolated engine fake, with the focused-route broad-bind shortcut this suite relies on. */
    private fun fakeMarmot(gate: AccountRouteOrderGate): MarmotInterface = NotificationRouteHarness.fakeMarmot(gate)

    private fun postConversationCards(
        accountRef: String,
        inviteTag: String,
    ): List<Pair<String?, Int>> {
        val keys =
            listOf(
                LocalNotificationFormatter.conversationDismissalKey(accountRef, SHARED_GROUP),
                LocalNotificationFormatter.reactionDismissalKey(accountRef, SHARED_GROUP),
                LocalNotificationFormatter.mentionDismissalKey(accountRef, SHARED_GROUP),
                LocalNotificationFormatter.agentActivityDismissalKey(accountRef, SHARED_GROUP),
            )
        keys.forEach { key -> manager.notify(key.tag, key.id, notification(accountRef)) }
        manager.notify(inviteTag, 51, notification(accountRef))
        return keys.map { it.tag to it.id } + (inviteTag to 51)
    }

    private fun notification(accountRef: String) =
        NotificationCompat
            .Builder(context, TEST_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Test")
            .addExtras(
                Bundle().apply {
                    putString(LocalNotificationFormatter.EXTRA_DISMISS_ACCOUNT_REF, accountRef)
                    putString(LocalNotificationFormatter.EXTRA_DISMISS_GROUP_ID, SHARED_GROUP)
                },
            ).build()

    /**
     * Idles Compose and the main looper between real-time polls until [condition] holds, else fails with a message.
     * A case that sets no content passes [composed] false: without a compose root, waiting for Compose only times out.
     */
    private fun awaitCondition(
        failureMessage: (() -> String)? = null,
        composed: Boolean = true,
        condition: () -> Boolean,
    ) {
        val deadlineNanos =
            System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ROUTE_TIMEOUT_MILLIS)
        while (System.nanoTime() <= deadlineNanos) {
            if (composed) composeRule.waitForIdle()
            ShadowLooper.idleMainLooper()
            if (condition()) return
            // The route also uses real Dispatchers.IO/Default workers. Give
            // those threads real wall-clock time rather than exhausting a
            // synthetic timeout by advancing only Robolectric's main looper.
            Thread.sleep(POLL_INTERVAL_MILLIS)
            ShadowLooper.idleMainLooper(POLL_INTERVAL_MILLIS, TimeUnit.MILLISECONDS)
        }
        throw AssertionError(
            failureMessage?.invoke() ?: "Condition not met within ${ROUTE_TIMEOUT_MILLIS}ms",
        )
    }

    private companion object {
        const val SOURCE_ACCOUNT = NotificationRouteHarness.SOURCE_ACCOUNT
        const val TARGET_ACCOUNT = NotificationRouteHarness.TARGET_ACCOUNT
        val SHARED_GROUP = NotificationRouteHarness.SHARED_GROUP
        const val LINKED_GROUP = "0123456789abcdef0123456789abcdef"
        val OLDEST_UNREAD_ID = NotificationScenario.OLDEST_UNREAD_ID
        const val TEST_CHANNEL = "notification-account-isolation-test"
        const val ROUTE_TIMEOUT_MILLIS = NotificationRouteHarness.ROUTE_TIMEOUT_MILLIS
        const val POLL_INTERVAL_MILLIS = 20L
        const val SETTLE_MILLIS = 1_000L
    }
}
