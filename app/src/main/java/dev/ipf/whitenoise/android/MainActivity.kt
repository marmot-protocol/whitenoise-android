package dev.ipf.whitenoise.android

import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import dev.ipf.marmotkit.HostPerformanceOperationFfi
import dev.ipf.marmotkit.HostPerformanceOutcomeFfi
import dev.ipf.whitenoise.android.amber.AmberActivityCoordinator
import dev.ipf.whitenoise.android.audio.clearMicrophoneRecovery
import dev.ipf.whitenoise.android.core.DateTimeFormatState
import dev.ipf.whitenoise.android.diagnostics.AndroidFramePerformanceReporter
import dev.ipf.whitenoise.android.diagnostics.FramePerformanceCallbackGuard
import dev.ipf.whitenoise.android.notifications.NotificationInboundState
import dev.ipf.whitenoise.android.notifications.NotificationNavigation
import dev.ipf.whitenoise.android.notifications.NotificationProfileTileRoute
import dev.ipf.whitenoise.android.notifications.NotificationTapTokens
import dev.ipf.whitenoise.android.notifications.NotificationTarget
import dev.ipf.whitenoise.android.notifications.PinnedShortcutTapGate
import dev.ipf.whitenoise.android.notifications.PinnedShortcutTapState
import dev.ipf.whitenoise.android.notifications.SignInAlertNavigation
import dev.ipf.whitenoise.android.notifications.notificationTapLifecycle
import dev.ipf.whitenoise.android.notifications.routeInboundIntent
import dev.ipf.whitenoise.android.notifications.startNotificationRouteTrace
import dev.ipf.whitenoise.android.share.ShareRequest
import dev.ipf.whitenoise.android.share.parseShareRequest
import dev.ipf.whitenoise.android.state.APP_LOCK_ALLOWED_AUTHENTICATORS
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.AppThemeMode
import dev.ipf.whitenoise.android.state.BubbleTheme
import dev.ipf.whitenoise.android.state.ChatScreenshotPreferences
import dev.ipf.whitenoise.android.state.HostPerformanceAttemptSlot
import dev.ipf.whitenoise.android.state.HostPerformanceRuntimeOwner
import dev.ipf.whitenoise.android.state.WarmResumeTrace
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.actionColorArgb
import dev.ipf.whitenoise.android.state.shouldReattachAppUnlockPrompt
import dev.ipf.whitenoise.android.state.signInAlerts
import dev.ipf.whitenoise.android.ui.WhiteNoiseApp
import dev.ipf.whitenoise.android.ui.common.ProvideWindowLayout
import dev.ipf.whitenoise.android.ui.common.releaseSecureFlag
import dev.ipf.whitenoise.android.ui.common.retainSecureFlag
import dev.ipf.whitenoise.android.ui.keyboard.appLockShortcutRouter
import dev.ipf.whitenoise.android.ui.keyboard.installHardwareShortcuts
import dev.ipf.whitenoise.android.ui.navigation.MainShellStateHolder
import dev.ipf.whitenoise.android.ui.navigation.WarmResumeLifecycleClass
import dev.ipf.whitenoise.android.ui.navigation.warmResumeActivityLifecycleClass
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import dev.ipf.whitenoise.android.updates.AppUpdateTapState
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher

class MainActivity : AppCompatActivity() {
    private val activityCreatedAtElapsedMs = SystemClock.elapsedRealtime()
    private val profileLinks = ActivityProfileLinkState()
    private val notificationInboundState: NotificationInboundState by viewModels()
    private val inboundNotificationTarget: NotificationTarget?
        get() = notificationInboundState.target
    private val inboundNotificationRequestId: Long
        get() = notificationInboundState.requestId
    private val notificationProfileTileRoute: NotificationProfileTileRoute by viewModels()
    private val appUpdateTaps: AppUpdateTapState by viewModels()
    private val launchReplay =
        LaunchIntentReplay({ notificationInboundState.routeGeneration }) {
            listOf(inboundNotificationTarget, pendingPinTapState.held, appState.signInAlerts.devicesRequest) +
                listOf(appUpdateTaps.route, notificationProfileTileRoute.route, mainShellStateHolder.unsavedShareRoute)
        }

    /** Pending launcher capabilities belong to this task's retained owner, never saved instance state. */
    private val pendingPinTapState: PinnedShortcutTapState by viewModels()

