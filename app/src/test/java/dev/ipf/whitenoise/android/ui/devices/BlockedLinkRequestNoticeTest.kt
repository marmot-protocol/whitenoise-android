package dev.ipf.whitenoise.android.ui.devices

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.DeviceLinkRequest
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

/** The blocked request's notice and details give the reason and what to do, and offer no way to link. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h2000dp-mdpi")
class BlockedLinkRequestNoticeTest {
    @get:Rule val compose = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    /** The notice says the request was blocked and why, and only offers Dismiss and Details. */
    @Test fun theNoticeGivesTheReasonAndNoLink() {
        val taps = mutableListOf<String>()
        compose.setUiOtherContent {
            BlockedLinkRequestBanner(null, onDetails = { taps += "details" }, onDismiss = { taps += "dismiss" })
        }
        compose.onNodeWithText(context.getString(R.string.link_request_blocked_title)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.link_request_blocked_reason)).assertIsDisplayed()
        assertNoWayToLink()
        compose.onNodeWithTag(BLOCKED_LINK_NOTICE_DETAILS_TAG).performClick()
        compose.onNodeWithTag(BLOCKED_LINK_NOTICE_DISMISS_TAG).performClick()
        assertEquals(listOf("details", "dismiss"), taps)
    }

    /** The details add when the sign-in appeared, how to get the user's own device back, and the stolen-key steps. */
    @Test fun theDetailsSayWhatToDo() {
        details(appearedAtSeconds = APPEARED_AT)
        val appeared = context.getString(R.string.sign_in_appeared, linkActivityTime(APPEARED_AT.toULong()))
        compose.onNodeWithText(appeared).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.link_request_blocked_if_yours)).assertIsDisplayed()
        compose
            .onNodeWithText(context.getString(R.string.link_request_blocked_if_not), substring = true)
            .assertIsDisplayed()
        compose
            .onNodeWithText(context.getString(R.string.compromise_warning_step_move), substring = true)
            .assertIsDisplayed()
        assertNoWayToLink()
    }

    /** A sign-in this device never saw has no date, instead of a wrong one. */
    @Test fun anUnknownDateIsLeftOut() {
        details(appearedAtSeconds = null)
        val prefix = context.getString(R.string.sign_in_appeared, "").trim()
        compose.onNodeWithText(prefix, substring = true).assertDoesNotExist()
    }

    /** The details outlive their request, but not their profile, and stay closed when the profile comes back. */
    @Test fun theDetailsCloseWithTheirProfile() {
        val appState = appState()
        var request by mutableStateOf<DeviceLinkRequest?>(
            DeviceLinkRequest(OTHER, "p1", 1, open = false, blockedSlot = "01".repeat(16)),
        )
        compose.setUiOtherContent { BlockedLinkRequestNotice(appState, request) }
        compose.onNodeWithTag(BLOCKED_LINK_NOTICE_DETAILS_TAG).performClick()
        request = null
        compose.onNodeWithTag(BLOCKED_LINK_DETAILS_TAG).assertIsDisplayed()

        appState.replaceAccounts(ACTIVE)
        compose.onNodeWithTag(BLOCKED_LINK_DETAILS_TAG).assertDoesNotExist()
        appState.replaceAccounts(ACTIVE, OTHER)
        compose.onNodeWithTag(BLOCKED_LINK_DETAILS_TAG).assertDoesNotExist()
    }

    /** App state with two signed-in profiles and a runtime that nothing here may call. */
    private fun appState(): WhiteNoiseAppState {
        val unused =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { _, method, _ -> error("Unexpected native method: ${method.name}") } as MarmotInterface
        return WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(UiOtherFixtures.NoDrafts),
            accountIdHexResolver = { null },
            accounts = listOf(profile(ACTIVE), profile(OTHER)),
            activeAccountRef = ACTIVE,
            initialMarmotRuntime = AppMarmotRuntime("test", unused),
            marmotIoDispatcher = Dispatchers.Unconfined,
        )
    }

    /** Leaves only the profiles named [labels] signed in. */
    private fun WhiteNoiseAppState.replaceAccounts(vararg labels: String) {
        WhiteNoiseAppState::class.java
            .getDeclaredMethod("setAccounts", List::class.java)
            .apply { isAccessible = true }
            .invoke(this, labels.map(::profile))
        compose.waitForIdle()
    }

    /** A signed-in profile with its own key, named [label]. */
    private fun profile(label: String): AccountSummaryFfi {
        val id = if (label == ACTIVE) "ab".repeat(32) else "cd".repeat(32)
        return AccountSummaryFfi(label, id, true, false, false, true, false)
    }

    /** Shows the details dialog with [appearedAtSeconds]. */
    private fun details(appearedAtSeconds: Long?) =
        compose.setUiOtherContent {
            BlockedLinkRequestDialog(null, appearedAtSeconds, onReviewDevices = {}, onRead = {}, onClose = {})
        }

    /** Neither Link nor Review, the two ways into approving a request, is on screen. */
    private fun assertNoWayToLink() {
        compose.onNodeWithTag(DEVICE_LINK_PRIMARY_TAG).assertDoesNotExist()
        compose.onNodeWithTag(DEVICE_LINK_REQUEST_NOTICE_REVIEW_TAG).assertDoesNotExist()
    }

    private companion object {
        const val APPEARED_AT = 1_760_000_000L
        const val ACTIVE = "active"
        const val OTHER = "other"
    }
}
