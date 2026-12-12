package dev.ipf.whitenoise.android.ui.devices

import android.app.KeyguardManager
import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso
import dev.ipf.marmotkit.DeviceLinkSnapshotFfi
import dev.ipf.marmotkit.LinkedDeviceFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.DeviceLinkOffers
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resumeWithException

/** The sign-in offer and the chat list's reminder send only the answer the user chose. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h900dp-mdpi")
class DeviceLinkOfferTest {
    @get:Rule val compose = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    /** Link this device on the offer asks to link and does not postpone. */
    @Test fun theOfferLinks() {
        var links = 0
        var postponed = 0
        compose.setContent { WhiteNoiseTheme { DeviceLinkOfferDialog({ links++ }, { postponed++ }) } }
        compose.onNodeWithText(context.getString(R.string.link_offer_title)).assertIsDisplayed()
        compose.onNodeWithTag(DEVICE_LINK_OFFER_LINK_TAG).performClick()
        compose.runOnIdle { assertEquals(1 to 0, links to postponed) }
    }

    /** Not now and Back both postpone, and neither asks to link. */
    @Test fun notNowAndBackPostpone() {
        var links = 0
        var postponed = 0
        compose.setContent { WhiteNoiseTheme { DeviceLinkOfferDialog({ links++ }, { postponed++ }) } }
        compose.onNodeWithText(context.getString(R.string.link_request_not_now)).performClick()
        Espresso.pressBack()
        compose.runOnIdle { assertEquals(0 to 2, links to postponed) }
    }

    /** The reminder's two actions each send their own answer. */
    @Test fun theReminderLinksOrDismisses() {
        var links = 0
        var dismissed = 0
        compose.setContent { WhiteNoiseTheme { DeviceLinkReminderBanner({ links++ }, { dismissed++ }) } }
        compose.onNodeWithText(context.getString(R.string.link_offer_reminder)).assertIsDisplayed()
        compose.onNodeWithTag(DEVICE_LINK_REMINDER_LINK_TAG).performClick()
        compose.runOnIdle { assertEquals(1 to 0, links to dismissed) }
        compose.onNodeWithTag(DEVICE_LINK_REMINDER_DISMISS_TAG).performClick()
        compose.runOnIdle { assertEquals(1 to 1, links to dismissed) }
    }

    /** Opening linking from the offer without a screen lock shows guidance inside the dialog on first try and retry. */
    @Test
    fun offerDialogShowsScreenLockGuidanceOnFirstAttemptAndRetryWithoutStartingLink() {
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        Shadows.shadowOf(keyguard).setIsDeviceSecure(false)
        var startCalls = 0
        val appState = linkOfferAppState(onStartDeviceLink = { startCalls += 1 })
        val offers = DeviceLinkOffers.shared(context)
        offers.recordSignIn(ACCOUNT_HEX, otherInstallationFound = true)
        val expectedGuidance = context.getString(R.string.toast_app_lock_screen_lock_required)
        try {
            compose.setContent { WhiteNoiseTheme { DeviceLinkOfferHost(appState, blocked = false) } }
            compose.onNodeWithTag(DEVICE_LINK_OFFER_LINK_TAG).performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithTag(DEVICE_LINK_FAILED_TAG).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag(DEVICE_LINK_FAILED_TAG).assertIsDisplayed()
            compose.onNodeWithText(expectedGuidance).assertIsDisplayed()
            compose.runOnIdle { assertEquals(0, startCalls) }

            compose.onNodeWithTag(DEVICE_LINK_PRIMARY_TAG).performClick()
            compose.onNodeWithTag(DEVICE_LINK_FAILED_TAG).assertIsDisplayed()
            compose.onNodeWithText(expectedGuidance).assertIsDisplayed()
            compose.runOnIdle { assertEquals(0, startCalls) }
        } finally {
            offers.closeLinking()
            offers.clear(ACCOUNT_HEX)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun linkOfferAppState(onStartDeviceLink: () -> Unit): WhiteNoiseAppState {
        val emptySnapshot = DeviceLinkSnapshotFfi(null, emptyList(), emptyList(), false)
        val marmot =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { proxy, method, arguments ->
                when (method.name) {
                    "deviceLinkSnapshot" -> emptySnapshot
                    "linkedDevices" -> emptyList<LinkedDeviceFfi>()
                    "startDeviceLink" -> {
                        onStartDeviceLink()
                        emptySnapshot
                    }
                    "toString" -> "DeviceLinkOfferTestMarmotFake"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === arguments?.firstOrNull()
                    else -> {
                        val failure = UnsupportedOperationException("Unexpected Marmot call: ${method.name}")
                        val continuation = arguments?.lastOrNull() as? Continuation<Any?> ?: throw failure
                        continuation.resumeWithException(failure)
                        COROUTINE_SUSPENDED
                    }
                }
            } as MarmotInterface
        return WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore.forContext(context),
            accountIdHexResolver = { ACCOUNT_HEX },
            accounts = listOf(StateRecords.accountSummary(label = ACCOUNT_REF, accountIdHex = ACCOUNT_HEX)),
            activeAccountRef = ACCOUNT_REF,
            initialMarmotRuntime = AppMarmotRuntime(rootPath = "test", marmot = marmot),
        )
    }

    private companion object {
        const val ACCOUNT_REF = "offer-account"
        val ACCOUNT_HEX = "ab".repeat(32)
    }
}