    /** Holds pin taps while the App Lock decision loads and parses them under the decided state. */
    private val pinTapGate by lazy { PinnedShortcutTapGate(appState, pendingPinTapState) }
    private lateinit var appUnlockPrompt: BiometricPrompt
    private val appUnlockCryptoGate by lazy(::AppUnlockCryptoGate)
    private var attachedAppUnlockSessionId: Long? = null
    private val appUnlockHostId = appUnlockHostIds.incrementAndGet()
    private val appUnlockPromptHostState: AppUnlockPromptHostState by viewModels()
    private var attachedAppUnlockHostId: Long? = null
    private val appLockBackgroundSecureFlag = AppLockBackgroundSecureFlag { window }
    private var recentsPreferenceSecureFlagRetained = false
    private val foregroundConversationDismissal = ForegroundConversationDismissalCoordinator()
    private val allowChatScreenshotsCallback: (Boolean) -> Unit = { enabled ->
        applyRecentsPreferenceSecureFlag(allowChatScreenshots = enabled)
    }
    private lateinit var notificationTapTokens: NotificationTapTokens
    private lateinit var appState: WhiteNoiseAppState

    // Hardware keyboard shortcuts (#4005), held while App Lock is shown or still deciding.
    internal val hardwareShortcuts = appLockShortcutRouter { appState.appLock }
    private lateinit var amberSignerLauncher: ActivityResultLauncher<Intent>
    private var warmResumeTraceToken = 0
    private var warmResumeEpoch by mutableIntStateOf(0)
    private var warmResumeLifecycleClass = WarmResumeLifecycleClass.ColdProcessStart
    private var mainShellHolderCreatedForActivity = false
    private var splashHostReadyRecorded = false
    private var fontsHostReadyRecorded = false
    private val foregroundHostReady = HostPerformanceAttemptSlot()
    private var framePerformanceReporter: AndroidFramePerformanceReporter? = null
    private var framePerformanceCallbackGuard: FramePerformanceCallbackGuard<HostPerformanceRuntimeOwner>? = null
    private val mainShellStateHolder: MainShellStateHolder by viewModels {
        MainShellStateHolder.Factory(
            appState = appState,
            processState = (application as WhiteNoiseApplication).mainShellProcessState,
            onHolderCreated = { mainShellHolderCreatedForActivity = true },
        )
    }
    private var inboundShareRequest: ShareRequest?
        get() = mainShellStateHolder.inboundShareRequest.value
        set(value) {
            mainShellStateHolder.acceptInboundShareRequest(value)
        }

    /** Exposes the route-owning request to lifecycle instrumentation without exposing its payload to saved state. */
    internal val pendingInboundShareRequestForTest: ShareRequest?
        get() = mainShellStateHolder.visibleShareRequest

    /** Simulates the route acknowledgement used by lifecycle instrumentation. */
    internal fun acknowledgeInboundShareForTest(requestId: String) {
        mainShellStateHolder.clearPendingShareRequest(requestId)
    }

    /** Classifies this launch, binds the shell state and registers this Activity as a chat list host. */
    override fun onCreate(savedInstanceState: Bundle?) {
        val splashScreen = installSplashScreen()
        val splashInstalledAtMs = SystemClock.elapsedRealtime()
        val initialSystemDarkTheme = resources.configuration.isNightModeActive
        // Apply the pre-Compose theme here, not in attachBaseContext: the window doesn't exist that early, so
        // Activity.setTheme() NPEs on getWindow(). onCreate (before super) still runs before the first frame.
        setTheme(preComposeThemeFor(firstFrameTheme(), initialSystemDarkTheme))
        super.onCreate(savedInstanceState)
        appState = (application as WhiteNoiseApplication).appState
        installHardwareShortcuts(window, hardwareShortcuts)
        val processProjectionAlreadyOwned =
            (application as WhiteNoiseApplication)
                .mainShellProcessState
                .localProjectionAvailable(
                    activeAccountRef = appState.activeAccountRef,
                    runtimeGeneration = appState.runtimeGeneration,
                )
        // Resolve the ViewModel before classifying this Activity; its factory runs only for a fresh ViewModelStore.
        mainShellStateHolder
        (application as WhiteNoiseApplication).mainShellProcessState.observeChatListHost(lifecycle)
        warmResumeLifecycleClass =
            warmResumeActivityLifecycleClass(
                holderCreatedForActivity = mainShellHolderCreatedForActivity,
                processProjectionAlreadyOwned = processProjectionAlreadyOwned,
                savedStateAvailable = savedInstanceState != null,
            )
        warmResumeTraceToken =
            WarmResumeTrace.activityCreated(
                lifecycleClass = warmResumeLifecycleClass,
                savedStateAvailable = savedInstanceState != null,
                runtimeGeneration = appState.runtimeGeneration,
            )
        holdSplashThroughBootstrap(splashScreen, splashInstalledAtMs)
        appState.onAllowChatScreenshotsChanged = allowChatScreenshotsCallback
        applyRecentsPreferenceSecureFlag(
            allowChatScreenshots = ChatScreenshotPreferences.readAllowChatScreenshots(this),
        )
        notificationTapTokens = NotificationTapTokens.create(this)
        registerAmberSignerLauncher()
        // After process death Android hands back the launch intent; route it only if its route was saved pending.
        val launch = intent.takeIf { launchReplay.attach(savedStateRegistry, savedInstanceState) }
        consumeIntent(
            intent = restoredLaunchIntent(this, launch, notificationInboundState.pendingLink, savedInstanceState),
            retainPendingShareOnRecreation = savedInstanceState != null,
        )
        notificationInboundState.pendingNotificationTap
            ?.takeIf { saved ->
                val alreadyEarlyOpenedInProcess =
                    mainShellStateHolder.earlyOpenRequestId(appState.runtimeGeneration) != 0L &&
                        mainShellStateHolder.selectedChatOpenContext.value.pinnedAccountRef == saved.accountRef
                launch == null && inboundNotificationTarget == null && !alreadyEarlyOpenedInProcess
            }?.let { applyInboundRouting(it, null, null, warmResumeLifecycleClass, rememberPendingTap = true) }
        notificationInboundState.pendingSignInAlertAccount
            ?.takeIf { launch == null && appState.signInAlerts.devicesRequest == null }
            ?.let { accountRef ->
                SignInAlertNavigation.open(
                    accountRef = accountRef,
                    appState = appState,
                    pinTapGate = pinTapGate,
                    inbound = notificationInboundState,
                    foreground = foregroundConversationDismissal,
                )
            }
        launchReplay.launched(routed = launch != null)
        pinTapGate.replayWhenDecided(lifecycleScope, launchReplay.continuing(::consumeIntent))
        installAppUnlockPrompt()
        enableEdgeToEdge()
        window.applyPreComposeWindowBackground(appState.themeMode, initialSystemDarkTheme)
        // Overlap the process-owned bootstrap with the first composition; WhiteNoiseApp's effect joins this attempt.
        lifecycleScope.launch { appState.bootstrap() }
        installComposeContent()
        appState.recordHostPerformanceSince(
            HostPerformanceOperationFfi.WINDOW_INIT,
            activityCreatedAtElapsedMs,
        )
        startFramePerformanceReporter()
    }

