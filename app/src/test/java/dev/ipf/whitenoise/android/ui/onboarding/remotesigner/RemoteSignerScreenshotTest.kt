package dev.ipf.whitenoise.android.ui.onboarding.remotesigner

import android.content.Context
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.Nip46ErrorFfi
import dev.ipf.marmotkit.Nip46StateFfi
import dev.ipf.marmotkit.Nip46StatusFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.RemoteSignerAccountStatus
import dev.ipf.whitenoise.android.state.RemoteSignerHealth
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.onboarding.SignInContent
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import dev.ipf.whitenoise.android.ui.settings.RemoteSignerAccountActions
import dev.ipf.whitenoise.android.ui.settings.RemoteSignerAccountDialogs
import dev.ipf.whitenoise.android.ui.settings.SettingsList
import dev.ipf.whitenoise.android.ui.settings.remoteSignerAccountItems
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Remote-signer entry, pairing steps and Account keys status on the default AMOLED theme and stress layouts. */
@Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class RemoteSignerScreenshotTest : ShotsComposeTest() {
    /** Sign in gains only the full-width outlined remote-signer button under the key field. */
    @Test fun signInEntryAmoled() {
        capture("remote_signer_sign_in_entry_amoled") {
            SignInContent(
                identity = "",
                busy = false,
                errorRes = null,
                onIdentityChange = {},
                onErrorChange = {},
                onBack = {},
                onSignIn = {},
                onUseRemoteSigner = {},
            )
        }
        composeRule.onNodeWithTag("onboarding.sign_in.remote_signer").assertIsDisplayed()
    }

    @Test fun chooseAmoled() = captureFlow("remote_signer_choose_amoled") { }

    @Test fun linkLight() =
        captureFlow("remote_signer_link_light", dark = false) {
            choose(RemoteSignerMethod.BunkerLink)
        }

    /** The scanner follows the input when an inline error wraps at 200% text in RTL. */
    @Test fun linkErrorAmoledRtlLargeText() =
        captureFlow("remote_signer_link_error_amoled_rtl_200", rtl = true, scale = 2f) {
            choose(RemoteSignerMethod.BunkerLink)
            linkErrorRes = R.string.remote_signer_error_invalid_link
        }

    /** Grouped permission review before pairing. */
    @Test fun reviewAmoled() = captureFlow("remote_signer_review_amoled") { reviewed() }

    /** Every exact grant behind Show all permissions. */
    @Test fun reviewDetailsLight() {
        captureFlow("remote_signer_review_details_before", dark = false) { reviewed() }
        composeRule.onNodeWithTag("remote_signer.review.details").performClick()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/remote_signer_review_details_light.png")
    }

    /** A connection code's review names its relays above the permissions. */
    @Test fun reviewCodeRelaysLight() {
        captureFlow("remote_signer_review_code_light", dark = false) { choose(RemoteSignerMethod.ConnectionCode) }
        composeRule.onNodeWithTag("remote_signer.relays").assertIsDisplayed()
        composeRule.onNodeWithTag("remote_signer.review.approve").assertIsDisplayed()
    }

    /** The code screen names the relays the signer answers on. */
    @Test fun connectionCodeAmoled() = captureFlow("remote_signer_code_amoled") { showsCode() }

    /** The answered account is named in full before anything is saved. */
    @Test fun confirmAccountAmoled() = captureFlow("remote_signer_confirm_amoled") { answered() }

    /**
     * At 200% text in RTL the confirmation opens at its top although the code screen was scrolled to its relays. The
     * whole key can be read, and Continue and Cancel stay in reach.
     */
    @Test fun confirmAccountRtlLargeText() {
        showFlow(dark = false, rtl = true, scale = 2f) { showsCode() }
        composeRule.onNodeWithTag("remote_signer.relays").performScrollTo()
        assertTrue("The code screen is scrolled", scrollOffset() > 0f)
        composeRule.runOnIdle { session.connectReply.complete(ANSWERED_ACCOUNT) }
        composeRule.onNodeWithTag("remote_signer.confirm").assertIsDisplayed()
        assertEquals("The confirmation opens at its top", 0f, scrollOffset(), 0f)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/remote_signer_confirm_rtl_200.png")
        composeRule.onNodeWithTag("remote_signer.confirm.copy").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("remote_signer.confirm.continue").assertIsDisplayed()
        composeRule.onNodeWithTag("remote_signer.cancel").assertIsDisplayed()
    }

    /** Connecting after approval. */
    @Test fun connectingAmoled() = captureFlow("remote_signer_connecting_amoled") { connecting() }

    @Test fun declinedAmoled() =
        captureFlow("remote_signer_declined_amoled") {
            connecting().connectReply.completeExceptionally(Nip46ErrorFfi.Rejected())
        }

    @Test fun chooseRtlLargeText() = captureFlow("remote_signer_choose_rtl_200", rtl = true, scale = 2f) { }

    /** Account keys for an offline signer: status and the recovery that fits it. */
    @Test fun accountOfflineAmoled() =
        capture("remote_signer_account_offline_amoled") {
            SettingsList { remoteSignerAccountItems(actions(RemoteSignerHealth.Unreachable)) }
        }

    /** A browser check names its host before Open approval page is offered. */
    @Test fun accountApprovalAmoled() {
        val status = RemoteSignerAccountStatus(RemoteSignerHealth.ApprovalNeeded, "https://signer.example/check", "r1")
        capture("remote_signer_account_approval_amoled") {
            val actions = RemoteSignerAccountActions(status, approvalOpened = false, hasSession = true) {}
            SettingsList { remoteSignerAccountItems(actions) }
        }
    }

    /** A healthy signer shows only its status and Disconnect. */
    @Test fun accountConnectedLight() =
        capture("remote_signer_account_connected_light", dark = false) {
            SettingsList { remoteSignerAccountItems(actions(RemoteSignerHealth.Paired)) }
        }

    @Test fun accountDisconnectIncompleteAmoled() {
        capture("remote_signer_account_disconnect_incomplete_amoled") {
            SettingsList { remoteSignerAccountItems(actions(RemoteSignerHealth.DisconnectIncomplete)) }
        }
        composeRule.onNodeWithTag("remote_signer.account.disconnect").assertIsDisplayed()
    }

    /** A grant from a newer signer stays readable without repeating the raw ID as its own label. */
    @Test fun expandedReviewShowsUnknownGrantOnce() {
        val id = "sign_event:9999"
        val permissions = FakeRemoteSignerSession(listOf(id)).reviewPermissions()
        show(dark = false) { RemoteSignerPermissionReview(permissions) }
        composeRule.onNodeWithTag("remote_signer.review.details").performClick()
        composeRule.onNodeWithText(id, useUnmergedTree = true).assertIsDisplayed()
    }

    /** At 200% text, every expanded permission can scroll into view and the approval stays reachable. */
    @Test fun accountPermissionReviewRtlLargeText() {
        val permissions = FakeRemoteSignerSession().reviewPermissions()
        val app = ApplicationProvider.getApplicationContext<Context>()
        val state =
            WhiteNoiseAppState(
                context = app,
                draftStore = DraftStore.forContext(app),
                accountIdHexResolver = { null },
                accounts = emptyList(),
                activeAccountRef = null,
            )
        RuntimeEnvironment.setFontScale(2f)
        try {
            show(dark = true, rtl = true) {
                RemoteSignerAccountDialogs(
                    state,
                    account = "fixture",
                    dialog = null,
                    review = permissions,
                    onDismiss = {},
                )
            }
            composeRule.onNodeWithTag("remote_signer.review.details").performScrollTo().performClick()
            permissions.grants.forEach { grant ->
                composeRule.onNodeWithText(grant, useUnmergedTree = true).performScrollTo().assertIsDisplayed()
            }
            composeRule.onNodeWithTag("remote_signer.account.approve").assertIsDisplayed()
            val baseline = "src/test/snapshots/remote_signer_account_review_amoled_rtl_200.png"
            composeRule.onNode(isDialog()).captureRoboImage(baseline)
        } finally {
            RuntimeEnvironment.setFontScale(1f)
        }
    }

    /** A launch failure is visible in the flow and does not offer the acknowledgement until a launch succeeds. */
    @Test fun approvalLaunchFailureLight() {
        val session = FakeRemoteSignerSession()
        val unconfined = Dispatchers.Unconfined
        val scope = CoroutineScope(unconfined)
        val pairing = RemoteSignerPairing(FakeRemoteSignerHost(session), scope, sessionDispatcher = unconfined)
        try {
            pairing.choose(RemoteSignerMethod.BunkerLink, "bunker://abcdef?relay=wss://relay.example&secret=s")
            session.status = Nip46StatusFfi(Nip46StateFfi.APPROVAL, null, "https://signer.example/check", "r1", 1u)
            pairing.approve()
            var launchSucceeds = false
            show(dark = false) {
                RemoteSignerScreen(pairing, onClose = {}, onOpenApproval = { launchSucceeds })
            }
            composeRule.onNodeWithTag("remote_signer.approval.open").performClick()
            composeRule.onNodeWithTag("remote_signer.approval.done").assertDoesNotExist()
            val app = ApplicationProvider.getApplicationContext<Context>()
            composeRule.onNodeWithText(app.getString(R.string.remote_signer_approval_open_failed)).assertIsDisplayed()
            composeRule.onRoot().captureRoboImage("src/test/snapshots/remote_signer_approval_launch_failed_light.png")
            composeRule.runOnIdle { launchSucceeds = true }
            composeRule.onNodeWithTag("remote_signer.approval.open").performClick()
            composeRule.onNodeWithTag("remote_signer.approval.done").assertIsDisplayed()
        } finally {
            scope.cancel()
        }
    }

    private lateinit var session: FakeRemoteSignerSession

    private fun RemoteSignerPairing.reviewed(): FakeRemoteSignerSession {
        choose(RemoteSignerMethod.BunkerLink, "bunker://abcdef?relay=wss://relay.example&secret=s")
        return session
    }

    private fun RemoteSignerPairing.connecting(): FakeRemoteSignerSession {
        reviewed()
        approve()
        return session
    }

    /** Approves pairing by connection code, whose fixture carries no secret. */
    private fun RemoteSignerPairing.showsCode() {
        session.offerReply.complete("nostrconnect://client")
        choose(RemoteSignerMethod.ConnectionCode)
        approve()
    }

    /** Lets the signer answer for one account. */
    private fun RemoteSignerPairing.answered() {
        session.connectReply.complete(ANSWERED_ACCOUNT)
        showsCode()
    }

    /** How far the current step is scrolled down. */
    private fun scrollOffset(): Float =
        composeRule
            .onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
            .fetchSemanticsNode()
            .config[SemanticsProperties.VerticalScrollAxisRange]
            .value()

    /** Renders a deterministic fake pairing step using the shared screenshot host. */
    private fun captureFlow(
        name: String,
        dark: Boolean = true,
        rtl: Boolean = false,
        scale: Float = 1f,
        setup: RemoteSignerPairing.() -> Unit,
    ) {
        showFlow(dark, rtl, scale, setup)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }

    /** Shows a fake pairing at the step [setup] leaves it on. */
    private fun showFlow(
        dark: Boolean,
        rtl: Boolean,
        scale: Float,
        setup: RemoteSignerPairing.() -> Unit,
    ) {
        session = FakeRemoteSignerSession()
        val host = FakeRemoteSignerHost(session)
        // Unconfined throughout, so each step is on screen before the capture.
        val unconfined = Dispatchers.Unconfined
        val pairing = RemoteSignerPairing(host, CoroutineScope(unconfined), sessionDispatcher = unconfined)
        pairing.setup()
        show(dark, rtl, scale) { RemoteSignerScreen(pairing, onClose = {}, onOpenApproval = { true }) }
    }

    private fun capture(
        name: String,
        dark: Boolean = true,
        rtl: Boolean = false,
        scale: Float = 1f,
        content: @Composable () -> Unit,
    ) {
        show(dark, rtl, scale, content)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }

    /** Supplies the same background, direction, and text scale to screen and dialog fixtures. */
    private fun show(
        dark: Boolean = true,
        rtl: Boolean = false,
        scale: Float = 1f,
        content: @Composable () -> Unit,
    ) {
        composeRule.setContent {
            val direction = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr
            ShotsTheme(darkTheme = dark, amoled = dark, fontScale = scale, rtl = direction == LayoutDirection.Rtl) {
                // Screens draw their own scaffold; bare list sections need the theme background behind them.
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { content() }
            }
        }
    }

    private fun actions(health: RemoteSignerHealth) =
        RemoteSignerAccountActions(RemoteSignerAccountStatus(health), approvalOpened = false, hasSession = true) {}

    private companion object {
        /** The account key the fake signer answers with. */
        const val ANSWERED_ACCOUNT = "qy352eufp27daufrgzn4y4gfktg9l5q3yudkz3vnkf4u4rmq9d5se7r8ep"
    }
}
