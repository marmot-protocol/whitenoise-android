package dev.ipf.whitenoise.android.ui.devices

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.DeviceLinkSnapshotFfi
import dev.ipf.marmotkit.NewDeviceLinkStateFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.DeviceLinkOffers
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The sign-in offer and the chat list's reminder send only the answer the user chose. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h900dp-mdpi")
class DeviceLinkOfferTest {
    @get:Rule val compose = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    /** The mounted host updates when sign-in publishes a choice and when the user postpones it. */
    @Test fun hostObservesOfferWrittenAfterLaunchAndItsDismissal() {
        val account = AccountSummaryFfi("local", "aa11", true, false, false, true, false)
        val app =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore.forContext(context),
                accountIdHexResolver = { account.accountIdHex },
                accounts = listOf(account),
                activeAccountRef = account.label,
            )
        compose.setContent { WhiteNoiseTheme { DeviceLinkOfferHost(app, blocked = false) } }
        compose.onNodeWithTag(DEVICE_LINK_OFFER_TAG).assertDoesNotExist()
        val offers = DeviceLinkOffers.shared(context)
        compose.runOnIdle { offers.recordSignIn(account.accountIdHex, otherInstallationFound = true) }
        compose.onNodeWithTag(DEVICE_LINK_OFFER_TAG).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.link_request_not_now)).performClick()
        compose.onNodeWithTag(DEVICE_LINK_OFFER_TAG).assertDoesNotExist()
        compose.runOnIdle { offers.clear(account.accountIdHex) }
    }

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
        val open = mutableStateOf(true)
        compose.setContent {
            WhiteNoiseTheme {
                if (open.value) DeviceLinkOfferDialog({ links++ }, { postponed++ })
            }
        }
        compose.onNodeWithText(context.getString(R.string.link_request_not_now)).performClick()
        compose.runOnIdle { open.value = false }
        compose.runOnIdle { open.value = true }
        compose.onNodeWithTag(DEVICE_LINK_OFFER_TAG).assertIsDisplayed()
        Espresso.pressBack()
        compose.runOnIdle { assertEquals(0 to 2, links to postponed) }
    }

    /** Only the active account can resume a comparison, even if it already dismissed the sign-in offer. */
    @Test fun comparisonResumesTheExistingLinkAndYieldsToTheProtectedScreen() {
        val account = AccountSummaryFfi("local", "aa11", true, false, false, true, false)
        val app =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore.forContext(context),
                accountIdHexResolver = { account.accountIdHex },
                accounts = listOf(account),
                activeAccountRef = account.label,
            )
        val watcher = app.deviceLinkRequests
        val offers = DeviceLinkOffers.shared(context)
        val comparison =
            DeviceLinkSnapshotFfi(
                newDevice = NewDeviceLinkStateFfi.Comparing(fixtureCode()),
                prompts = emptyList(),
                moves = emptyList(),
                deviceGroupStalled = false,
            )
        val waiting = comparison.copy(newDevice = NewDeviceLinkStateFfi.WaitingForAnswer)
        watcher.accept("other", comparison, null)
        watcher.accept(account.label, waiting, null)
        compose.setContent { WhiteNoiseTheme { DeviceLinkReminder(app) } }
        val compare = compose.onNodeWithText(context.getString(R.string.link_device_compare_title))
        compare.assertDoesNotExist()
        compose.runOnIdle { watcher.accept(account.label, comparison, waiting) }
        compare.assertIsDisplayed()
        compose.runOnIdle { offers.postpone(account.accountIdHex) }
        compose.onNodeWithTag(DEVICE_LINK_REMINDER_TAG).assertDoesNotExist()
        compose.runOnIdle { watcher.blocked = true }
        compare.performClick()
        compose.runOnIdle {
            assertEquals(null, offers.linkingFor)
            watcher.blocked = false
        }
        compare.performClick()
        compose.runOnIdle {
            assertEquals(account.accountIdHex, offers.linkingFor)
            assertFalse(offers.takeStartRequest())
        }
        compare.assertDoesNotExist()
        compose.runOnIdle { offers.closeLinking() }
        compare.assertIsDisplayed()
        val joining = comparison.copy(newDevice = NewDeviceLinkStateFfi.Joining)
        compose.runOnIdle { watcher.accept(account.label, joining, comparison) }
        compare.assertDoesNotExist()
        compose.runOnIdle { offers.clear(account.accountIdHex) }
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
}