    @Suppress("MissingUseCall")
    private fun startFramePerformanceReporter() {
        val guard =
            FramePerformanceCallbackGuard(
                appState::captureHostPerformanceRuntimeOwner,
                appState::ownsHostPerformanceRuntimeOwner,
            ).also { framePerformanceCallbackGuard = it }
        framePerformanceReporter =
            AndroidFramePerformanceReporter(
                window = window,
                emit = { operation, durationMs ->
                    window.decorView.post {
                        guard.runIfCurrent { owner ->
                            val ok = HostPerformanceOutcomeFfi.SUCCESS
                            appState.recordHostPerformance(owner, operation, durationMs, ok)
                        }
                    }
                },
            ).also(AndroidFramePerformanceReporter::start)
    }

    private fun syncHostReadiness(notificationPending: Boolean) {
        if (!notificationPending) foregroundConversationDismissal.onNotificationRouteHandled()
        if (!fontsHostReadyRecorded) {
            fontsHostReadyRecorded = true
            appState.recordHostPerformanceSince(HostPerformanceOperationFfi.FONTS_INIT, activityCreatedAtElapsedMs)
        }
        if (appState.phase == AppPhase.Ready) {
            foregroundHostReady.success()
        }
    }

    private fun installComposeContent() {
        setContent {
            val state = remember { appState }
            val systemDarkTheme = isSystemInDarkTheme()
            val darkTheme = state.themeMode.resolveDarkTheme(systemDarkTheme)
            val bubbleTheme = BubbleTheme.resolve(state.themeMode, systemDarkTheme)
            // Apply the in-app theme before drawing Compose to keep the window and icons legible.
            DisposableEffect(state.themeMode, systemDarkTheme) {
                window.applyPreComposeWindowBackground(state.themeMode, systemDarkTheme)
                onDispose { }
            }
            DisposableEffect(darkTheme, LocalConfiguration.current) {
                val controller = WindowCompat.getInsetsController(window, window.decorView)
                controller.isAppearanceLightStatusBars = !darkTheme
                controller.isAppearanceLightNavigationBars = !darkTheme
                onDispose { }
            }
            val notificationPending = inboundRouteOwnsForeground()
            SideEffect { syncHostReadiness(notificationPending) }
            LaunchedEffect(
                state.activeAccountRef,
                state.accounts,
                mainShellStateHolder.selectedChat.value?.id,
                mainShellStateHolder.selectedChatOpenContext.value.pinnedAccountRef,
                inboundNotificationTarget,
            ) {
                val saved = notificationInboundState.pendingNotificationTap ?: return@LaunchedEffect
                if (inboundNotificationTarget != null) return@LaunchedEffect
                val accountSignedOutOrGone =
                    state.accounts.isNotEmpty() &&
                        state.accounts.none { it.label == saved.accountRef && !it.signedOut }
                val pinnedOpenMatches =
                    mainShellStateHolder.selectedChat.value != null &&
                        mainShellStateHolder.selectedChatOpenContext.value.pinnedAccountRef == saved.accountRef
                if (state.activeAccountRef == saved.accountRef || accountSignedOutOrGone || !pinnedOpenMatches) {
                    notificationInboundState.clearSavedPendingNotificationTap(saved.accountRef)
                }
            }
            LaunchedEffect(state.signInAlerts.devicesRequest) {
                if (state.signInAlerts.devicesRequest == null) {
                    notificationInboundState.clearPendingSignInAlertAccount()
                }
            }
            AppLockRecentsProtection(appLockBackgroundSecureFlag, state.appLock)
            WhiteNoiseTheme(
                darkTheme = darkTheme,
                amoled = state.themeMode.isAmoled,
                accentColorArgb = state.actionColorArgb(bubbleTheme),
                fontScale = state.fontScale.factor,
                appFont = state.appFont,
            ) {
                ProvideWindowLayout {
                    notificationProfileTileRoute.Content(state)
                    WhiteNoiseApp(
                        appState = state,
                        mainShellStateHolder = mainShellStateHolder,
                        warmResumeTraceToken = warmResumeTraceToken,
                        warmResumeEpoch = warmResumeEpoch,
                        inboundProfilePayload = profileLinks.payload,
                        onProfilePayloadHandled = profileLinks::handled,
                        inboundNotificationTarget = inboundNotificationTarget,
                        inboundNotificationRequestId = inboundNotificationRequestId,
                        routeGenerations = notificationInboundState,
                        onNotificationTargetHandled = ::handleNotificationTarget,
                        inboundShareRequest = inboundShareRequest,
                        onShareRequestHandled = ::handleShareRequest,
                        // consumeIntent already cleared the link's intent, so only its destination is left to route.
                        onChatLinkResolved = { _, target ->
                            if (target != null) applyInboundRouting(target, null, null, warmResumeLifecycleClass)
                        },
                        inboundAppUpdateTap = appUpdateTaps.pending,
                        onAppUpdateTapHandled = { handled -> appUpdateTaps.clearUpdateTap(handled) },
                        inboundSummaryTap = appUpdateTaps.summaryPending,
                        onSummaryTapHandled = { handled -> appUpdateTaps.clearSummaryTap(handled) },
                        onRequestAppUnlock = ::requestAppUnlock,
                    )
                }
            }
        }
    }

