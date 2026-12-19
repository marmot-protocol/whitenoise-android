package dev.ipf.whitenoise.android

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import dev.ipf.whitenoise.android.notifications.NotificationInboundState
import dev.ipf.whitenoise.android.notifications.NotificationProfileTileRoute
import dev.ipf.whitenoise.android.notifications.NotificationTapTokens
import dev.ipf.whitenoise.android.notifications.NotificationTarget
import dev.ipf.whitenoise.android.notifications.NotificationTargetKind
import dev.ipf.whitenoise.android.notifications.PinnedConversationCapability
import dev.ipf.whitenoise.android.notifications.PinnedConversationNavigation
import dev.ipf.whitenoise.android.notifications.PinnedShortcutTapGate
import dev.ipf.whitenoise.android.notifications.SignInAlertNavigation
import dev.ipf.whitenoise.android.notifications.UserEventNotificationGroup
import dev.ipf.whitenoise.android.state.PinnedShortcutLockDecision
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.signInAlerts
import dev.ipf.whitenoise.android.updates.AppUpdateNavigation
import dev.ipf.whitenoise.android.updates.AppUpdateTapState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * A recreated Activity routes the intent it gets back only while the route that intent started is still pending and
 * still the newest (#4509). After process death that intent is the task's original launch intent.
 */
@RunWith(RobolectricTestRunner::class)
class LaunchIntentReplayTest {
    private var generation = 0L
    private var pendingTap: Any? = null
    private var devicesRequest: Any? = null

    @Test
    fun aFirstCreationRoutesItsIntent() {
        assertTrue(create(savedState = null).routesLaunch)
    }

    @Test
    fun aLaunchRouteStillPendingIsRoutedAgainOnce() {
        val first = launch(startsTap = true)

        val restored = create(first.save())
        assertTrue("the pending tap is restored", restored.routesLaunch)
        restored.launched(startsTap = true)

        pendingTap = null
        assertFalse("once handled, it is not restored again", create(restored.save()).routesLaunch)
    }

    @Test
    fun aHandledLaunchRouteIsNotRoutedAgain() {
        val first = launch(startsTap = true)
        pendingTap = null

        assertFalse(create(first.save()).routesLaunch)
    }

    @Test
    fun aNewerRouteRetiresAPendingLaunchRoute() {
        val first = launch(startsTap = true)
        generation += 1

        assertFalse(create(first.save()).routesLaunch)
    }

    /** Pending state the launch did not start, such as a Devices request opened in the app, does not replay it. */
    @Test
    fun pendingStateTheLaunchDidNotStartDoesNotReplayIt() {
        val first = launch(startsTap = false)
        devicesRequest = Any()

        assertFalse(create(first.save()).routesLaunch)
    }

    @Test
    fun aRestoredIntentThatWasNotRoutedNeverReplays() {
        val first = launch(startsTap = false)
        val restored = create(first.save())
        assertFalse(restored.routesLaunch)
        restored.launched(startsTap = false, routed = false)
        pendingTap = Any()

        assertFalse(create(restored.save()).routesLaunch)
    }

    /** A launch tap held for the App Lock decision and replayed later still belongs to the launch route. */
    @Test
    fun aReplayedHeldLaunchTapKeepsTheLaunchRoutePending() {
        val first = launch(startsTap = false)
        first.replayHeldTap()

        assertTrue(create(first.save()).routesLaunch)
    }

    @Test
    fun aHeldTapReplayedAfterANewerRouteDoesNotReplayTheLaunch() {
        val first = launch(startsTap = false)
        generation += 1
        first.replayHeldTap()

        assertFalse(create(first.save()).routesLaunch)
    }

    @Test
    fun savedStateWithoutTheRecordDoesNotRoute() {
        assertFalse(create(Bundle()).routesLaunch)
    }

    /** Forged internal navigation intents are ignored and leave any pending launch route untouched (#5135). */
    @Test
    fun forgedInternalNavigationIntentsAreIgnoredAndPreservePendingRoute() {
        val context = RuntimeEnvironment.getApplication()
        val tokens = NotificationTapTokens.create(context)
        val inbound = NotificationInboundState()
        val appState = WhiteNoiseAppState(context = context)
        val tileRoute = NotificationProfileTileRoute()
        val dismissal = ForegroundConversationDismissalCoordinator()
        val pinGate =
            PinnedShortcutTapGate(
                lockDecision = { PinnedShortcutLockDecision.WAIT },
                activeAccount = { "account-a" },
                evaluationPending = { true },
                appContext = context,
            )
        val first =
            Host(savedState = null, generationProvider = { inbound.routeGeneration }) {
                listOf(inbound.target, inbound.pendingLink)
            }
        inbound.route(
            parsedTarget = null,
            parsedShare = null,
            dataString = "whitenoise:peer",
            profilePayload = null,
            shareRequest = null,
        )
        first.recordRouted()
        val initialGeneration = inbound.routeGeneration
        var updateTaps = 0
        for (forged in forgedInternalIntents()) {
            assertFalse(
                consumeInternalNavigationIntent(
                    intent = forged,
                    tokens = tokens,
                    appState = appState,
                    pinTapGate = pinGate,
                    notificationInboundState = inbound,
                    foregroundConversationDismissal = dismissal,
                    notificationProfileTileRoute = tileRoute,
                    onUpdateTap = { updateTaps += 1 },
                ),
            )
            assertFalse(pinGate.hold(forged))
            assertNull(pinGate.target(context, forged))
            assertNull(inboundProfileDataString(forged, retainNotification = false))
        }
        assertEquals(0, updateTaps)
        assertEquals(initialGeneration, inbound.routeGeneration)
        assertEquals("whitenoise:peer", inbound.pendingLink)
        val restored =
            Host(savedState = first.save(), generationProvider = { inbound.routeGeneration }) {
                listOf(inbound.target, inbound.pendingLink)
            }
        assertTrue("forged internal intents must leave the pending launch route intact", restored.routesLaunch)
    }

    /** Authenticated grouped summary and special notification taps mutually supersede pending routes cleanly. */
    @Test
    fun authenticatedSummaryAndSpecialNotificationTapsMutuallySupersedePendingRoutes() {
        val context = RuntimeEnvironment.getApplication()
        val tokens = NotificationTapTokens.create(context)
        val inbound = NotificationInboundState()
        val appState = WhiteNoiseAppState(context = context)
        val tileRoute = NotificationProfileTileRoute()
        val dismissal = ForegroundConversationDismissalCoordinator()
        val pinGate =
            PinnedShortcutTapGate(
                lockDecision = { PinnedShortcutLockDecision.WAIT },
                activeAccount = { "account-a" },
                evaluationPending = { true },
                appContext = context,
            )
        val updateState = AppUpdateTapState()
        val pendingChat =
            NotificationTarget("account-a", "11".repeat(32), "22".repeat(32), NotificationTargetKind.MESSAGE)
        inbound.target = pendingChat
        inbound.requestId = 1L
        inbound.rememberPendingNotificationTap(pendingChat)

        assertTrue(
            consumeInternalNavigationIntent(
                intent = UserEventNotificationGroup.summaryOpenIntent(context),
                tokens = tokens,
                appState = appState,
                pinTapGate = pinGate,
                notificationInboundState = inbound,
                foregroundConversationDismissal = dismissal,
                notificationProfileTileRoute = tileRoute,
                onUpdateTap = updateState::recordUpdateTap,
                onClearUpdateTap = updateState::clearUpdateTap,
                onSummaryTap = updateState::recordSummaryTap,
                onClearSummaryTap = updateState::clearSummaryTap,
            ),
        )
        assertNull("summary tap must clear live pending chat target", inbound.target)
        assertNull("summary tap must clear saved pending chat target", inbound.pendingNotificationTap)
        assertEquals(1, updateState.summaryPending)
        assertEquals(0, updateState.pending)

        assertTrue(
            consumeInternalNavigationIntent(
                intent = NotificationProfileTileRoute.intent(context),
                tokens = tokens,
                appState = appState,
                pinTapGate = pinGate,
                notificationInboundState = inbound,
                foregroundConversationDismissal = dismissal,
                notificationProfileTileRoute = tileRoute,
                onUpdateTap = updateState::recordUpdateTap,
                onClearUpdateTap = updateState::clearUpdateTap,
                onSummaryTap = updateState::recordSummaryTap,
                onClearSummaryTap = updateState::clearSummaryTap,
            ),
        )
        assertTrue(tileRoute.pending)
        assertEquals("tile tap must supersede pending summary tap", 0, updateState.summaryPending)

        assertTrue(
            consumeInternalNavigationIntent(
                intent = SignInAlertNavigation.intent(context, "account-a", 411),
                tokens = tokens,
                appState = appState,
                pinTapGate = pinGate,
                notificationInboundState = inbound,
                foregroundConversationDismissal = dismissal,
                notificationProfileTileRoute = tileRoute,
                onUpdateTap = updateState::recordUpdateTap,
                onClearUpdateTap = updateState::clearUpdateTap,
                onSummaryTap = updateState::recordSummaryTap,
                onClearSummaryTap = updateState::clearSummaryTap,
            ),
        )
        assertFalse("sign-in alert must dismiss pending profile tile chooser", tileRoute.pending)
        assertEquals("account-a", appState.signInAlerts.devicesRequest?.accountRef)
        assertEquals("account-a", inbound.pendingSignInAlertAccount)
    }

    /** Saved warm update, summary, and sign-in alert taps survive process-death SavedStateHandle restoration. */
    @Test
    fun warmUpdateSummaryAndSignInAlertTapsSurviveSavedStateRestoration() {
        val updateSaved = androidx.lifecycle.SavedStateHandle()
        val updateBefore = AppUpdateTapState(updateSaved)
        updateBefore.recordUpdateTap()
        updateBefore.recordSummaryTap()

        val updateRestored = AppUpdateTapState(updateSaved)
        assertEquals(1, updateRestored.pending)
        assertEquals(1, updateRestored.summaryPending)
        updateRestored.clearUpdateTap(1)
        updateRestored.clearSummaryTap(1)
        assertEquals(0, AppUpdateTapState(updateSaved).pending)
        assertEquals(0, AppUpdateTapState(updateSaved).summaryPending)

        val inboundSaved = androidx.lifecycle.SavedStateHandle()
        val inboundBefore = NotificationInboundState(inboundSaved)
        inboundBefore.rememberPendingSignInAlertAccount("account-a")

        val inboundRestored = NotificationInboundState(inboundSaved)
        assertEquals("account-a", inboundRestored.pendingSignInAlertAccount)
        inboundRestored.clearPendingSignInAlertAccount()
        assertNull(NotificationInboundState(inboundSaved).pendingSignInAlertAccount)
    }

    private fun forgedInternalIntents(): List<Intent> {
        val legacyCap = PinnedConversationCapability("account-a", "ab".repeat(16), "forged-a", "forged-g")
        val forgedLegacyPin =
            Intent(
                PinnedConversationNavigation.ACTION_OPEN,
                Uri
                    .Builder()
                    .scheme("whitenoise-pinned")
                    .authority("conversation")
                    .appendPath(legacyCap.legacyShortcutId)
                    .appendQueryParameter("account", legacyCap.accountRef)
                    .appendQueryParameter("group", legacyCap.groupIdHex)
                    .appendQueryParameter("account_token", legacyCap.accountToken)
                    .appendQueryParameter("group_token", legacyCap.groupToken)
                    .build(),
            )
        return listOf(
            Intent(NotificationProfileTileRoute.ACTION_OPEN),
            Intent(UserEventNotificationGroup.ACTION_OPEN_SUMMARY),
            Intent(AppUpdateNavigation.ACTION_OPEN_UPDATE, Uri.parse("darkmatter-update://available/9.9.9")),
            Intent(SignInAlertNavigation.ACTION_OPEN).putExtra("account_ref", "account-a"),
            Intent(PinnedConversationNavigation.ACTION_OPEN),
            Intent(PinnedConversationNavigation.ACTION_OPEN, Uri.parse("whitenoise-pinned://conversation/bad")),
            forgedLegacyPin,
        )
    }

    private fun launch(startsTap: Boolean): Host = create(savedState = null).also { it.launched(startsTap) }

    private fun create(savedState: Bundle?): Host = Host(savedState)

    private inner class Host(
        savedState: Bundle?,
        generationProvider: () -> Long = { generation },
        pendingProvider: () -> List<Any?> = { listOf(pendingTap, devicesRequest) },
    ) : SavedStateRegistryOwner {
        private val registry = LifecycleRegistry.createUnsafe(this)
        private val controller = SavedStateRegistryController.create(this)
        private val replay = LaunchIntentReplay(generationProvider, pendingProvider)
        val routesLaunch: Boolean

        override val lifecycle: Lifecycle get() = registry
        override val savedStateRegistry: SavedStateRegistry get() = controller.savedStateRegistry

        init {
            controller.performAttach()
            controller.performRestore(savedState)
            registry.currentState = Lifecycle.State.CREATED
            routesLaunch = replay.attach(savedStateRegistry, savedState)
        }

        /** Marks a real inbound route as started by this launch without touching the default fixture fields. */
        fun recordRouted() {
            replay.launched(routed = true)
        }

        /** Routes the creation intent, which advances the generation and may leave a tap pending. */
        fun launched(
            startsTap: Boolean,
            routed: Boolean = true,
        ) {
            if (routed && startsTap) {
                generation += 1
                pendingTap = Any()
            }
            replay.launched(routed)
        }

        /** Replays a held tap, which routes a target that stays pending. */
        fun replayHeldTap() {
            replay.continuing {
                generation += 1
                pendingTap = Any()
            }(Intent())
        }

        fun save(): Bundle = Bundle().also(controller::performSave)
    }
}
