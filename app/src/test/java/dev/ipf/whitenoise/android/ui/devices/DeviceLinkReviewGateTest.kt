package dev.ipf.whitenoise.android.ui.devices

import android.content.Context
import android.os.Looper
import android.os.SystemClock
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.CompromiseWarningItemFfi
import dev.ipf.marmotkit.CompromiseWarningReasonFfi
import dev.ipf.marmotkit.DeviceLinkEmojiFfi
import dev.ipf.marmotkit.DeviceLinkPromptFfi
import dev.ipf.marmotkit.DeviceLinkPromptStateFfi
import dev.ipf.marmotkit.DeviceLinkSnapshotFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.UnrecognizedSignInFfi
import dev.ipf.marmotkit.UnrecognizedSignInStateFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.DeviceLinkRequestWatcher
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.signInAlerts
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.time.Duration

/** Review on another profile's request shows its comparison only after a read made after the switch succeeds. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DeviceLinkReviewGateTest {
    @get:Rule val compose = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val accounts = listOf("a", "b")
    private val withPrompt = DeviceLinkSnapshotFfi(null, listOf(prompt()), emptyList())
    private var nextReadOfB: suspend () -> DeviceLinkSnapshotFfi = { withPrompt }
    private var active by mutableStateOf("a")
    private val watcher =
        DeviceLinkRequestWatcher(readSnapshot = { account ->
            if (account == "b") nextReadOfB() else DeviceLinkSnapshotFfi(null, emptyList(), emptyList())
        })

    /** A read still under way after Review shows the request as being checked, not its cached comparison. */
    @Test fun aSlowReadAfterReviewKeepsTheComparisonDown() {
        val held = CompletableDeferred<DeviceLinkSnapshotFfi>()
        showRequestOnB()
        nextReadOfB = { held.await() }
        compose.onNodeWithTag(DEVICE_LINK_REVIEW_TAG).performClick()
        compose.onNodeWithText(COMPARISON).assertDoesNotExist()
        compose.onNodeWithTag(DEVICE_LINK_REVIEW_PENDING_TAG).assertExists()
        held.complete(withPrompt)
        compose.onNodeWithText(COMPARISON).assertExists()
    }

    /** A failed read after Review never shows the cached comparison, and the request's own retry recovers it. */
    @Test fun aFailedReadAfterReviewRetriesUntilARead() {
        showRequestOnB()
        nextReadOfB = { error("read failed") }
        compose.onNodeWithTag(DEVICE_LINK_REVIEW_TAG).performClick()
        compose.onNodeWithText(COMPARISON).assertDoesNotExist()
        compose.onNodeWithTag(DEVICE_LINK_REVIEW_PENDING_TAG).assertExists()
        nextReadOfB = { withPrompt }
        compose.mainClock.advanceTimeBy(DEVICE_LINK_REVIEW_RETRY_MS + 100L)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(DEVICE_LINK_REVIEW_RETRY_MS + 100L))
        compose.onNodeWithText(COMPARISON).assertExists()
    }

    /** Not now on a request still being checked puts it off without answering or showing the comparison. */
    @Test fun notNowPutsOffARequestBeingChecked() {
        val held = CompletableDeferred<DeviceLinkSnapshotFfi>()
        showRequestOnB()
        nextReadOfB = { held.await() }
        compose.onNodeWithTag(DEVICE_LINK_REVIEW_TAG).performClick()
        compose.onNodeWithText(context.getString(R.string.link_request_not_now)).performClick()
        compose.onNodeWithTag(DEVICE_LINK_REVIEW_PENDING_TAG).assertDoesNotExist()
        compose.onNodeWithText(COMPARISON).assertDoesNotExist()
        held.complete(withPrompt)
    }

    /** A request already on the active profile shows its comparison without waiting. */
    @Test fun aRequestOnTheActiveProfileShowsAtOnce() {
        active = "b"
        showRequestOnB()
        compose.onNodeWithText(COMPARISON).assertExists()
    }

    /** If switching profiles fails without closing, the other-profile dialog stays mounted and Review stays enabled. */
    @Test fun failedProfileSwitchKeepsOtherProfileDialogActionable() {
        runBlocking { watcher.refresh(accounts) }
        watcher.open(watcher.queue.notice!!)
        var reviewTaps = 0
        compose.setContent {
            val request = watcher.queue.presented ?: return@setContent
            WhiteNoiseTheme {
                DeviceLinkRequestPresentation(
                    watcher = watcher,
                    request = request,
                    activeAccountRef = active,
                    blocked = false,
                    profileName = "Work",
                    onReview = { reviewTaps++ },
                ) { Text(COMPARISON) }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag(DEVICE_LINK_REVIEW_TAG).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(DEVICE_LINK_REVIEW_TAG).assertExists().assertIsEnabled()
        compose.onNodeWithText(COMPARISON).assertDoesNotExist()
        assertEquals(1, reviewTaps)
    }

    /** Running the real Review handler when setActiveAccount returns false closes the watcher and restores notice. */
    @Test fun failedProfileSwitchClosesWatcherAndRestoresNotice() {
        runBlocking { watcher.refresh(accounts) }
        watcher.open(watcher.queue.notice!!)
        compose.setContent {
            val scope = rememberCoroutineScope()
            val request = watcher.queue.presented ?: return@setContent
            WhiteNoiseTheme {
                DeviceLinkRequestPresentation(
                    watcher = watcher,
                    request = request,
                    activeAccountRef = active,
                    blocked = false,
                    profileName = "Work",
                    onReview = {
                        scope.launch {
                            reviewLinkRequestOnOtherProfile(
                                watcher = watcher,
                                request = request,
                                accounts = { accounts },
                                activateAccount = { false },
                            )
                        }
                    },
                ) { Text(COMPARISON) }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag(DEVICE_LINK_REVIEW_TAG).performClick()
        compose.waitForIdle()
        assertNull(watcher.queue.presented)
        assertNotNull(watcher.queue.notice)
        compose.onNodeWithText(COMPARISON).assertDoesNotExist()
    }

    /** A late failed profile switch for an earlier request must never dismiss a newer presented request. */
    @Test fun lateFailedProfileSwitchDoesNotDismissReplacementRequest() =
        runBlocking {
            val secondPrompt =
                DeviceLinkPromptFfi(
                    promptId = "p2",
                    slotIdHex = null,
                    requestedAt = 2uL,
                    state = DeviceLinkPromptStateFfi.Preparing,
                )
            var currentPrompt = prompt()
            val localWatcher =
                DeviceLinkRequestWatcher(readSnapshot = { account ->
                    if (account == "b") {
                        DeviceLinkSnapshotFfi(null, listOf(currentPrompt), emptyList())
                    } else {
                        DeviceLinkSnapshotFfi(null, emptyList(), emptyList())
                    }
                })
            localWatcher.refresh(accounts)
            val firstRequest = requireNotNull(localWatcher.queue.notice)
            localWatcher.open(firstRequest)

            val activationStarted = CompletableDeferred<Unit>()
            val switchResult = CompletableDeferred<Boolean>()
            val pendingSwitch =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    reviewLinkRequestOnOtherProfile(
                        watcher = localWatcher,
                        request = firstRequest,
                        accounts = { accounts },
                        activateAccount = {
                            activationStarted.complete(Unit)
                            switchResult.await()
                        },
                    )
                }
            assertTrue(activationStarted.isCompleted)
            // User dismisses the first request and opens a different request before the old switch returns false.
            localWatcher.close()
            currentPrompt = secondPrompt
            localWatcher.refresh(accounts)
            val replacement = requireNotNull(localWatcher.queue.notice)
            assertEquals("p2", replacement.promptId)
            localWatcher.open(replacement)

            switchResult.complete(false)
            pendingSwitch.join()
            assertEquals("p2", localWatcher.queue.presented?.promptId)
        }

    /** Not now on another profile's dialog closes immediately even if a profile switch finishes mid-animation. */
    @Test fun notNowOnOtherProfileClosesImmediatelyBeforeProfileSwitchCompletes() {
        runBlocking { watcher.refresh(accounts) }
        watcher.open(watcher.queue.notice!!)
        compose.setContent {
            CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                val request = watcher.queue.presented ?: return@CompositionLocalProvider
                WhiteNoiseTheme {
                    DeviceLinkRequestPresentation(
                        watcher = watcher,
                        request = request,
                        activeAccountRef = active,
                        blocked = false,
                        profileName = "Work",
                        onReview = {},
                    ) { Text(COMPARISON) }
                }
            }
        }
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        compose.onNodeWithText(context.getString(R.string.link_request_not_now)).performClick()
        // Immediately complete the profile switch before any dialog exit animation can finish.
        active = "b"
        compose.mainClock.advanceTimeByFrame()
        assertNull(watcher.queue.presented)
        compose.onNodeWithText(COMPARISON).assertDoesNotExist()
    }

    /** When a sign-in review/devices request arrives while DeviceLinkDevicesWindow is open, the window closes. */
    @Test fun devicesWindowClosesWhenSignInReviewRequestArrives() {
        val account = "personal"
        var currentPrompt = comparingPrompt("prior")
        val native =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { proxy, method, arguments ->
                when (method.name) {
                    "deviceLinkSnapshot" -> DeviceLinkSnapshotFfi(null, listOf(currentPrompt), emptyList())
                    "toString" -> "DevicesWindowTestProxy"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === arguments?.firstOrNull()
                    else -> error("Simulated unavailable call: ${method.name}")
                }
            } as MarmotInterface
        val summary = AccountSummaryFfi(account, "aa".repeat(32), true, false, false, true, false)
        val app =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(UiOtherFixtures.NoDrafts),
                accountIdHexResolver = { summary.accountIdHex },
                accounts = listOf(summary),
                activeAccountRef = account,
                initialMarmotRuntime = AppMarmotRuntime("devices-window-test", native),
                marmotIoDispatcher = Dispatchers.Unconfined,
            )
        app.signInAlerts.clearSignInReview()
        runBlocking { app.deviceLinkRequests.refresh(listOf(account)) }
        app.deviceLinkRequests.refuse(requireNotNull(app.deviceLinkRequests.queue.notice))
        currentPrompt = comparingPrompt("p")
        runBlocking { app.deviceLinkRequests.refresh(listOf(account)) }
        app.deviceLinkRequests.open(requireNotNull(app.deviceLinkRequests.queue.notice))
        compose.setContent {
            WhiteNoiseTheme {
                val blocked = app.signInAlerts.devicesRequest != null
                DeviceLinkRequestHost(app, blocked = blocked)
            }
        }
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(SystemClock.uptimeMillis() + 100L)
        compose.onNodeWithTag(DEVICE_LINK_PRIMARY_TAG).assertIsDisplayed().performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(LINKED_DEVICES_LIST_TAG).assertIsDisplayed()

        // A sign-in notification/request arrives, then clears once Settings routing completes.
        app.signInAlerts.requestDevices(account)
        compose.waitForIdle()
        val req = requireNotNull(app.signInAlerts.devicesRequest)
        app.signInAlerts.requestSignInReview(account, app.runtimeGeneration)
        app.signInAlerts.updateDevicesRequest(req)
        compose.waitForIdle()

        // The chat-list Devices window must NOT remount over the navigated Sign-ins to review screen.
        compose.onNodeWithTag(LINKED_DEVICES_LIST_TAG).assertDoesNotExist()
        app.signInAlerts.clearSignInReview()
    }

    /**
     * When a chat-list Devices overlay is open and a sign-in review request routes to Settings, the overlay requests
     * close and does not steal the one-shot review request, so Settings' Devices screen lands on Sign-ins to review.
     */
    @Test fun chatListDevicesOverlayClosesAndDoesNotStealSignInReviewFromSettings() {
        val account = "personal"
        val summary = AccountSummaryFfi(account, "aa".repeat(32), true, false, false, true, false)
        val app =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(UiOtherFixtures.NoDrafts),
                accountIdHexResolver = { summary.accountIdHex },
                accounts = listOf(summary),
                activeAccountRef = account,
                initialMarmotRuntime = AppMarmotRuntime("overlay-signin-review-test", inertNativeProxy()),
                marmotIoDispatcher = Dispatchers.Unconfined,
            )
        app.signInAlerts.clearSignInReview()
        var overlayOpen by mutableStateOf(true)
        var overlayCloseRequests = 0
        var settingsDevicesOpen by mutableStateOf(false)
        compose.setContent {
            WhiteNoiseTheme {
                // Chats underlay is composed before Settings, matching SettingsRouteMotion.
                if (overlayOpen) {
                    DeviceLinkDevicesWindow(app, onClose = { overlayCloseRequests++ })
                }
                SignInDevicesRequestEffect(app, onOpen = { settingsDevicesOpen = true })
                if (settingsDevicesOpen) {
                    LinkedDevicesScreen(app, onBack = { settingsDevicesOpen = false })
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag(LINKED_DEVICES_LIST_TAG).assertIsDisplayed()
        compose.onNodeWithTag(SIGN_INS_PAGE_TAG).assertDoesNotExist()

        // Route a sign-in review request while the underlay overlay is still composed.
        app.signInAlerts.requestDevices(account, linkReportGeneration = app.runtimeGeneration)
        val req = requireNotNull(app.signInAlerts.devicesRequest)
        app.signInAlerts.updateDevicesRequest(req, req.copy(accountOpened = true))
        compose.waitForIdle()

        assertTrue("Chat-list Devices overlay must request close on sign-in review routing", overlayCloseRequests > 0)
        assertTrue("Settings Devices screen must open for the sign-in review request", settingsDevicesOpen)
        // Even before the underlay finishes closing, Settings must be the screen showing Sign-ins to review.
        overlayOpen = false
        compose.waitForIdle()
        compose.onNodeWithTag(SIGN_INS_PAGE_TAG).assertIsDisplayed()
        compose.onNodeWithTag(LINKED_DEVICES_LIST_TAG).assertDoesNotExist()
        assertNull(app.signInAlerts.signInReviewRequest)
    }

    /** Review notification opens Sign-ins to review even when cache is unloaded or Compromise coexists. */
    @Test fun reviewNotificationOpensSignInReviewWhenCacheUnloadedOrCompromiseCoexists() {
        val account = "review-notif-personal"
        val summary = AccountSummaryFfi(account, "bb".repeat(32), true, false, false, true, false)
        val app =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(UiOtherFixtures.NoDrafts),
                accountIdHexResolver = { summary.accountIdHex },
                accounts = listOf(summary),
                activeAccountRef = account,
                initialMarmotRuntime = AppMarmotRuntime("review-notif-route-test", inertNativeProxy()),
                marmotIoDispatcher = Dispatchers.Unconfined,
            )
        app.signInAlerts.wipe(account, summary.accountIdHex)
        var settingsDevicesOpen by mutableStateOf(false)
        compose.setContent {
            WhiteNoiseTheme {
                SignInDevicesRequestEffect(app, onOpen = { settingsDevicesOpen = true })
                if (settingsDevicesOpen) LinkedDevicesScreen(app, onBack = { settingsDevicesOpen = false })
            }
        }

        // Case 1: Alert cache is unloaded (snapshot == null); Review notification still lands on Sign-ins to review.
        assertNull(app.signInAlerts.snapshot(account))
        app.signInAlerts.requestDevices(account, openReview = true)
        val unloadedReq = requireNotNull(app.signInAlerts.devicesRequest)
        app.signInAlerts.updateDevicesRequest(unloadedReq, unloadedReq.copy(accountOpened = true))
        compose.waitForIdle()
        compose.onNodeWithTag(SIGN_INS_PAGE_TAG).assertIsDisplayed()

        // Case 2: Compromise coexists, yet tapping the Review notification still lands on Sign-ins to review.
        settingsDevicesOpen = false
        compose.waitForIdle()
        val warning = CompromiseWarningItemFfi(CompromiseWarningReasonFfi.REJECTED_SIGN_IN, "slot-c", null, 1u)
        val pending =
            UnrecognizedSignInFfi(
                "slot-r",
                "White Noise",
                1u,
                2u,
                false,
                true,
                UnrecognizedSignInStateFfi.PROMPT,
                null,
                false,
                false,
            )
        app.signInAlerts.publish(account, summary.accountIdHex, listOf(pending), listOf(warning))
        app.signInAlerts.requestDevices(account, openReview = true)
        val coexistReq = requireNotNull(app.signInAlerts.devicesRequest)
        app.signInAlerts.updateDevicesRequest(coexistReq, coexistReq.copy(accountOpened = true))
        compose.waitForIdle()
        compose.onNodeWithTag(SIGN_INS_PAGE_TAG).assertIsDisplayed()
        app.signInAlerts.wipe(account, summary.accountIdHex)
    }

    private fun inertNativeProxy(): MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, arguments ->
            when (method.name) {
                "toString" -> "InertNativeTestProxy"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === arguments?.firstOrNull()
                else -> error("Simulated unavailable call: ${method.name}")
            }
        } as MarmotInterface

    /** Reads both profiles, opens the notice for profile "b"'s request and shows it while [active] picks the branch. */
    private fun showRequestOnB() {
        runBlocking { watcher.refresh(accounts) }
        watcher.open(watcher.queue.notice!!)
        compose.setContent {
            val scope = rememberCoroutineScope()
            val request = watcher.queue.presented ?: return@setContent
            WhiteNoiseTheme {
                DeviceLinkRequestPresentation(
                    watcher = watcher,
                    request = request,
                    activeAccountRef = active,
                    blocked = false,
                    profileName = "Work",
                    onReview = {
                        active = "b"
                        scope.launch { watcher.refresh(accounts) }
                    },
                ) { Text(COMPARISON) }
            }
        }
        compose.waitForIdle()
    }

    private companion object {
        const val COMPARISON = "comparison"

        /** An open request prompt on profile "b". */
        fun prompt() =
            DeviceLinkPromptFfi(
                promptId = "p",
                slotIdHex = null,
                requestedAt = 1uL,
                state = DeviceLinkPromptStateFfi.Preparing,
            )

        /** A comparing prompt used to trigger the repeated-request warning with Review devices. */
        fun comparingPrompt(id: String) =
            DeviceLinkPromptFfi(
                promptId = id,
                slotIdHex = null,
                requestedAt = 1uL,
                state = DeviceLinkPromptStateFfi.Comparing(listOf(DeviceLinkEmojiFfi("🦊", "Fox"))),
            )
    }
}