    private fun firstFrameTheme(): AppThemeMode = RuntimePolicyHooks.allowThreadDiskReads(this::readPersistedThemeMode)

    /** Clears the live target and retires its saved recovery bundle once the target account owns the shell. */
    private fun handleNotificationTarget(
        handledTarget: NotificationTarget,
        handledRequestId: Long,
    ) {
        val openContext = mainShellStateHolder.selectedChatOpenContext.value
        val awaitingAccountPublication =
            handledTarget.accountRef != appState.activeAccountRef &&
                openContext.pinnedAccountRef == handledTarget.accountRef &&
                openContext.notificationRouteTraceRequestId == handledRequestId
        if (
            notificationInboundState.settleNotificationTap(
                handledTarget = handledTarget,
                handledRequestId = handledRequestId,
                retainSavedUntilAccountActive = awaitingAccountPublication,
            )
        ) {
            foregroundConversationDismissal.onNotificationRouteHandled()
        }
    }

    /** Registers the NIP-55 approval launcher on [AmberActivityCoordinator]; detached in `onDestroy`. */
    private fun registerAmberSignerLauncher() {
        amberSignerLauncher = registerGatedAmberLauncher(appState.appLock)
    }

    /** Keeps the system splash until bootstrap hands off or an inbound share picker has its first frame. */
    private fun holdSplashThroughBootstrap(
        splashScreen: androidx.core.splashscreen.SplashScreen,
        installedAtMs: Long,
    ) {
        splashScreen.setKeepOnScreenCondition {
            val firstUsefulFrameReady =
                mainShellStateHolder.prepareFirstUsefulFrame(
                    phase = appState.phase,
                    activeAccountRef = appState.activeAccountRef,
                    runtimeGeneration = appState.runtimeGeneration,
                    appLockScreenVisible = appState.appLock.screenVisible,
                )
            val pendingShareFirstFrameReady =
                if (mainShellStateHolder.hasPendingShareRoute && !appState.appLock.screenVisible) {
                    val directGroupId =
                        if (appState.phase == AppPhase.Ready) {
                            mainShellStateHolder.visibleShareDirectGroupId(
                                activeAccountRef = appState.activeAccountRef,
                                runtimeGeneration = appState.runtimeGeneration,
                            )
                        } else {
                            null
                        }
                    directGroupId == null &&
                        mainShellStateHolder.visibleShareRequest != null &&
                        mainShellStateHolder.prepareSharePickerFirstFrame(
                            phase = appState.phase,
                            activeAccountRef = appState.activeAccountRef,
                            runtimeGeneration = appState.runtimeGeneration,
                            appLockScreenVisible = false,
                        )
                } else {
                    null
                }
            val retain =
                shouldRetainSystemSplash(
                    phase = appState.phase,
                    elapsedMs = SystemClock.elapsedRealtime() - installedAtMs,
                    firstUsefulFrameReady =
                        firstUsefulFrameReady || (inboundNotificationTarget != null && !appState.appLock.screenVisible),
                    pendingShareFirstFrameReady = pendingShareFirstFrameReady,
                )
            if (!retain) {
                appState.recordStartupSystemSplashHandoff()
                if (!splashHostReadyRecorded) {
                    splashHostReadyRecorded = true
                    appState.recordHostPerformanceSince(
                        HostPerformanceOperationFfi.SPLASH_READY,
                        installedAtMs,
                    )
                }
                schedulePeriodicWorkAfterFirstFrame()
            }
            retain
        }
    }

