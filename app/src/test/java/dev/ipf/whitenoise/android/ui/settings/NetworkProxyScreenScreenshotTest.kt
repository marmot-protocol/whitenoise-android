package dev.ipf.whitenoise.android.ui.settings

import android.Manifest
import android.app.Activity
import android.app.Application
import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.NetworkCheckOutcomeFfi
import dev.ipf.marmotkit.NetworkModeFfi
import dev.ipf.marmotkit.NetworkPolicyFfi
import dev.ipf.marmotkit.NetworkPolicySaveFfi
import dev.ipf.marmotkit.NetworkStatusFfi
import dev.ipf.marmotkit.NotificationSettingsFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.notifications.NativePushCapability
import dev.ipf.whitenoise.android.notifications.PushTokenKeyRule
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.DEFAULT_CUSTOM_SOCKS5_ENDPOINT
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.ErrorPresentation
import dev.ipf.whitenoise.android.state.NetworkPolicyController
import dev.ipf.whitenoise.android.state.NetworkPolicyGateway
import dev.ipf.whitenoise.android.state.NetworkProxyOption
import dev.ipf.whitenoise.android.state.NetworkProxyUiState
import dev.ipf.whitenoise.android.state.ORBOT_DEFAULT_ENDPOINT
import dev.ipf.whitenoise.android.state.RecordingIdentityLoginCalls
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.signInTestAppState
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.common.STARTUP_RESET_NETWORK_POLICY_TEST_TAG
import dev.ipf.whitenoise.android.ui.common.STARTUP_RETRY_TEST_TAG
import dev.ipf.whitenoise.android.ui.common.StartupFailureRoute
import dev.ipf.whitenoise.android.ui.common.StartupFailureScreen
import dev.ipf.whitenoise.android.ui.conversation.LocalShellPlaybackHost
import dev.ipf.whitenoise.android.ui.conversation.ShellLeaveDestination
import dev.ipf.whitenoise.android.ui.conversation.ShellPlaybackHost
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail
import dev.ipf.whitenoise.android.ui.navigation.ShellRoute
import dev.ipf.whitenoise.android.ui.onboarding.OnboardingContent
import dev.ipf.whitenoise.android.ui.onboarding.OnboardingRoute
import dev.ipf.whitenoise.android.ui.onboarding.WelcomeScreen
import dev.ipf.whitenoise.android.ui.onboarding.assertWelcomeActionsAtBottom
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import dev.ipf.whitenoise.android.ui.screenshot.awaitDeliveryStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

