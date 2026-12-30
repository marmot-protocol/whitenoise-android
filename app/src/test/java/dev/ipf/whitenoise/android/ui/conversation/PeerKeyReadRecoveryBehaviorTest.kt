package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppGroupMlsStateFfi
import dev.ipf.marmotkit.AppProtocolProfileFfi
import dev.ipf.marmotkit.GroupDetailsFfi
import dev.ipf.marmotkit.GroupEncryptionStatusFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.PeerPqKeyAlertFfi
import dev.ipf.marmotkit.PeerPqKeyAlertSourceFfi
import dev.ipf.whitenoise.android.core.LookalikeMatch
import dev.ipf.whitenoise.android.core.LookalikeReason
import dev.ipf.whitenoise.android.core.LookalikeSeverity
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.PEER_KEY_READ_ATTEMPTS
import dev.ipf.whitenoise.android.state.PEER_KEY_READ_FIRST_DELAY_MS
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.observedPeerKey
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.common.LookalikeWarningBanner
import dev.ipf.whitenoise.android.ui.common.PeerKeyWarning
import dev.ipf.whitenoise.android.ui.conversation.messages.FocusedMessageScaffold
import dev.ipf.whitenoise.android.ui.screenshot.ShotsRobolectricTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_HEX
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.share.group
import dev.ipf.whitenoise.android.ui.share.testAccount
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger

/** Exercises runtime startup waits, bounded retries, read coalescing, and IME insets on invite/peer-key surfaces. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class PeerKeyReadRecoveryBehaviorTest : ShotsRobolectricTest() {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    /** Invite key checks wait for native startup and recover from a transient error without showing Retry. */
    @Test fun inviteKeyCheckWaitsForRuntimeAndRecoversTransientFailure() {
        val calls = AtomicInteger(0)
        val appState = peerKeyTestAppState(initialRuntime = null)
        val controller = ConversationController(appState, group("invite"))
        try {
            composeRule.setContent {
                ShotsTheme(darkTheme = false) {
                    InvitationActions(
                        inviterName = "Sam",
                        mutationInFlight = false,
                        keyCheck = rememberInviteKeyCheck(appState, controller),
                        retryKeys = appState.peerKeyChanges::invalidate,
                        onAccept = {},
                        onDecline = {},
                    )
                }
            }
            composeRule.onNodeWithText("Checking keys…").assertIsDisplayed()
            composeRule.onNodeWithText("Accept").assertIsNotEnabled()
            composeRule.onNodeWithText("Couldn’t check keys").assertDoesNotExist()
            composeRule.onNodeWithText("Retry checking keys").assertDoesNotExist()
            assertEquals(0, calls.get())

            installPeerKeyRuntime(appState) {
                if (calls.incrementAndGet() == 1) throw MarmotKitException.AccountWorkerResponseTimedOut()
                emptyList()
            }
            appState.peerKeyChanges.invalidate()
            composeRule.waitForIdle()
            assertEquals(1, calls.get())
            composeRule.onNodeWithText("Checking keys…").assertIsDisplayed()
            composeRule.onNodeWithText("Couldn’t check keys").assertDoesNotExist()

            advanceRetryDelay(PEER_KEY_READ_FIRST_DELAY_MS)
            assertEquals(2, calls.get())
            composeRule.onNodeWithText("Accept").assertIsEnabled()
            composeRule.onNodeWithText("Checking keys…").assertDoesNotExist()
            composeRule.onNodeWithText("Couldn’t check keys").assertDoesNotExist()
        } finally {
            controller.onCleared()
        }
    }

    /** Exhausting bounded invite retries surfaces concise context with Retry, and tapping Retry recovers cleanly. */
    @Test fun inviteKeyCheckShowsContextAfterExhaustedRetriesAndRecoversOnManualRetry() {
        val calls = AtomicInteger(0)
        val runtime =
            peerKeyRuntime {
                if (calls.incrementAndGet() <= PEER_KEY_READ_ATTEMPTS) {
                    throw MarmotKitException.AccountWorkerResponseTimedOut()
                }
                emptyList()
            }
        val appState = peerKeyTestAppState(initialRuntime = runtime)
        val controller = ConversationController(appState, group("invite"))
        try {
            composeRule.setContent {
                ShotsTheme(darkTheme = false) {
                    InvitationActions(
                        inviterName = "Sam",
                        mutationInFlight = false,
                        keyCheck = rememberInviteKeyCheck(appState, controller),
                        retryKeys = appState.peerKeyChanges::invalidate,
                        onAccept = {},
                        onDecline = {},
                    )
                }
            }
            composeRule.waitForIdle()
            advanceRetryDelay(PEER_KEY_READ_FIRST_DELAY_MS)
            advanceRetryDelay(PEER_KEY_READ_FIRST_DELAY_MS * 2)
            assertEquals(PEER_KEY_READ_ATTEMPTS, calls.get())
            composeRule.onNodeWithText("Couldn’t check keys").assertIsDisplayed()
            composeRule.onNodeWithText("Retry checking keys").assertIsDisplayed()
            composeRule.onNodeWithText("Accept").assertIsNotEnabled()

            composeRule.onNodeWithText("Retry checking keys").performClick()
            composeRule.waitForIdle()
            assertEquals(PEER_KEY_READ_ATTEMPTS + 1, calls.get())
            composeRule.onNodeWithText("Couldn’t check keys").assertDoesNotExist()
            composeRule.onNodeWithText("Accept").assertIsEnabled()
        } finally {
            controller.onCleared()
        }
    }

    /** InvitationActions applies IME insets so an open soft keyboard never covers Accept and Decline. */
    @Test fun invitationActionsClearsOpenSoftKeyboardWithImePadding() {
        composeRule.setContent {
            ShotsTheme(darkTheme = false) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    InvitationActions(
                        inviterName = "Sam",
                        mutationInFlight = false,
                        keyCheck = InviteKeyCheck.CLEAR,
                        retryKeys = {},
                        onAccept = {},
                        onDecline = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()
        val closedAcceptBottom = boundsFor("Accept").bottom
        val closedDeclineBottom = boundsFor("Decline").bottom

        dispatchIme(300)
        val openAcceptBottom = boundsFor("Accept").bottom
        val openDeclineBottom = boundsFor("Decline").bottom
        assertTrue(
            "Accept must rise above the open keyboard (closed=$closedAcceptBottom, open=$openAcceptBottom)",
            closedAcceptBottom - openAcceptBottom >= 250f,
        )
        assertTrue(
            "Decline must rise above the open keyboard (closed=$closedDeclineBottom, open=$openDeclineBottom)",
            closedDeclineBottom - openDeclineBottom >= 250f,
        )

        dispatchIme(0)
        val restoredBottom = boundsFor("Accept").bottom
        assertEquals(closedAcceptBottom, restoredBottom, 1f)
    }

    /** At 360x640dp with 200% RTL text, a lookalike banner, FAILED status, and a 300dp IME, buttons stay usable. */
    @Test
    @Config(qualifiers = "en-w360dp-h640dp-mdpi")
    fun invitationActionsKeepsAcceptAndDeclineVisibleAboveImeWithLargeFontWarning() {
        val match =
            LookalikeMatch(
                matchedAccountIdHex = "b".repeat(64),
                matchedDisplayLabel = "Trusted Alice",
                severity = LookalikeSeverity.Caution,
                reason = LookalikeReason.Homoglyph,
            )
        composeRule.setContent {
            ShotsTheme(darkTheme = false, fontScale = 2f, rtl = true) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    InvitationActions(
                        inviterName = "Alice Lookalike",
                        mutationInFlight = false,
                        keyCheck = InviteKeyCheck.FAILED,
                        retryKeys = {},
                        warningBanner = { LookalikeWarningBanner(match = match, onDismiss = {}) },
                        onAccept = {},
                        onDecline = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()
        dispatchIme(300)
        val acceptBounds = displayedBoundsFor("Accept")
        val declineBounds = displayedBoundsFor("Decline")
        assertTrue("Accept must keep full touch target height (got ${acceptBounds.height})", acceptBounds.height >= 48f)
        assertTrue(
            "Decline must keep full touch target height (got ${declineBounds.height})",
            declineBounds.height >= 48f,
        )
        assertTrue(
            "Accept must stay above the 300dp keyboard (bottom=${acceptBounds.bottom})",
            acceptBounds.bottom <= 340f,
        )
        assertTrue(
            "Decline must stay above the 300dp keyboard (bottom=${declineBounds.bottom})",
            declineBounds.bottom <= 340f,
        )
    }

    /** Header PeerKeyWarning and invite InvitationActions coalesce onto one shared read and agree on state. */
    @Test fun inviteBarAndHeaderPeerKeyWarningShareOneReadAndAgree() {
        val calls = AtomicInteger(0)
        var failRemaining = 1
        val runtime =
            peerKeyRuntime {
                calls.incrementAndGet()
                if (failRemaining > 0) {
                    failRemaining--
                    throw MarmotKitException.AccountWorkerBusy()
                }
                emptyList()
            }
        val appState = peerKeyTestAppState(initialRuntime = runtime)
        val controller = ConversationController(appState, group("invite"))
        try {
            composeRule.setContent {
                ShotsTheme(darkTheme = false) {
                    Column(Modifier.fillMaxSize()) {
                        PeerKeyWarning(appState = appState, accountRef = ACCOUNT_REF, group = "invite")
                        InvitationActions(
                            inviterName = "Sam",
                            mutationInFlight = false,
                            keyCheck = rememberInviteKeyCheck(appState, controller),
                            retryKeys = appState.peerKeyChanges::invalidate,
                            onAccept = {},
                            onDecline = {},
                        )
                    }
                }
            }
            composeRule.waitForIdle()
            assertEquals(1, calls.get())
            advanceRetryDelay(PEER_KEY_READ_FIRST_DELAY_MS)
            assertEquals(2, calls.get())
            composeRule.onNodeWithText("Accept").assertIsEnabled()
            composeRule.onNodeWithTag("peer.key.read.failed").assertDoesNotExist()

            failRemaining = PEER_KEY_READ_ATTEMPTS
            appState.peerKeyChanges.invalidate()
            composeRule.waitForIdle()
            advanceRetryDelay(PEER_KEY_READ_FIRST_DELAY_MS)
            advanceRetryDelay(PEER_KEY_READ_FIRST_DELAY_MS * 2)
            assertEquals(2 + PEER_KEY_READ_ATTEMPTS, calls.get())
            composeRule.onAllNodesWithText("Couldn’t check keys").assertCountEquals(2)
            composeRule.onNodeWithText("Accept").assertIsNotEnabled()

            failRemaining = 1
            composeRule.onAllNodesWithText("Retry checking keys")[0].performClick()
            composeRule.waitForIdle()
            assertEquals(2 + PEER_KEY_READ_ATTEMPTS + 1, calls.get())
            composeRule.onAllNodesWithText("Checking keys…").assertCountEquals(2)
            advanceRetryDelay(PEER_KEY_READ_FIRST_DELAY_MS)
            assertEquals(2 + PEER_KEY_READ_ATTEMPTS + 2, calls.get())
            composeRule.onAllNodesWithText("Couldn’t check keys").assertCountEquals(0)
            composeRule.onNodeWithText("Accept").assertIsEnabled()
        } finally {
            controller.onCleared()
        }
    }

    /** Under FocusedMessageScaffold with IME and large RTL warning, header Review and bottom actions do not overlap. */
    @Test
    @Config(qualifiers = "en-w360dp-h640dp-mdpi")
    fun focusedMessageScaffoldKeepsHeaderReviewAndInviteButtonsNonOverlappingUnderIme() {
        val alert = observedPeerKey().copy(groupIdHex = "invite", source = PeerPqKeyAlertSourceFfi.WELCOME)
        val appState = peerKeyTestAppState(initialRuntime = peerKeyRuntime { listOf(alert) })
        val match =
            LookalikeMatch(
                matchedAccountIdHex = "b".repeat(64),
                matchedDisplayLabel = "Trusted Alice",
                severity = LookalikeSeverity.Caution,
                reason = LookalikeReason.Homoglyph,
            )
        composeRule.setContent {
            ShotsTheme(darkTheme = false, fontScale = 2f, rtl = true) {
                FocusedMessageScaffold(
                    modifier = Modifier.fillMaxSize(),
                    contentWindowInsets =
                        WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
                    topNoticeSlot = false,
                    topBar = { PeerKeyWarning(appState = appState, accountRef = ACCOUNT_REF, group = "invite") },
                    bottomBar = {
                        InvitationActions(
                            inviterName = "Alice Lookalike",
                            mutationInFlight = false,
                            keyCheck = InviteKeyCheck.BLOCKED,
                            retryKeys = {},
                            warningBanner = { LookalikeWarningBanner(match = match, onDismiss = {}) },
                            onAccept = {},
                            onDecline = {},
                        )
                    },
                ) { Box(Modifier.fillMaxSize()) }
            }
        }
        composeRule.waitForIdle()
        dispatchIme(300)
        val reviewBounds = displayedBoundsFor("Details")
        val acceptBounds = displayedBoundsFor("Accept")
        val declineBounds = displayedBoundsFor("Decline")
        assertTrue(
            "Header Review must stay above Accept (reviewBottom=${reviewBounds.bottom}, acceptTop=${acceptBounds.top})",
            reviewBounds.bottom <= acceptBounds.top,
        )
        assertTrue(
            "Header Review must stay above Decline (review=${reviewBounds.bottom}, decline=${declineBounds.top})",
            reviewBounds.bottom <= declineBounds.top,
        )
        assertTrue("Accept must stay above the 300dp IME (bottom=${acceptBounds.bottom})", acceptBounds.bottom <= 340f)
        assertTrue(
            "Decline must stay above the 300dp IME (bottom=${declineBounds.bottom})",
            declineBounds.bottom <= 340f,
        )
        composeRule.onNodeWithText("Details").performClick()
        composeRule.onNodeWithText("Before confirming, ask", substring = true).assertIsDisplayed()
    }

    /** In 640x360dp with Review + 200dp IME, controls defer and request hide instead of sitting under the keyboard. */
    @Test
    @Config(qualifiers = "en-w640dp-h360dp-mdpi")
    fun landscapeForcedImePreservesInviteButtonsAndInviteWrapperHidesKeyboard() {
        val alert = observedPeerKey().copy(groupIdHex = "invite", source = PeerPqKeyAlertSourceFfi.WELCOME)
        val appState = peerKeyTestAppState(initialRuntime = peerKeyRuntime { listOf(alert) })
        val controller = ConversationController(appState, group("invite"))
        var hideCount = 0
        val fakeKeyboard =
            object : SoftwareKeyboardController {
                override fun show() = Unit

                override fun hide() {
                    hideCount++
                }
            }
        try {
            composeRule.setContent {
                ShotsTheme(darkTheme = false) {
                    CompositionLocalProvider(LocalSoftwareKeyboardController provides fakeKeyboard) {
                        FocusedMessageScaffold(
                            modifier = Modifier.fillMaxSize(),
                            contentWindowInsets =
                                WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
                            topNoticeSlot = false,
                            topBar = {
                                Column(Modifier.fillMaxWidth()) {
                                    Box(Modifier.fillMaxWidth().height(64.dp))
                                    PeerKeyWarning(appState = appState, accountRef = ACCOUNT_REF, group = "invite")
                                }
                            },
                            bottomBar = {
                                ConversationInviteActions(
                                    appState = appState,
                                    controller = controller,
                                    onAccept = {},
                                    onBack = {},
                                )
                            },
                        ) { Box(Modifier.fillMaxSize()) }
                    }
                }
            }
            composeRule.waitForIdle()
            assertTrue("ConversationInviteActions must dismiss any leftover soft keyboard", hideCount >= 1)
            val hidesBeforeIme = hideCount

            dispatchIme(200)
            assertTrue("Tight landscape IME must request keyboard dismissal again", hideCount > hidesBeforeIme)
            composeRule.onNodeWithText("Accept").assertDoesNotExist()
            composeRule.onNodeWithText("Decline").assertDoesNotExist()
            val reviewUnderIme = displayedBoundsFor("Details")
            assertTrue(
                "Review must stay above the 200dp keyboard (bottom=${reviewUnderIme.bottom})",
                reviewUnderIme.bottom <= 160f,
            )

            dispatchIme(0)
            assertLandscapeInviteChromeNonOverlapping()
        } finally {
            controller.onCleared()
        }
    }

    /** At 640x360dp with a 64dp top bar and 200dp keyboard, Accept and Decline stay strictly above the keyboard top. */
    @Test
    @Config(qualifiers = "en-w640dp-h360dp-mdpi")
    fun landscapeCompactImeWithTopBarKeepsInviteButtonsAboveKeyboardEdge() {
        composeRule.setContent {
            ShotsTheme(darkTheme = false) {
                FocusedMessageScaffold(
                    modifier = Modifier.fillMaxSize(),
                    contentWindowInsets =
                        WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
                    topNoticeSlot = false,
                    topBar = { Box(Modifier.fillMaxWidth().height(64.dp)) },
                    bottomBar = {
                        InvitationActions("Sam", false, {}, {}, InviteKeyCheck.CLEAR, {})
                    },
                ) { Box(Modifier.fillMaxSize()) }
            }
        }
        composeRule.waitForIdle()
        dispatchIme(200)
        val accept = displayedBoundsFor("Accept")
        val decline = displayedBoundsFor("Decline")
        assertTrue("Accept below topBar (top=${accept.top})", accept.top >= 64f)
        assertTrue("Decline below topBar (top=${decline.top})", decline.top >= 64f)
        assertTrue("Accept above 200dp IME (bottom=${accept.bottom})", accept.bottom <= 160f)
        assertTrue("Decline above 200dp IME (bottom=${decline.bottom})", decline.bottom <= 160f)
        assertTrue("Accept height >= 48dp (got ${accept.height})", accept.height >= 48f)
        assertTrue("Decline height >= 48dp (got ${decline.height})", decline.height >= 48f)
    }

    /** Verifies landscape Review stays uncovered and clickable while invite header and 48dp buttons remain visible. */
    private fun assertLandscapeInviteChromeNonOverlapping() {
        val review = displayedBoundsFor("Details")
        val accept = displayedBoundsFor("Accept")
        val decline = displayedBoundsFor("Decline")
        val header =
            composeRule
                .onNodeWithText("Invited to chat by", substring = true)
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
        assertTrue("Review above header (review=${review.bottom}, header=${header.top})", review.bottom <= header.top)
        assertTrue("Header keeps positive height (got ${header.height})", header.height > 0f)
        assertTrue("Review above Accept (review=${review.bottom}, accept=${accept.top})", review.bottom <= accept.top)
        assertTrue("Accept >= 48dp height (got ${accept.height})", accept.height >= 48f)
        assertTrue("Decline >= 48dp height (got ${decline.height})", decline.height >= 48f)
        composeRule.onNodeWithText("Decline").assertIsEnabled()
        composeRule.onNodeWithText("Details").performClick()
        composeRule.onNodeWithText("Before confirming, ask", substring = true).assertIsDisplayed()
    }

    /** PeerKeyWarning shows Checking keys during manual retry and preserves PeerKeyCard on refresh failure. */
    @Test fun peerKeyWarningShowsRetryingStateAndPreservesExistingCardOnRefreshFailure() {
        val calls = AtomicInteger(0)
        var failRemaining = PEER_KEY_READ_ATTEMPTS
        var alerts: List<PeerPqKeyAlertFfi> = emptyList()
        val runtime =
            peerKeyRuntime {
                calls.incrementAndGet()
                if (failRemaining > 0) {
                    failRemaining--
                    throw MarmotKitException.AccountWorkerBusy()
                }
                alerts
            }
        val appState = peerKeyTestAppState(initialRuntime = runtime)
        composeRule.setContent {
            ShotsTheme(darkTheme = false) {
                PeerKeyWarning(appState = appState, accountRef = ACCOUNT_REF, group = "invite")
            }
        }
        composeRule.waitForIdle()
        advanceRetryDelay(PEER_KEY_READ_FIRST_DELAY_MS)
        advanceRetryDelay(PEER_KEY_READ_FIRST_DELAY_MS * 2)
        composeRule.onNodeWithText("Couldn’t check keys").assertIsDisplayed()

        // First attempt of the manual retry fails transiently so RETRYING stays visible during backoff.
        failRemaining = 1
        alerts = listOf(observedPeerKey().copy(groupIdHex = "invite", source = PeerPqKeyAlertSourceFfi.WELCOME))
        composeRule.onNodeWithText("Retry checking keys").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Checking keys…").assertIsDisplayed()
        composeRule.onNodeWithText("Retry checking keys").assertDoesNotExist()

        advanceRetryDelay(PEER_KEY_READ_FIRST_DELAY_MS)
        composeRule.onNodeWithTag("peer.key.warning").assertIsDisplayed()
        composeRule.onNodeWithTag("peer.key.read.failed").assertDoesNotExist()

        // A later exhausted refresh failure keeps PeerKeyCard displayed instead of replacing it with failure chrome.
        failRemaining = PEER_KEY_READ_ATTEMPTS
        appState.peerKeyChanges.invalidate()
        composeRule.waitForIdle()
        advanceRetryDelay(PEER_KEY_READ_FIRST_DELAY_MS)
        advanceRetryDelay(PEER_KEY_READ_FIRST_DELAY_MS * 2)
        composeRule.onNodeWithTag("peer.key.warning").assertIsDisplayed()
        composeRule.onNodeWithText("Couldn’t check the key. Try again.").assertIsDisplayed()
        composeRule.onNodeWithTag("peer.key.read.failed").assertDoesNotExist()
    }

    /** Tapping Try again after a failed inline hide retries DISMISS instead of only re-reading alerts. */
    @Test fun failedChangedKeyHideRetryReSendsDismissAndClearsNotice() {
        val alert = observedPeerKey().copy(groupIdHex = "chat", source = PeerPqKeyAlertSourceFfi.COMMIT)
        val dismissCalls = AtomicInteger(0)
        val confirmCalls = AtomicInteger(0)
        var alerts = listOf(alert)
        val runtime =
            peerKeyRuntime(
                alertsReader = { alerts },
                groupDetailsReader = { id -> joinedGroupDetails(id) },
                onDismiss = {
                    if (dismissCalls.incrementAndGet() == 1) {
                        throw MarmotKitException.AccountWorkerBusy()
                    }
                    alerts = emptyList()
                },
                onConfirm = { confirmCalls.incrementAndGet() },
            )
        val appState = peerKeyTestAppState(initialRuntime = runtime)
        composeRule.setContent {
            ShotsTheme(darkTheme = false) {
                PeerKeyWarning(appState = appState, accountRef = ACCOUNT_REF, group = "chat")
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("peer.key.warning").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("confirmation.confirm").performClick()
        composeRule.waitForIdle()
        assertEquals(1, dismissCalls.get())
        assertEquals(0, confirmCalls.get())
        composeRule.onNodeWithText("Couldn’t update this notice.").assertIsDisplayed()
        composeRule.onNodeWithText("Try again").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertEquals(2, dismissCalls.get())
        assertEquals(0, confirmCalls.get())
        composeRule.onNodeWithText("Couldn’t update this notice.").assertDoesNotExist()
        composeRule.onNodeWithTag("peer.key.warning").assertDoesNotExist()
    }

    /** Builds a deterministic app state running native key reads on an unconfined test dispatcher. */
    private fun peerKeyTestAppState(initialRuntime: AppMarmotRuntime?): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = ApplicationProvider.getApplicationContext<Context>(),
            draftStore = DraftStore(UiOtherFixtures.NoDrafts),
            accountIdHexResolver = { ACCOUNT_HEX },
            accounts = listOf(testAccount(ACCOUNT_REF, ACCOUNT_HEX)),
            activeAccountRef = ACCOUNT_REF,
            initialMarmotRuntime = initialRuntime,
            marmotIoDispatcher = Dispatchers.Unconfined,
        )

    /** Installs a fake runtime after composition to mirror asynchronous native startup publication. */
    private fun installPeerKeyRuntime(
        appState: WhiteNoiseAppState,
        alertsReader: () -> List<PeerPqKeyAlertFfi>,
    ) {
        WhiteNoiseAppState::class.java
            .getDeclaredField("marmotRuntime")
            .apply { isAccessible = true }
            .set(appState, peerKeyRuntime(alertsReader = alertsReader))
    }

    /** Creates an [AppMarmotRuntime] backed by a dynamic proxy handling peer-key alert reads and writes. */
    private fun peerKeyRuntime(
        groupDetailsReader: ((String) -> GroupDetailsFfi)? = null,
        onDismiss: (() -> Unit)? = null,
        onConfirm: (() -> Unit)? = null,
        alertsReader: () -> List<PeerPqKeyAlertFfi>,
    ): AppMarmotRuntime {
        val marmot =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { _, method, args ->
                when (method.name.substringBefore('-')) {
                    "peerPqKeyAlerts" -> alertsReader()
                    "npub" -> "npub1" + "a".repeat(58)
                    "groupDetails" ->
                        groupDetailsReader?.invoke(args[1] as String)
                            ?: error("Unexpected groupDetails call")
                    "dismissPeerPqKeyAlert" -> {
                        onDismiss?.invoke() ?: error("Unexpected dismissPeerPqKeyAlert call")
                        Unit
                    }
                    "confirmPeerPqKey" -> {
                        onConfirm?.invoke() ?: error("Unexpected confirmPeerPqKey call")
                        Unit
                    }
                    else -> error("Unexpected MarmotInterface call: ${method.name}")
                }
            } as MarmotInterface
        return AppMarmotRuntime(rootPath = "test", marmot = marmot)
    }

    /** Builds a joined (non-pending) [GroupDetailsFfi] for testing dismissible commit alerts. */
    private fun joinedGroupDetails(groupIdHex: String): GroupDetailsFfi =
        GroupDetailsFfi(
            mlsState =
                AppGroupMlsStateFfi(
                    groupIdHex = groupIdHex,
                    protocolProfile = AppProtocolProfileFfi.CURRENT,
                    lifecycleState = GroupLifecycleStateFfi.STABLE,
                    epoch = 1uL,
                    memberCount = 2u,
                    unrecoverable = false,
                    requiredAppComponents = emptyList(),
                    disbandingEnabled = false,
                    disbanding = false,
                    disbandingBlockers = emptyList(),
                    disbandRequest = null,
                    encryptionStatus = GroupEncryptionStatusFfi.UNAVAILABLE,
                ),
            group = group(groupIdHex).copy(pendingConfirmation = false),
            members = emptyList(),
        )

    /** Returns the root-relative bounds of the node matching [label]. */
    private fun boundsFor(label: String) = composeRule.onNodeWithText(label).fetchSemanticsNode().boundsInRoot

    /** Asserts that [label] is displayed and returns its root-relative bounds. */
    private fun displayedBoundsFor(label: String) =
        composeRule
            .onNodeWithText(label)
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInRoot

    /** Advances Compose test clock retry timers and drains recomposition. */
    private fun advanceRetryDelay(delayMs: Long) {
        composeRule.mainClock.advanceTimeBy(delayMs)
        composeRule.waitForIdle()
    }

    /** Dispatches a synthetic Android IME bottom inset to the activity root view. */
    private fun dispatchIme(bottom: Int) {
        composeRule.runOnUiThread {
            val insets =
                WindowInsetsCompat
                    .Builder()
                    .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, bottom))
                    .setVisible(WindowInsetsCompat.Type.ime(), bottom > 0)
                    .build()
            ViewCompat.dispatchApplyWindowInsets(composeRule.activity.window.decorView.rootView, insets)
        }
        composeRule.waitForIdle()
    }
}