    /**
     * Posting from the splash-release pre-draw callback to the next animation step guarantees that app-owned UI gets
     * its first frame before the first WorkManager use can initialize its database on a background thread.
     */
    private fun schedulePeriodicWorkAfterFirstFrame() {
        window.decorView.postOnAnimation {
            (application as WhiteNoiseApplication).ensurePeriodicWorkScheduled()
        }
    }

    /**
     * Route an inbound intent: a notification tap ([NotificationNavigation.ACTION_OPEN]) becomes a navigation target;
     * a White Noise data URI becomes a profile-link payload. A dataless, non-notification intent leaves any queued
     * target/link intact (see [routeInboundIntent]). Save a valid running-Activity tap for process-death restoration.
     */
    private fun consumeIntent(
        intent: Intent?,
        retainPendingShareOnRecreation: Boolean = false,
        lifecycleClass: WarmResumeLifecycleClass = warmResumeLifecycleClass,
        deliveredToRunningActivity: Boolean = false,
    ) {
        if (
            consumeInternalNavigationIntent(
                intent = intent,
                tokens = notificationTapTokens,
                appState = appState,
                pinTapGate = pinTapGate,
                notificationInboundState = notificationInboundState,
                foregroundConversationDismissal = foregroundConversationDismissal,
                notificationProfileTileRoute = notificationProfileTileRoute,
                onUpdateTap = appUpdateTaps::recordUpdateTap,
                onClearUpdateTap = appUpdateTaps::clearUpdateTap,
                onSummaryTap = appUpdateTaps::recordSummaryTap,
                onClearSummaryTap = appUpdateTaps::clearSummaryTap,
            )
        ) {
            setIntent(Intent(this, MainActivity::class.java))
            return
        }
        // Retained state preserves an unresolved tap across recreation; clear the launch intent to avoid replay
        // after the gate has consumed or superseded it.
        if (pinTapGate.hold(intent)) {
            notificationInboundState.supersedeTap(appState.notificationOpenPriority)
            setIntent(Intent(this, MainActivity::class.java))
            return
        }
        val pinTarget = pinTapGate.target(this, intent)
        val retainNotification = retainPendingShareOnRecreation && inboundNotificationTarget != null
        val parsedTarget =
            parseNotificationTarget(
                intent,
                retainPendingShareOnRecreation,
                retainNotification,
                pinTarget,
                notificationTapTokens,
            )
        val retainedShare = retainPendingShareOnRecreation && inboundShareRequest != null
        val parsedShare = parseShareRequest(intent.takeUnless { retainedShare })
        val profileData =
            ProfileIntentData(
                inboundProfileDataString(intent, retainNotification),
                retainPendingShareOnRecreation,
                notificationInboundState.pendingLink,
            )
        pinTapGate.supersedeForRoute(parsedTarget != null, parsedShare != null, profileData.payload)
        val rememberTap = deliveredToRunningActivity && intent?.action == NotificationNavigation.ACTION_OPEN
        applyInboundRouting(parsedTarget, parsedShare, profileData.payload, lifecycleClass, rememberTap)
        if (profileData.isOneShot(parsedTarget != null, parsedShare != null)) {
            setIntent(Intent(this, MainActivity::class.java))
        }
    }