/** Visual and layout coverage for Tor (Orbot) and SOCKS5 proxy UI, pre-login entry, push hint, and recovery. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class NetworkProxyScreenScreenshotTest : ShotsComposeV2Test() {
    /** Without a key the push store reports a failed import, and its Retry card appears once that check finishes. */
    @get:Rule
    val pushTokenKey = PushTokenKeyRule()

    /** Renders Tor (Orbot) mode with Orbot installed and a successful Tor probe on AMOLED. */
    @Test fun torOrbotConnectedAmoled() {
        val tor = NetworkStatusFfi(NetworkModeFfi.REQUIRED, ORBOT_DEFAULT_ENDPOINT, false, true)
        val controller =
            NetworkPolicyController(
                gateway = StaticNetworkPolicyGateway(installed = tor, saved = tor, orbotInstalled = true),
                initialState =
                    NetworkProxyUiState(
                        loaded = true,
                        liveStatus = tor,
                        savedStatus = tor,
                        selectedOption = NetworkProxyOption.TorOrbot,
                        orbotInstalled = true,
                        checkOutcome = NetworkCheckOutcomeFfi.TOR,
                    ),
            )
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true) {
                NetworkProxyScreenContent(controller = controller, onBack = {})
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("network_proxy.orbot_action").assertIsDisplayed()
        composeRule.onNodeWithTag("network_proxy.check_result").assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/network_proxy_tor_orbot_amoled.png")
    }

    /** Renders Tor (Orbot) mode in Light theme when Orbot is not installed. */
    @Test fun torOrbotMissingLight() {
        val direct = NetworkStatusFfi(NetworkModeFfi.OFF, null, false, false)
        val controller =
            NetworkPolicyController(
                gateway = StaticNetworkPolicyGateway(installed = direct, saved = direct, orbotInstalled = false),
                initialState =
                    NetworkProxyUiState(
                        loaded = true,
                        liveStatus = direct,
                        savedStatus = direct,
                        selectedOption = NetworkProxyOption.TorOrbot,
                        orbotInstalled = false,
                    ),
            )
        composeRule.setContent {
            ShotsTheme(darkTheme = false) {
                NetworkProxyScreenContent(controller = controller, onBack = {})
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("network_proxy.orbot_action").assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/network_proxy_tor_orbot_light.png")
    }

    /** Renders Custom SOCKS5 with a saved numeric endpoint and credentials-saved caption on AMOLED. */
    @Test fun customSocks5SavedCredentialsAmoled() {
        val custom = NetworkStatusFfi(NetworkModeFfi.REQUIRED, "10.0.0.2:1080", true, true)
        val controller =
            NetworkPolicyController(
                gateway = StaticNetworkPolicyGateway(installed = custom, saved = custom, orbotInstalled = false),
                initialState =
                    NetworkProxyUiState(
                        loaded = true,
                        liveStatus = custom,
                        savedStatus = custom,
                        selectedOption = NetworkProxyOption.CustomSocks5,
                        customTorEgress = true,
                        savedAuthenticated = true,
                    ),
            )
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true) {
                NetworkProxyScreenContent(controller = controller, onBack = {})
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("network_proxy.endpoint_field").assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/network_proxy_custom_socks5_amoled.png")
    }

    /** Renders the Restart required callout and one-tap restart action on AMOLED. */
    @Test fun restartRequiredAmoled() {
        val direct = NetworkStatusFfi(NetworkModeFfi.OFF, null, false, false)
        val tor = NetworkStatusFfi(NetworkModeFfi.REQUIRED, ORBOT_DEFAULT_ENDPOINT, false, true)
        val controller =
            NetworkPolicyController(
                gateway = StaticNetworkPolicyGateway(installed = direct, saved = tor, orbotInstalled = true),
                initialState =
                    NetworkProxyUiState(
                        loaded = true,
                        liveStatus = direct,
                        savedStatus = tor,
                        selectedOption = NetworkProxyOption.TorOrbot,
                        orbotInstalled = true,
                        restartRequired = true,
                    ),
            )
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true) {
                NetworkProxyScreenContent(controller = controller, onBack = {})
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("network_proxy.restart_button").assertIsDisplayed().assertIsEnabled()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/network_proxy_restart_required_amoled.png")
    }

    /** Verifies RTL and 200% font scale layout of the Network & proxy screen on AMOLED. */
    @Test fun restartRequiredRtlLargeAmoled() {
        val direct = NetworkStatusFfi(NetworkModeFfi.OFF, null, false, false)
        val tor = NetworkStatusFfi(NetworkModeFfi.REQUIRED, ORBOT_DEFAULT_ENDPOINT, false, true)
        val controller =
            NetworkPolicyController(
                gateway = StaticNetworkPolicyGateway(installed = direct, saved = tor, orbotInstalled = true),
                initialState =
                    NetworkProxyUiState(
                        loaded = true,
                        liveStatus = direct,
                        savedStatus = tor,
                        selectedOption = NetworkProxyOption.TorOrbot,
                        orbotInstalled = true,
                        restartRequired = true,
                    ),
            )
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true, fontScale = 2f, rtl = true) {
                NetworkProxyScreenContent(controller = controller, onBack = {})
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("network_proxy.restart_button").assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/network_proxy_rtl_200_amoled.png")
    }

    /** Verifies the pre-login Network & proxy action on Welcome keeps Sign in/Sign up anchored at bottom. */
    @Test fun welcomeWithPreLoginNetworkProxyEntryAmoled() {
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true) {
                WelcomeScreen(
                    busy = false,
                    creatingIdentity = false,
                    onSignIn = {},
                    onSignUp = {},
                    savedAccounts = emptyList(),
                    reactivatingAccountLabel = null,
                    onContinueWithSavedAccount = {},
                    onRecoverSavedAccount = {},
                    offlineErrorVisible = false,
                    onOfflineRetry = {},
                    onOpenNetworkProxy = {},
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("onboarding.welcome.network_proxy").assertIsDisplayed().assertIsEnabled()
        composeRule.assertWelcomeActionsAtBottom()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/welcome_network_proxy_amoled.png")
    }

    /** Verifies Push notifications remains available with the privacy hint when a proxy is active. */
    @Test fun notificationDeliveryPushProxyHintAmoled() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val pushSettings = NotificationSettingsFfi("account", "11".repeat(32), true, nativePushEnabled = true)
        val fakeMarmot =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "notificationSettings" -> pushSettings
                    "toString" -> "PushHintFakeMarmot"
                    else -> null
                }
            } as MarmotInterface
        val state =
            WhiteNoiseAppState(
                context = app,
                draftStore = DraftStore.forContext(app),
                accountIdHexResolver = { "11".repeat(32) },
                accounts = emptyList(),
                activeAccountRef = "account",
                initialMarmotRuntime = AppMarmotRuntime("/tmp/push-hint", fakeMarmot),
                nativePushCapabilityResolver = { NativePushCapability.Available },
            )
        state.notificationDelivery.nativePushCapabilityCache.capability = NativePushCapability.Available
        state.notificationDelivery.backgroundConnectionEnabled = false
        state.notificationDelivery.localNotificationSettings = pushSettings
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true) {
                NotificationDeliveryScreen(
                    appState = state,
                    onBack = {},
                    proxyActiveOverride = true,
                )
            }
        }
        composeRule.awaitDeliveryStatus(state)
        composeRule.onNodeWithTag("notification-delivery.fcm").assertIsDisplayed()
        composeRule.onNodeWithTag("notification-delivery.proxy-hint").performScrollTo().assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/notification_delivery_push_proxy_hint_amoled.png")
    }

    /** Verifies StartupFailureScreen offers Switch to direct & retry on fail-closed proxy errors. */
    @Test fun startupFailureNetworkPolicyRecoveryAmoled() {
        val error =
            ErrorPresentation(
                message = AppText.Resource(R.string.network_proxy_startup_failure_message),
                report = "White Noise error report\noperation=NETWORK_POLICY_UNAVAILABLE",
                retryable = true,
                networkPolicyRecovery = true,
            )
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true) {
                StartupFailureScreen(
                    title = "White Noise couldn't start",
                    error = error,
                    onResetNetworkPolicy = {},
                    onRetry = {},
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(STARTUP_RESET_NETWORK_POLICY_TEST_TAG).assertIsDisplayed().assertIsEnabled()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/startup_failure_network_policy_recovery_amoled.png")
    }

    /** Verifies credentials clear on recreation while an edited custom endpoint draft is preserved. */
    @Test fun proxyCredentialsAreExcludedFromSavedInstanceState() {
        val custom = NetworkStatusFfi(NetworkModeFfi.REQUIRED, "10.0.0.2:1080", false, false)
        val gateway = StaticNetworkPolicyGateway(installed = custom, saved = custom, orbotInstalled = false)
        val restorationTester = StateRestorationTester(composeRule)
        restorationTester.setContent {
            val controller = remember(gateway) { NetworkPolicyController(gateway = gateway) }
            ShotsTheme(darkTheme = true, amoled = true) {
                NetworkProxyScreenContent(controller = controller, onBack = {})
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("network_proxy.endpoint_field").performScrollTo().performTextClearance()
        composeRule.onNodeWithTag("network_proxy.endpoint_field").performTextInput("10.0.0.9:1080")
        composeRule.onNodeWithTag("network_proxy.username_field").performScrollTo().performTextInput("proxyuser")
        composeRule.onNodeWithTag("network_proxy.password_field").performScrollTo().performTextInput("secret-pass")
        composeRule.waitForIdle()

        restorationTester.emulateSavedInstanceStateRestore()
        composeRule.waitForIdle()

        composeRule
            .onNodeWithTag("network_proxy.endpoint_field")
            .performScrollTo()
            .assertTextEquals("Proxy address", "Numeric IP and port, such as 127.0.0.1:1080", "10.0.0.9:1080")
        composeRule
            .onNodeWithTag("network_proxy.username_field")
            .performScrollTo()
            .assertTextEquals("Username (optional)", "")
        composeRule
            .onNodeWithTag("network_proxy.password_field")
            .performScrollTo()
            .assertTextEquals("Password (optional)", "")
    }

    /** Verifies StartupFailureRoute resets the saved policy before invoking bootstrap retry. */
    @Test fun startupFailureRouteResetsPolicyBeforeRetryingBootstrap() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val state =
            WhiteNoiseAppState(
                context = app,
                draftStore = DraftStore.forContext(app),
                accountIdHexResolver = { null },
                accounts = emptyList(),
                activeAccountRef = null,
            )
        val error =
            ErrorPresentation(
                message = AppText.Resource(R.string.network_proxy_startup_failure_message),
                report = "White Noise error report\noperation=NETWORK_POLICY_UNAVAILABLE",
                retryable = true,
                networkPolicyRecovery = true,
            )
        val events = mutableListOf<String>()
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true) {
                StartupFailureRoute(
                    title = "White Noise couldn't start",
                    appState = state,
                    error = error,
                    onShareDiagnostics = null,
                    resetPolicy = {
                        events += "reset"
                        Result.success(Unit)
                    },
                    onRetryBootstrap = { events += "retry" },
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(STARTUP_RESET_NETWORK_POLICY_TEST_TAG).performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("reset", "retry"), events)
    }

    /** Verifies StartupFailureRoute retry keeps running on the parent scope after Failed leaves composition. */
    @Test fun startupFailureRouteRetrySurvivesRouteDisposalOnParentScope() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val state =
            WhiteNoiseAppState(
                context = app,
                draftStore = DraftStore.forContext(app),
                accountIdHexResolver = { null },
                accounts = emptyList(),
                activeAccountRef = null,
            )
        val error =
            ErrorPresentation(
                message = AppText.Resource(R.string.network_proxy_startup_failure_message),
                report = "White Noise error report\noperation=NETWORK_POLICY_UNAVAILABLE",
                retryable = true,
                networkPolicyRecovery = false,
            )
        var showFailure by mutableStateOf(true)
        var retryCompleted = false
        composeRule.setContent {
            val parentScope = rememberCoroutineScope()
            ShotsTheme(darkTheme = true, amoled = true) {
                if (showFailure) {
                    StartupFailureRoute(
                        title = "White Noise couldn't start",
                        appState = state,
                        error = error,
                        onShareDiagnostics = null,
                        retryScope = parentScope,
                        onRetryBootstrap = {
                            showFailure = false
                            kotlinx.coroutines.yield()
                            retryCompleted = true
                        },
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(STARTUP_RETRY_TEST_TAG).performClick()
        composeRule.waitForIdle()
        assertEquals(false, showFailure)
        assertEquals(true, retryCompleted)
    }

    /** Verifies first-run Chats -> Sign in exposes the pre-login Network & proxy action through OnboardingRoute. */
    @Test fun onboardingRouteExposesNetworkProxyOnFirstRunSignIn() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val engine = RecordingIdentityLoginCalls(loginFails = { error("unexpected sign-in") })
        val state = signInTestAppState(app, engine)
        state.firstRunChats.updateNickname("Apricot Heron")
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true) {
                OnboardingRoute(state)
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(app.getString(R.string.first_run_sign_in_existing)).performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("onboarding.sign_in.network_proxy").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("network_proxy.list").assertIsDisplayed()
    }

    /** Verifies WelcomeScreen's pre-login Network & proxy action stays below top and inside side window insets. */
    @Test fun welcomeNetworkProxyBarRespectsTopAndHorizontalWindowInsets() {
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true) {
                WelcomeScreen(
                    busy = false,
                    creatingIdentity = false,
                    onSignIn = {},
                    onSignUp = {},
                    savedAccounts = emptyList(),
                    reactivatingAccountLabel = null,
                    onContinueWithSavedAccount = {},
                    onRecoverSavedAccount = {},
                    offlineErrorVisible = false,
                    onOfflineRetry = {},
                    onOpenNetworkProxy = {},
                    contentWindowInsets = WindowInsets(left = 24.dp, top = 48.dp, right = 24.dp, bottom = 0.dp),
                )
            }
        }
        composeRule.waitForIdle()
        val rootBounds = composeRule.onRoot().fetchSemanticsNode().boundsInRoot
        val proxyBounds =
            composeRule.onNodeWithTag("onboarding.welcome.network_proxy").fetchSemanticsNode().boundsInRoot
        val topInsetPx = with(composeRule.density) { 48.dp.toPx() }
        val sideInsetPx = with(composeRule.density) { 24.dp.toPx() }
        val maxRightPx = rootBounds.right - sideInsetPx
        org.junit.Assert.assertTrue(
            "Expected proxy button top (${proxyBounds.top}) >= top inset ($topInsetPx)",
            proxyBounds.top >= topInsetPx - 0.5f,
        )
        org.junit.Assert.assertTrue(
            "Expected proxy button right (${proxyBounds.right}) <= maxRight ($maxRightPx)",
            proxyBounds.right <= maxRightPx + 0.5f,
        )
    }

    /** Verifies Custom SOCKS5 enables FLAG_SECURE to prevent screen capture during credential entry. */
    @Test fun customSocks5EnablesWindowFlagSecureDuringCredentialEntry() {
        val direct = NetworkStatusFfi(NetworkModeFfi.OFF, null, false, false)
        val controller =
            NetworkPolicyController(
                gateway = StaticNetworkPolicyGateway(installed = direct, saved = direct, orbotInstalled = false),
                initialState =
                    NetworkProxyUiState(
                        loaded = true,
                        liveStatus = direct,
                        savedStatus = direct,
                        selectedOption = NetworkProxyOption.CustomSocks5,
                    ),
            )
        var hostActivity: Activity? = null
        composeRule.setContent {
            hostActivity = LocalActivity.current
            ShotsTheme(darkTheme = true, amoled = true) {
                NetworkProxyScreenContent(controller = controller, onBack = {})
            }
        }
        composeRule.waitForIdle()
        val flags = checkNotNull(hostActivity).window.attributes.flags
        org.junit.Assert.assertTrue(
            "Expected FLAG_SECURE while Custom SOCKS5 credentials form is shown",
            (flags and WindowManager.LayoutParams.FLAG_SECURE) != 0,
        )
    }

    /** Verifies Push notifications remains selectable when notification permission is granted and proxy is active. */
    @Test fun pushDeliveryRemainsEnabledWithProxyHintWhenNotificationPermissionGranted() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val pushSettings = NotificationSettingsFfi("account", "11".repeat(32), true, nativePushEnabled = true)
        val fakeMarmot =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "notificationSettings" -> pushSettings
                    "toString" -> "PushEnabledFakeMarmot"
                    else -> null
                }
            } as MarmotInterface
        val state =
            WhiteNoiseAppState(
                context = app,
                draftStore = DraftStore.forContext(app),
                accountIdHexResolver = { "11".repeat(32) },
                accounts = emptyList(),
                activeAccountRef = "account",
                initialMarmotRuntime = AppMarmotRuntime("/tmp/push-enabled", fakeMarmot),
                nativePushCapabilityResolver = { NativePushCapability.Available },
            )
        state.notificationDelivery.nativePushCapabilityCache.capability = NativePushCapability.Available
        state.notificationDelivery.backgroundConnectionEnabled = false
        state.notificationDelivery.localNotificationSettings = pushSettings
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true) {
                NotificationDeliveryScreen(
                    appState = state,
                    onBack = {},
                    proxyActiveOverride = true,
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("notification-delivery.fcm").assertIsDisplayed().assertIsEnabled()
        composeRule.onNodeWithTag("notification-delivery.proxy-hint").performScrollTo().assertIsDisplayed()
    }

    /** Verifies saving from a scrolled Custom SOCKS5 form scrolls up to reveal the Restart required callout. */
    @Test fun savingFromScrolledCustomFormRevealsRestartCallout() {
        val direct = NetworkStatusFfi(NetworkModeFfi.OFF, null, false, false)
        val controller =
            NetworkPolicyController(
                gateway =
                    StaticNetworkPolicyGateway(
                        installed = direct,
                        saved = direct,
                        orbotInstalled = false,
                        saveOutcome = NetworkPolicySaveFfi.SAVED_FOR_RESTART,
                    ),
                initialState =
                    NetworkProxyUiState(
                        loaded = true,
                        liveStatus = direct,
                        savedStatus = direct,
                        selectedOption = NetworkProxyOption.CustomSocks5,
                    ),
            )
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true, fontScale = 2f) {
                NetworkProxyScreenContent(controller = controller, onBack = {})
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("network_proxy.list").performScrollToNode(hasTestTag("network_proxy.onion_note"))
        composeRule.onNodeWithTag("network_proxy.save_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("network_proxy.restart_button").assertIsDisplayed()
    }
}

/** Behavioral Compose regression tests for Network & proxy form recovery, save sync, and top-bar fit. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class NetworkProxyScreenBehaviorTest : ShotsComposeV2Test() {
    /** Checks that canceling recovery preserves unsaved SOCKS5 inputs and explicit discard leaves without saving. */
    @Test fun cancellingRelayRecoveryKeepsUnsavedProxyCredentials() {
        val saved = NetworkStatusFfi(NetworkModeFfi.REQUIRED, "10.0.0.2:1080", false, false)
        val gateway = StaticNetworkPolicyGateway(installed = saved, saved = saved, orbotInstalled = false)
        val controller = NetworkPolicyController(gateway = gateway)
        val app = ApplicationProvider.getApplicationContext<Application>()
        val host = ShellPlaybackHost(UiOtherFixtures.appState(app, activeAccountRef = null)) {}
        var exits = 0
        val requestExit = {
            host.runAfterLeaveGuards(ShellLeaveDestination.AccountRelays) { discard ->
                discard()
                exits++
            }
        }
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true) {
                CompositionLocalProvider(LocalShellPlaybackHost provides host) {
                    NetworkProxyScreenContent(controller = controller, onBack = {})
                }
            }
        }
        val username = composeRule.onNodeWithTag("network_proxy.username_field")
        val password = composeRule.onNodeWithTag("network_proxy.password_field")
        username.performScrollTo().performTextInput("draft-user")
        password.performScrollTo().performTextInput("draft-password")
        composeRule.runOnIdle(requestExit)
        composeRule.onNodeWithTag("confirmation.cancel").assertIsDisplayed().performClick()
        username.assertTextContains("draft-user")
        composeRule.onNodeWithTag("network_proxy.save_button").assertIsEnabled()
        composeRule.runOnIdle {
            assertEquals(0, exits)
            assertEquals(null, gateway.lastSavedPolicy)
        }

        composeRule.runOnIdle(requestExit)
        composeRule.onNodeWithTag("confirmation.confirm").assertIsDisplayed().performClick()
        composeRule.runOnIdle {
            assertEquals(1, exits)
            assertEquals(null, gateway.lastSavedPolicy)
        }
    }

    @Test fun relayRecoveryProtectsHiddenProxyCredentialsAfterSwitchingToDirect() {
        val saved = NetworkStatusFfi(NetworkModeFfi.OFF, null, false, false)
        val gateway = StaticNetworkPolicyGateway(saved, saved, orbotInstalled = false)
        val controller = NetworkPolicyController(gateway)
        val app = ApplicationProvider.getApplicationContext<Application>()
        val host = ShellPlaybackHost(UiOtherFixtures.appState(app, activeAccountRef = null)) {}
        var exits = 0
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true) {
                CompositionLocalProvider(LocalShellPlaybackHost provides host) {
                    NetworkProxyScreenContent(controller = controller, onBack = {})
                }
            }
        }
        val list = composeRule.onNodeWithTag("network_proxy.list")
        val custom = "network_proxy.mode.custom"
        val direct = "network_proxy.mode.direct"
        list.performScrollToNode(hasTestTag(custom))
        composeRule.onNodeWithTag(custom).performClick()
        val username = composeRule.onNodeWithTag("network_proxy.username_field")
        username.performScrollTo().performTextInput("draft-user")
        composeRule.onNodeWithTag("network_proxy.password_field").performScrollTo().performTextInput("draft-password")
        list.performScrollToNode(hasTestTag(direct))
        composeRule.onNodeWithTag(direct).performClick()
        composeRule.onNodeWithTag("network_proxy.save_button").assertIsNotEnabled()

        composeRule.runOnIdle {
            host.runAfterLeaveGuards(ShellLeaveDestination.AccountRelays) { exits++ }
            assertEquals(0, exits)
        }
        composeRule.onNodeWithTag("confirmation.cancel").assertIsDisplayed().performClick()
        list.performScrollToNode(hasTestTag(custom))
        composeRule.onNodeWithTag(custom).performClick()
        username.performScrollTo().assertTextContains("draft-user")
        composeRule
            .onNodeWithTag("network_proxy.endpoint_field")
            .performScrollTo()
            .performTextReplacement("10.0.0.2:1080")
        composeRule.onNodeWithTag("network_proxy.save_button").performClick()
        composeRule.runOnIdle {
            assertEquals(0, exits)
            assertEquals("draft-user", gateway.lastSavedPolicy?.username)
            assertEquals("draft-password", gateway.lastSavedPolicy?.password)
        }
    }

    /** Keep editing preserves a DNS-only change even while Direct hides the toggle and disables Save. */
    @Test fun relayRecoveryProtectsHiddenRemoteDnsAfterSwitchingToDirect() {
        val saved = NetworkStatusFfi(NetworkModeFfi.OFF, null, false, false)
        val gateway = StaticNetworkPolicyGateway(saved, saved, orbotInstalled = false)
        val controller = NetworkPolicyController(gateway)
        val app = ApplicationProvider.getApplicationContext<Application>()
        val host = ShellPlaybackHost(UiOtherFixtures.appState(app, activeAccountRef = null)) {}
        var exits = 0
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true) {
                CompositionLocalProvider(LocalShellPlaybackHost provides host) {
                    NetworkProxyScreenContent(controller = controller, onBack = {})
                }
            }
        }
        val list = composeRule.onNodeWithTag("network_proxy.list")
        val custom = "network_proxy.mode.custom"
        val direct = "network_proxy.mode.direct"
        list.performScrollToNode(hasTestTag(custom))
        composeRule.onNodeWithTag(custom).performClick()
        val dns = "network_proxy.tor_dns_switch"
        list.performScrollToNode(hasTestTag(dns))
        composeRule.onNodeWithTag(dns).performClick()
        composeRule.runOnIdle { assertEquals(true, controller.uiState.customTorEgress) }
        list.performScrollToNode(hasTestTag(direct))
        composeRule.onNodeWithTag(direct).performClick()
        composeRule.onNodeWithTag("network_proxy.save_button").assertIsNotEnabled()

        composeRule.runOnIdle {
            host.runAfterLeaveGuards(ShellLeaveDestination.AccountRelays) { exits++ }
            assertEquals(0, exits)
        }
        composeRule.onNodeWithTag("confirmation.cancel").assertIsDisplayed().performClick()
        list.performScrollToNode(hasTestTag(custom))
        composeRule.onNodeWithTag(custom).performClick()
        list.performScrollToNode(hasTestTag(dns))
        composeRule.runOnIdle {
            assertEquals(true, controller.uiState.customTorEgress)
            assertEquals(0, exits)
        }
    }

    @Test fun keepingProxyEditsCancelsRecoveryBeforeSaveCompletes() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val host = ShellPlaybackHost(UiOtherFixtures.appState(app, activeAccountRef = null)) {}
        var exits = 0
        var state by mutableStateOf(NetworkProxyUiState(loaded = true, saving = true))
        var hasChanges by mutableStateOf(true)
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true) {
                CompositionLocalProvider(LocalShellPlaybackHost provides host) {
                    NetworkProxyRelayRecoveryGuard(state, hasChanges, onDiscard = {})
                }
            }
        }
        composeRule.runOnIdle { host.runAfterLeaveGuards(ShellLeaveDestination.AccountRelays) { exits++ } }
        val cancel = composeRule.onNodeWithTag("confirmation.cancel").assertIsDisplayed()
        composeRule.mainClock.autoAdvance = false
        try {
            cancel.performClick()
            composeRule.runOnIdle {
                state = state.copy(saving = false)
                hasChanges = false
            }
            composeRule.mainClock.advanceTimeBy(800)
            composeRule.runOnIdle {
                assertEquals(0, exits)
                host.runAfterLeaveGuards(ShellLeaveDestination.AccountRelays) { exits++ }
                assertEquals(1, exits)
            }
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
    }

    /** Verifies that a retained Network & proxy page restores the saved endpoint after discarding its edit. */
    @Test fun returningFromRelayRecoveryRestoresTheSavedProxyEndpoint() {
        val canonicalEndpoint = "10.0.0.2:1080"
        val draftEndpoint = "10.0.0.9:1080"
        val saved = NetworkStatusFfi(NetworkModeFfi.REQUIRED, canonicalEndpoint, false, false)
        val gateway = StaticNetworkPolicyGateway(installed = saved, saved = saved, orbotInstalled = false)
        val app = ApplicationProvider.getApplicationContext<Application>()
        val host = ShellPlaybackHost(UiOtherFixtures.appState(app, activeAccountRef = null)) {}
        val proxy = ShellRoute.Settings(SettingsDetail.NetworkProxy)
        val relays = ShellRoute.Settings(SettingsDetail.Relays)
        var places by mutableStateOf(listOf(proxy))
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true) {
                CompositionLocalProvider(LocalShellPlaybackHost provides host) {
                    val pageState = rememberSettingsPageState(places)
                    val place = places.last()
                    pageState.SaveableStateProvider(settingsPageStateKey(place)) {
                        if (place == proxy) {
                            val controller = remember(gateway) { NetworkPolicyController(gateway) }
                            NetworkProxyScreenContent(controller = controller, onBack = {})
                        }
                    }
                }
            }
        }
        val endpoint = composeRule.onNodeWithTag("network_proxy.endpoint_field")
        val save = composeRule.onNodeWithTag("network_proxy.save_button")
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText(canonicalEndpoint).fetchSemanticsNodes().isNotEmpty()
        }
        endpoint.performScrollTo().assertTextContains(canonicalEndpoint).performTextReplacement(draftEndpoint)
        save.assertIsEnabled()
        composeRule.runOnIdle {
            host.runAfterLeaveGuards(ShellLeaveDestination.AccountRelays) { discard ->
                discard()
                places = listOf(proxy, relays)
            }
        }
        composeRule.onNodeWithTag("confirmation.confirm").assertIsDisplayed().performClick()
        composeRule.runOnIdle {
            assertEquals(listOf(proxy, relays), places)
            assertEquals(null, gateway.lastSavedPolicy)
            places = places.dropLast(1)
        }
        endpoint.performScrollTo().assertTextContains(canonicalEndpoint)
        save.assertIsNotEnabled()
    }

    /** An in-flight read does not delay a Relays jump when the proxy form has no edits. */
    @Test fun cleanProxyAllowsRelayRecoveryDuringLoad() {
        relayRecoveryDuringCleanProxyOperation(NetworkProxyUiState(loading = true), exitsImmediately = true)
    }

    /** An in-flight connection test does not delay a Relays jump when the proxy form has no edits. */
    @Test fun cleanProxyAllowsRelayRecoveryDuringConnectionTest() {
        relayRecoveryDuringCleanProxyOperation(
            NetworkProxyUiState(loaded = true, checking = true),
            exitsImmediately = true,
        )
    }

    /** A real process restart keeps the current navigation blocked until the restart reports failure. */
    @Test fun cleanProxyDefersRelayRecoveryDuringRestart() {
        relayRecoveryDuringCleanProxyOperation(
            NetworkProxyUiState(loaded = true, restarting = true),
            exitsImmediately = false,
        )
    }

    /** Drives explicit completion after the first verdict to catch a second, unwanted navigation. */
    private fun relayRecoveryDuringCleanProxyOperation(
        operation: NetworkProxyUiState,
        exitsImmediately: Boolean,
    ) {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val host = ShellPlaybackHost(UiOtherFixtures.appState(app, activeAccountRef = null)) {}
        var exits = 0
        var state by mutableStateOf(operation)
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true) {
                CompositionLocalProvider(LocalShellPlaybackHost provides host) {
                    NetworkProxyRelayRecoveryGuard(state, hasChanges = false, onDiscard = {})
                }
            }
        }
        composeRule.runOnIdle {
            host.runAfterLeaveGuards(ShellLeaveDestination.AccountRelays) { exits++ }
            assertEquals(if (exitsImmediately) 1 else 0, exits)
            state = NetworkProxyUiState(loaded = true)
        }
        composeRule.runOnIdle { assertEquals(1, exits) }
    }

    /** Verifies saving credentials clears both fields while keeping the saved-and-active confirmation visible. */
    @Test fun savingCredentialsClearsBothFieldsAndKeepsSavedConfirmation() {
        val direct = NetworkStatusFfi(NetworkModeFfi.OFF, null, false, false)
        val controller =
            NetworkPolicyController(
                gateway =
                    StaticNetworkPolicyGateway(
                        installed = direct,
                        saved = direct,
                        orbotInstalled = false,
                        saveOutcome = NetworkPolicySaveFfi.INSTALLED,
                    ),
                initialState =
                    NetworkProxyUiState(
                        loaded = true,
                        liveStatus = direct,
                        savedStatus = direct,
                        selectedOption = NetworkProxyOption.CustomSocks5,
                    ),
            )
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true) {
                NetworkProxyScreenContent(controller = controller, onBack = {}, handleSystemBack = true)
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("network_proxy.username_field").performScrollTo().performTextInput("alice")
        composeRule.onNodeWithTag("network_proxy.password_field").performScrollTo().performTextInput("secret")
        composeRule.onNodeWithTag("network_proxy.save_button").performClick()
        composeRule.waitForIdle()

        composeRule
            .onNodeWithTag("network_proxy.username_field")
            .performScrollTo()
            .assertTextEquals("Username (optional)", "")
        composeRule
            .onNodeWithTag("network_proxy.password_field")
            .performScrollTo()
            .assertTextEquals(
                "Password (optional)",
                "Credentials are saved. Re-enter both to keep or change them.",
                "",
            )
        composeRule
            .onNodeWithTag("network_proxy.list")
            .performScrollToNode(hasTestTag("network_proxy.saved_confirmation"))
        composeRule.onNodeWithTag("network_proxy.saved_confirmation").assertIsDisplayed()
    }

    /** A failed policy read offers a repair, but the untouched live Direct form contains no edits to lose. */
    @Test fun untouchedDirectRecoverySkipsDiscardAndKeepsSaveEnabled() {
        val direct = NetworkStatusFfi(NetworkModeFfi.OFF, null, false, false)
        val gateway = StaticNetworkPolicyGateway(installed = direct, saved = direct, orbotInstalled = false)
        gateway.failSavedRead = true
        val controller = NetworkPolicyController(gateway = gateway)
        val app = ApplicationProvider.getApplicationContext<Application>()
        val host = ShellPlaybackHost(UiOtherFixtures.appState(app, activeAccountRef = null)) {}
        var exits = 0
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true) {
                CompositionLocalProvider(LocalShellPlaybackHost provides host) {
                    NetworkProxyScreenContent(controller = controller, onBack = {})
                }
            }
        }
        composeRule.onNodeWithTag("network_proxy.load_error").assertIsDisplayed()
        composeRule.onNodeWithTag("network_proxy.save_button").assertIsEnabled()
        composeRule.runOnIdle { host.runAfterLeaveGuards(ShellLeaveDestination.AccountRelays) { exits++ } }
        composeRule.onNodeWithTag("confirmation.cancel").assertDoesNotExist()
        composeRule.runOnIdle { assertEquals(1, exits) }
    }

    /** Verifies a saved-policy read failure with an active proxy shows Retry and still lets the user save Direct. */
    @Test fun savedPolicyReadFailureWithLiveProxyAllowsSavingDirectAndRetry() {
        val liveTor = NetworkStatusFfi(NetworkModeFfi.REQUIRED, ORBOT_DEFAULT_ENDPOINT, false, true)
        val gateway =
            StaticNetworkPolicyGateway(
                installed = liveTor,
                saved = liveTor,
                orbotInstalled = true,
                saveOutcome = NetworkPolicySaveFfi.SAVED_FOR_RESTART,
            ).apply { failSavedRead = true }
        val controller = NetworkPolicyController(gateway = gateway)
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true) {
                NetworkProxyScreenContent(controller = controller, onBack = {}, handleSystemBack = true)
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("network_proxy.load_error").assertIsDisplayed()
        composeRule.onNodeWithTag("network_proxy.load_retry").assertIsDisplayed()

        composeRule.onNodeWithText("Direct").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("network_proxy.save_button").assertIsEnabled().performClick()
        composeRule.waitForIdle()

        assertEquals(NetworkModeFfi.OFF, gateway.lastSavedPolicy?.mode)
        composeRule.onNodeWithTag("network_proxy.restart_callout").assertIsDisplayed()
    }

    /** Verifies saving an edited custom endpoint keeps the new address in the field and disables Save. */
    @Test fun savingEditedCustomEndpointKeepsNewAddressAndDisablesSave() {
        val initial = NetworkStatusFfi(NetworkModeFfi.REQUIRED, "10.0.0.2:1080", false, false)
        val gateway =
            StaticNetworkPolicyGateway(
                installed = initial,
                saved = initial,
                orbotInstalled = false,
                saveOutcome = NetworkPolicySaveFfi.SAVED_FOR_RESTART,
            )
        val controller = NetworkPolicyController(gateway = gateway)
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true) {
                NetworkProxyScreenContent(controller = controller, onBack = {})
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("network_proxy.endpoint_field").performScrollTo().performTextClearance()
        composeRule.onNodeWithTag("network_proxy.endpoint_field").performTextInput("10.0.0.9:1080")
        composeRule.onNodeWithTag("network_proxy.username_field").performScrollTo().performTextInput("alice")
        composeRule.onNodeWithTag("network_proxy.password_field").performScrollTo().performTextInput("secret")
        composeRule.onNodeWithTag("network_proxy.save_button").assertIsEnabled().performClick()
        composeRule.waitForIdle()

        assertEquals("10.0.0.9:1080", gateway.lastSavedPolicy?.proxyEndpoint)
        composeRule
            .onNodeWithTag("network_proxy.endpoint_field")
            .performScrollTo()
            .assertTextEquals("Proxy address", "Numeric IP and port, such as 127.0.0.1:1080", "10.0.0.9:1080")
        composeRule.onNodeWithTag("network_proxy.save_button").assertIsNotEnabled()
    }

    /** Verifies saving Tor (Orbot) does not copy Orbot's port into the Custom SOCKS5 endpoint field. */
    @Test fun savingTorOrbotKeepsDefaultCustomSocks5Endpoint() {
        val direct = NetworkStatusFfi(NetworkModeFfi.OFF, null, false, false)
        val gateway =
            StaticNetworkPolicyGateway(
                installed = direct,
                saved = direct,
                orbotInstalled = true,
                saveOutcome = NetworkPolicySaveFfi.SAVED_FOR_RESTART,
            )
        val controller = NetworkPolicyController(gateway = gateway)
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true) {
                NetworkProxyScreenContent(controller = controller, onBack = {})
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Tor (Orbot)").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("network_proxy.save_button").assertIsEnabled().performClick()
        composeRule.waitForIdle()

        assertEquals(ORBOT_DEFAULT_ENDPOINT, gateway.lastSavedPolicy?.proxyEndpoint)
        composeRule.onNodeWithText("Custom SOCKS5").performClick()
        composeRule.waitForIdle()
        composeRule
            .onNodeWithTag("network_proxy.endpoint_field")
            .performScrollTo()
            .assertTextEquals(
                "Proxy address",
                "Numeric IP and port, such as 127.0.0.1:1080",
                DEFAULT_CUSTOM_SOCKS5_ENDPOINT,
            )
    }

    /** Verifies Sign in keeps its title on one unclipped line beside the proxy action at 200% font scale. */
    @Test fun signInTopBarActionDoesNotOverlapTitleAt200PercentFontScale() {
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true, fontScale = 2f) {
                OnboardingContent(
                    creatingIdentity = false,
                    signingInBusy = false,
                    onIdentityChange = {},
                    onCreateIdentity = {},
                    onImportIdentity = {},
                    signingInState = remember { mutableStateOf(true) },
                    onOpenNetworkProxy = {},
                )
            }
        }
        composeRule.waitForIdle()
        val titleNode =
            composeRule
                .onAllNodesWithText("Sign in")
                .fetchSemanticsNodes()
                .minBy { it.boundsInRoot.top }
        val titleBounds = titleNode.boundsInRoot
        val proxyBounds =
            composeRule
                .onNodeWithTag("onboarding.sign_in.network_proxy")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
        assertEquals(
            "Expected Sign in title ($titleBounds) not to overlap proxy action ($proxyBounds)",
            true,
            titleBounds.right <= proxyBounds.left,
        )
        val layouts = mutableListOf<TextLayoutResult>()
        titleNode.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        val layout = layouts.single()
        val lineWidth = layout.getLineRight(0) - layout.getLineLeft(0)
        val maxSlotWidth = layout.layoutInput.constraints.maxWidth
        assertEquals("Expected Sign in title to stay on one line at 200% font scale", 1, layout.lineCount)
        assertFalse(
            "Expected Sign in title to fit vertically and without ellipsis at 200% font scale",
            layout.didOverflowHeight || layout.isLineEllipsized(0),
        )
        assertEquals(
            "Expected Sign in title ($lineWidth px) to fit within its top-bar slot ($maxSlotWidth px)",
            true,
            lineWidth <= maxSlotWidth + 0.5f,
        )
    }
}

