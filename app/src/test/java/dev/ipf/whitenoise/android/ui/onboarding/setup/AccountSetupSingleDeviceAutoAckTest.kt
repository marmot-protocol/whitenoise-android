package dev.ipf.whitenoise.android.ui.onboarding.setup

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.OnboardingActionFfi
import dev.ipf.marmotkit.OnboardingDeviceDiscoveryFfi
import dev.ipf.marmotkit.OnboardingStepFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.DeviceLinkOfferStage
import dev.ipf.whitenoise.android.state.DeviceLinkOffers
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.foundOtherInstallation
import dev.ipf.whitenoise.android.ui.devices.DEVICE_LINK_OFFER_TAG
import dev.ipf.whitenoise.android.ui.devices.DeviceLinkOfferHost
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Verifies process-death resilience of Stage 5 auto-acknowledgement: persisting the link offer before acknowledging
 * ensures remounting on Chats after an interrupted setup still presents "Link this device?".
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h900dp-mdpi")
class AccountSetupSingleDeviceAutoAckTest {
    @get:Rule val compose = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    /** Process death between auto-ack and Chats activation still shows "Link this device?" on remount. */
    @Test fun processDeathAfterAutoAckStillShowsLinkOfferOnChats() =
        runTest {
            val accountId = SETUP_TEST_ACCOUNT
            val offers = DeviceLinkOffers.shared(context)
            offers.clear(accountId)

            val snapshot =
                setupSnapshot(OnboardingStepFfi.SINGLE_DEVICE, listOf(OnboardingActionFfi.CONTINUE_ANYWAY)).also {
                    it.singleDeviceNotice =
                        setupDeviceNotice(
                            OnboardingDeviceDiscoveryFfi.OTHER_INSTALLATION_POSSIBLE,
                            discoveryComplete = true,
                        )
                }
            var ackedAfterPersist = false
            val client =
                FakeSetupClient(snapshot).apply {
                    executeResult = {
                        // Offer must ALREADY be persisted on disk when MDK receives the acknowledgement.
                        assertEquals(DeviceLinkOfferStage.Offer, offers.stage(accountId))
                        ackedAfterPersist = true
                        // Simulate process death before Chats activation by returning a ready snapshot while onReady
                        // never finishes activating.
                        setupSnapshot(revision = 4uL, ready = true).also { next -> current = next }
                    }
                }
            val controller =
                AccountSetupController(
                    accountId,
                    client,
                    backgroundScope,
                    { true },
                    { false },
                    {},
                    onBeforeAutoAcknowledgeSingleDevice = { notice ->
                        offers.recordSignInSync(accountId, foundOtherInstallation(notice))
                    },
                )
            controller.reconnect()
            runCurrent()
            assertEquals(true, ackedAfterPersist)
            controller.close()

            // Fresh DeviceLinkOffers reading persisted SharedPreferences (simulating cold restart after process death).
            val prefs = context.getSharedPreferences(DeviceLinkOffers.PREFERENCES_NAME, Context.MODE_PRIVATE)
            val afterRestart = DeviceLinkOffers(prefs)
            assertEquals(DeviceLinkOfferStage.Offer, afterRestart.stage(accountId))

            // Mounting DeviceLinkOfferHost on Chats displays "Link this device?".
            val summary = AccountSummaryFfi("personal", accountId, true, false, false, true, false)
            val app =
                WhiteNoiseAppState(
                    context = context,
                    draftStore = DraftStore.forContext(context),
                    accountIdHexResolver = { accountId },
                    accounts = listOf(summary),
                    activeAccountRef = summary.label,
                )
            compose.setContent { WhiteNoiseTheme { DeviceLinkOfferHost(app, blocked = false) } }
            compose.onNodeWithTag(DEVICE_LINK_OFFER_TAG).assertIsDisplayed()
            compose.onNodeWithText(context.getString(R.string.link_offer_title)).assertIsDisplayed()
            compose.onNodeWithText(context.getString(R.string.link_offer_detail)).assertIsDisplayed()
            offers.clear(accountId)
            assertNull(afterRestart.stage(accountId))
        }

    /** Tapping Not now after auto-ack sets Reminder; finish() must not overwrite Reminder back to Offer. */
    @Test fun finishAfterAutoAckAndPostponePreservesReminder() =
        runTest {
            val accountId = SETUP_TEST_ACCOUNT
            val offers = DeviceLinkOffers.shared(context)
            offers.clear(accountId)

            val otherFound =
                setupDeviceNotice(
                    OnboardingDeviceDiscoveryFfi.OTHER_INSTALLATION_POSSIBLE,
                    discoveryComplete = true,
                )
            val readySnapshot =
                setupSnapshot(revision = 4uL, ready = true).also {
                    it.singleDeviceNotice = otherFound
                }
            val client = FakeSetupClient(readySnapshot)
            val tracker = SingleDeviceOfferTracker()

            // Stage 5 auto-ack persisted Offer, then the user tapped Not now before finish() ran.
            assertEquals(true, tracker.beforeAutoAck(1L, offers, accountId, otherFound))
            assertEquals(DeviceLinkOfferStage.Offer, offers.stage(accountId))
            offers.postpone(accountId)
            assertEquals(DeviceLinkOfferStage.Reminder, offers.stage(accountId))

            tracker.onFinish(1L, offers, client, accountId)
            assertEquals(DeviceLinkOfferStage.Reminder, offers.stage(accountId))

            // Even on a fresh tracker (e.g. after process restart), existing Reminder stays intact.
            SingleDeviceOfferTracker().onFinish(1L, offers, client, accountId)
            assertEquals(DeviceLinkOfferStage.Reminder, offers.stage(accountId))

            offers.clear(accountId)
            assertNull(offers.stage(accountId))
        }

    /** If a NoneFound auto-ack fails and a retry later discovers another installation, finish() still saves Offer. */
    @Test fun noneFoundAutoAckFailureDoesNotSuppressLaterManualOffer() =
        runTest {
            val accountId = SETUP_TEST_ACCOUNT
            val offers = DeviceLinkOffers.shared(context)
            offers.clear(accountId)

            val noneFound = setupDeviceNotice(OnboardingDeviceDiscoveryFfi.NONE_FOUND, discoveryComplete = true)
            val otherFound =
                setupDeviceNotice(
                    OnboardingDeviceDiscoveryFfi.OTHER_INSTALLATION_POSSIBLE,
                    discoveryComplete = false,
                )
            val readySnapshot =
                setupSnapshot(revision = 4uL, ready = true).also {
                    it.singleDeviceNotice = otherFound
                }
            val client = FakeSetupClient(readySnapshot)
            val tracker = SingleDeviceOfferTracker()

            // First auto-ack attempt saw NoneFound (persisted nothing), then failed before completing.
            assertEquals(true, tracker.beforeAutoAck(1L, offers, accountId, noneFound))
            assertNull(offers.stage(accountId))

            // A retry on the same setup mount discovers another installation and finishes manually.
            tracker.onFinish(1L, offers, client, accountId)
            assertEquals(DeviceLinkOfferStage.Offer, offers.stage(accountId))

            offers.clear(accountId)
            assertNull(offers.stage(accountId))
        }
}