    /** Admits a parsed route and starts its trace. Chat links share notification routing and account handling. */
    private fun applyInboundRouting(
        target: NotificationTarget?,
        share: ShareRequest?,
        data: String?,
        lifecycleClass: WarmResumeLifecycleClass,
        rememberPendingTap: Boolean = false,
    ) {
        // Revoke before ON_RESUME: Compose can still show the old chat when this route arrives.
        val hasNewRoute = target != null || share != null || data != null
        if (hasNewRoute) {
            appState.conversationDictation.clearMicrophoneRecovery()
            appUpdateTaps.clearUpdateTap()
            appUpdateTaps.clearSummaryTap()
            notificationProfileTileRoute.dismiss()
            appState.signInAlerts.devicesRequest?.let { appState.signInAlerts.updateDevicesRequest(it) }
            notificationInboundState.clearPendingSignInAlertAccount()
        }
        val routing = notificationInboundState.route(target, share, data, profileLinks.payload, inboundShareRequest)
        foregroundConversationDismissal.onInboundRoute(hasNotificationTarget = target != null, data = data)
        if (target != null) {
            if (rememberPendingTap) notificationInboundState.rememberPendingNotificationTap(target)
            appState.startNotificationRouteTrace(routing.notificationRequestId, lifecycleClass, target)
        }
        if (hasNewRoute) profileLinks.replace(routing.profilePayload)
        if (hasNewRoute && target == null) appState.notificationOpenPriority.supersedeTap(routing.supersededTap)
        inboundShareRequest = routing.shareRequest
    }

    /** Whether a pending notification tap, sign-in alert, chat link or its chooser owns this foreground (#4186). */
    private fun inboundRouteOwnsForeground(): Boolean =
        inboundIntentOwnsForeground(
            inboundNotificationTarget != null ||
                appState.signInAlerts.devicesRequest != null ||
                appUpdateTaps.pending != 0 ||
                appUpdateTaps.summaryPending != 0,
            profileLinks.payload,
            readsHeld = appState.suppression.readsHeld,
        )

    /** Acknowledges the Activity-delivered intent without clearing a promoted picker route. */
    private fun handleShareRequest(handled: ShareRequest) {
        mainShellStateHolder.acknowledgeInboundShareRequest(handled.requestId)
    }

    override fun onStart() {
        super.onStart()
        warmResumeEpoch += 1
        WarmResumeTrace.foregroundStarted(
            activityToken = warmResumeTraceToken,
            foregroundEpoch = warmResumeEpoch,
            activityClass = warmResumeLifecycleClass,
        )
        if (::appState.isInitialized) {
            val readyAttempt = appState.beginHostPerformance(HostPerformanceOperationFfi.FOREGROUND_LOCAL_READY)
            foregroundHostReady.replace(readyAttempt)
            // Defer retained-conversation dismissal until onResume sees if a notification or chat link routes away.
            foregroundConversationDismissal.onStart(hasPendingNotificationRoute = inboundRouteOwnsForeground())
            if (!appState.appInForeground) {
                // A restored camera can start before AppState exists. Resolve lock for Main before its first frame.
                appState.setAppInForeground(foreground = true, dismissRetainedVisibleConversation = false)
            }
            // Warm processes already hold usable content, so settle directly at the lifecycle boundary.
            foregroundHostReady.successIf(appState.phase == AppPhase.Ready)
            applyRecentsPreferenceSecureFlag(appState.allowChatScreenshotsInChats)
        }
        framePerformanceReporter?.start()
    }

    override fun onPause() {
        retainAppLockBackgroundSecureFlagIfNeeded()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        WarmResumeTrace.lifecycle(warmResumeTraceToken, "activity-resumed")
        // The 12/24-hour switch and phone region can change while the app is in the background.
        DateTimeFormatState.refreshSystem(this)
        if (::appState.isInitialized) {
            appState.appLock.sessions.clearForegroundReturn()
            if (foregroundConversationDismissal.consumeShouldDismissOnResume()) {
                appState.dismissRetainedVisibleConversationNotifications()
            }
            applyRecentsPreferenceSecureFlag(appState.allowChatScreenshotsInChats)
            appLockBackgroundSecureFlag.releaseUnless(appState.appLock.screenVisible)
        }
    }

    override fun onStop() {
        if (::appState.isInitialized) {
            foregroundHostReady.cancel()
            retainAppLockBackgroundSecureFlagIfNeeded()
        }
        framePerformanceReporter?.pause()
        WarmResumeTrace.foregroundStopped(warmResumeTraceToken, warmResumeEpoch)
        super.onStop()
    }

    override fun onDestroy() {
        WarmResumeTrace.lifecycle(warmResumeTraceToken, "activity-destroyed")
        if (::amberSignerLauncher.isInitialized) AmberActivityCoordinator.detach(amberSignerLauncher)
        appLockBackgroundSecureFlag.release()
        if (::appState.isInitialized && appState.onAllowChatScreenshotsChanged === allowChatScreenshotsCallback) {
            appState.onAllowChatScreenshotsChanged = null
        }
        releaseRecentsPreferenceSecureFlag()
        framePerformanceCallbackGuard?.invalidate()
        framePerformanceCallbackGuard = null
        framePerformanceReporter?.close()
        framePerformanceReporter = null
        super.onDestroy()
    }