private class StaticNetworkPolicyGateway(
    private var installed: NetworkStatusFfi?,
    private var saved: NetworkStatusFfi?,
    private val orbotInstalled: Boolean,
    private val saveOutcome: NetworkPolicySaveFfi = NetworkPolicySaveFfi.SAVED_FOR_RESTART,
) : NetworkPolicyGateway {
    var failSavedRead: Boolean = false
    var lastSavedPolicy: NetworkPolicyFfi? = null

    override suspend fun installedStatus(): NetworkStatusFfi? = installed

    override suspend fun loadSavedPolicy(): NetworkStatusFfi? {
        if (failSavedRead) error("saved policy unreadable")
        return saved
    }

    override suspend fun savePolicy(policy: NetworkPolicyFfi): NetworkPolicySaveFfi {
        lastSavedPolicy = policy
        val status =
            if (policy.mode == NetworkModeFfi.OFF) {
                NetworkStatusFfi(NetworkModeFfi.OFF, null, authenticated = false, torEgress = false)
            } else {
                NetworkStatusFfi(
                    mode = NetworkModeFfi.REQUIRED,
                    proxyEndpoint = policy.proxyEndpoint,
                    authenticated = policy.username.isNotEmpty() && policy.password.isNotEmpty(),
                    torEgress = policy.torEgress,
                )
            }
        saved = status
        if (saveOutcome == NetworkPolicySaveFfi.INSTALLED) installed = status
        return saveOutcome
    }

    override suspend fun checkPolicy(policy: NetworkPolicyFfi) = NetworkCheckOutcomeFfi.TOR

    override suspend fun isOrbotInstalled(): Boolean = orbotInstalled

    override fun openOrbot(): Boolean = true

    override fun openOrbotDownload(): Boolean = true

    override suspend fun restartProcess(): Boolean = true
}