    /** Routes new launches delivered to this running Activity and retains pending notification destinations. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (
            BuildConfig.ENABLE_PERFORMANCE_TEST_SELECTORS &&
            intent.action != NotificationNavigation.ACTION_OPEN &&
            readableInboundIntent(intent)?.getBooleanExtra(BENCHMARK_RECREATE_ACTIVITY_EXTRA, false) == true
        ) {
            setIntent(Intent(this, MainActivity::class.java))
            recreate()
            return
        }
        setIntent(intent)
        consumeIntent(
            readableInboundIntent(intent),
            lifecycleClass = notificationTapLifecycle(warmResumeLifecycleClass, deliveredToRunningActivity = true),
            deliveredToRunningActivity = true,
        )
    }

    private fun requestAppUnlock() {
        if (!::appState.isInitialized || !appState.appLock.screenVisible) return
        val sessionId = appState.appLock.sessions.activeSessionId
        // A replacement Activity constructs BiometricPrompt early so AndroidX reconnects this callback to its retained
        // prompt. Never call authenticate() a second time for that same logical session.
        val alreadyAttached =
            sessionId != null &&
                attachedAppUnlockSessionId == sessionId &&
                attachedAppUnlockHostId == appUnlockHostId &&
                appState.appLock.sessions.owns(sessionId, appUnlockHostId)
        if (sessionId == null || alreadyAttached) return
        if (
            appState.appLock.sessions.attachHost(
                sessionId = sessionId,
                hostId = appUnlockHostId,
                replaceExistingHost = false,
            )
        ) {
            launchAppUnlockPrompt(sessionId)
        }
    }

    private fun launchAppUnlockPrompt(sessionId: Long) {
        attachedAppUnlockSessionId = sessionId
        attachedAppUnlockHostId = appUnlockHostId
        appUnlockPromptHostState.sessionId = sessionId
        appUnlockPromptHostState.expectedCipher = null
        // Bind this callback instance to this exact logical session and host. AndroidX may rebind its retained prompt
        // to a replacement Activity, so AppState remains the authority for accepting terminal callbacks.
        appUnlockPrompt = createAppUnlockPrompt(sessionId = sessionId, hostId = appUnlockHostId)
        val promptInfo =
            BiometricPrompt.PromptInfo
                .Builder()
                .setTitle(getString(R.string.app_lock_prompt_title))
                .setSubtitle(getString(R.string.app_lock_prompt_subtitle))
                .setAllowedAuthenticators(APP_LOCK_ALLOWED_AUTHENTICATORS)
                .build()
        traceAppUnlock(sessionId, "prompt-launched")
        runCatching {
            val cryptoObject = appUnlockCryptoGate.createCryptoObject()
            appUnlockPromptHostState.expectedCipher = cryptoObject.cipher
            appUnlockPrompt.authenticate(promptInfo, cryptoObject)
        }.onFailure {
            if (
                appState.appLock.sessions.terminate(
                    sessionId = sessionId,
                    hostId = appUnlockHostId,
                )
            ) {
                appUnlockPromptHostState.clear()
                appState.appLock.markUnlockFailed(AppText.Resource(R.string.app_lock_auth_unavailable))
                attachedAppUnlockSessionId = null
                attachedAppUnlockHostId = null
                traceAppUnlock(sessionId, "prompt-launch-error")
            }
        }
    }

    private fun installAppUnlockPrompt() {
        // AndroidX reconnects through an Activity-scoped ViewModel. Our paired
        // ViewModel survives the same configuration-change boundary; a fresh
        // Activity receives no matching token, so it abandons only the dead
        // logical session and launches one new prompt under the opaque cover.
        var abandonedSession = false
        val reattachedSessionId =
            appState.appLock.sessions.activeSessionId?.takeIf { sessionId ->
                if (
                    shouldReattachAppUnlockPrompt(
                        hasActiveSession = true,
                        hasAttachedHost = appState.appLock.sessions.hasAttachedHost,
                        retainedHostSessionMatches = appUnlockPromptHostState.sessionId == sessionId,
                    ) &&
                    appState.appLock.sessions.attachHost(
                        sessionId = sessionId,
                        hostId = appUnlockHostId,
                        replaceExistingHost = true,
                    )
                ) {
                    attachedAppUnlockSessionId = sessionId
                    attachedAppUnlockHostId = appUnlockHostId
                    true
                } else {
                    appState.appLock.sessions.clear()
                    appUnlockPromptHostState.clear()
                    abandonedSession = true
                    traceAppUnlock(sessionId, "prompt-not-retained")
                    false
                }
            }
        appUnlockPrompt =
            createAppUnlockPrompt(
                sessionId = reattachedSessionId,
                hostId = appUnlockHostId.takeIf { reattachedSessionId != null },
            )
        reattachedSessionId?.let { sessionId -> traceAppUnlock(sessionId, "prompt-reattached") }
        // The shell launches this request once Main can host the platform prompt.
        if (abandonedSession) appState.appLock.requestUnlock()
    }

    private fun createAppUnlockPrompt(
        sessionId: Long?,
        hostId: Long?,
    ): BiometricPrompt =
        BiometricPrompt(
            this,
            ContextCompat.getMainExecutor(this),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    if (sessionId == null || hostId == null) return
                    if (!appState.appLock.sessions.owns(sessionId, hostId)) {
                        traceAppUnlock(sessionId, "stale-success-ignored")
                    } else {
                        val expectedCipher = appUnlockPromptHostState.expectedCipher
                        appUnlockPromptHostState.expectedCipher = null
                        if (!appUnlockCryptoGate.verify(result, expectedCipher)) {
                            if (
                                appState.appLock.sessions.terminate(
                                    sessionId = sessionId,
                                    hostId = hostId,
                                )
                            ) {
                                appUnlockPromptHostState.clear()
                                appState.appLock.markUnlockFailed(AppText.Resource(R.string.app_lock_auth_failed))
                                attachedAppUnlockSessionId = null
                                attachedAppUnlockHostId = null
                                traceAppUnlock(sessionId, "prompt-crypto-failed")
                            }
                        } else {
                            val accepted =
                                appState.appLock.sessions.complete(
                                    sessionId = sessionId,
                                    hostId = hostId,
                                    foregroundReturnExpiresAtElapsedRealtime =
                                        foregroundReturnExpiryElapsedRealtime(
                                            nowElapsedRealtime = SystemClock.elapsedRealtime(),
                                            hostResumed = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED),
                                        ),
                                )
                            if (accepted) {
                                appUnlockPromptHostState.clear()
                                appState.appLock.markUnlockSucceeded(
                                    dismissRetainedVisibleConversation =
                                        foregroundConversationDismissal.shouldDismissAfterUnlock(),
                                )
                                attachedAppUnlockSessionId = null
                                attachedAppUnlockHostId = null
                                traceAppUnlock(sessionId, "prompt-succeeded")
                                appLockBackgroundSecureFlag.release()
                            } else {
                                traceAppUnlock(sessionId, "stale-success-ignored")
                            }
                        }
                    }
                }

                override fun onAuthenticationFailed() {
                    sessionId ?: return
                    hostId ?: return
                    if (
                        appState.appLock.sessions.owns(sessionId, hostId)
                    ) {
                        appState.appLock.markUnlockFailed(AppText.Resource(R.string.app_lock_auth_failed))
                        traceAppUnlock(sessionId, "prompt-attempt-failed")
                    }
                }

                override fun onAuthenticationError(
                    errorCode: Int,
                    errString: CharSequence,
                ) {
                    sessionId ?: return
                    hostId ?: return
                    if (
                        appState.appLock.sessions.terminate(
                            sessionId = sessionId,
                            hostId = hostId,
                        )
                    ) {
                        appUnlockPromptHostState.clear()
                        appState.appLock.markUnlockFailed(appLockAuthErrorMessage(errorCode))
                        attachedAppUnlockSessionId = null
                        attachedAppUnlockHostId = null
                        traceAppUnlock(sessionId, "prompt-terminated")
                    } else {
                        traceAppUnlock(sessionId, "stale-error-ignored")
                    }
                }
            },
        )

    private fun traceAppUnlock(
        sessionId: Long,
        event: String,
    ) {
        if (!BuildConfig.DEBUG && !BuildConfig.ENABLE_PERFORMANCE_TEST_SELECTORS) return
        Log.i(
            "WNAppUnlock",
            "activity=$warmResumeTraceToken session=$sessionId event=$event " +
                "lifecycle_class=${warmResumeLifecycleClass.name.lowercase()}",
        )
    }

    /** Secures the window for the Recents snapshot, which is captured while the Activity pauses or stops. */
    private fun retainAppLockBackgroundSecureFlagIfNeeded() {
        if (!::appState.isInitialized) return
        appLockBackgroundSecureFlag.retainIf(appState.appLock.shouldSecureWindowWhileBackgrounded())
    }

    private fun applyRecentsPreferenceSecureFlag(allowChatScreenshots: Boolean) {
        if (allowChatScreenshots) {
            releaseRecentsPreferenceSecureFlag()
        } else if (!recentsPreferenceSecureFlagRetained) {
            window.retainSecureFlag()
            recentsPreferenceSecureFlagRetained = true
        }
    }

    private fun releaseRecentsPreferenceSecureFlag() {
        if (recentsPreferenceSecureFlagRetained) {
            window.releaseSecureFlag()
            recentsPreferenceSecureFlagRetained = false
        }
    }
}

private val Configuration.isNightModeActive: Boolean
    get() = (uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

internal const val BENCHMARK_RECREATE_ACTIVITY_EXTRA =
    "dev.ipf.whitenoise.android.extra.BENCHMARK_RECREATE_ACTIVITY"
private val appUnlockHostIds = AtomicLong()

internal class AppUnlockPromptHostState : ViewModel() {
    var sessionId: Long? = null
    var expectedCipher: Cipher? = null

    fun clear() {
        sessionId = null
        expectedCipher = null
    }
}
