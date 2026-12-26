package dev.ipf.whitenoise.android.ui.onboarding.setup

import android.content.Context
import android.content.SharedPreferences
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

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

    /**
     * Process death between auto-ack and Chats activation still shows "Link this device?" on remount, and
     * verifies the offer is durably committed (via commit(), not apply()) before MDK receives acknowledgement.
     */
    @Test fun processDeathAfterAutoAckStillShowsLinkOfferOnChats() =
        runTest {
            val accountId = SETUP_TEST_ACCOUNT
            val committedDisk = mutableMapOf<String, String>()
            val trackedOffers = DeviceLinkOffers(commitOnlyPreferences(committedDisk))
            val sharedOffers = DeviceLinkOffers.shared(context).apply { clear(accountId) }
            val snapshot =
                setupSnapshot(OnboardingStepFfi.SINGLE_DEVICE, listOf(OnboardingActionFfi.CONTINUE_ANYWAY)).also {
                    it.singleDeviceNotice =
                        setupDeviceNotice(
                            OnboardingDeviceDiscoveryFfi.OTHER_INSTALLATION_POSSIBLE,
                            discoveryComplete = true,
                        )
                }
            var ackedAfterDurableCommit = false
            val client =
                FakeSetupClient(snapshot).apply {
                    executeResult = {
                        // Offer must ALREADY be synchronously committed to disk (not queued via apply()) before ack.
                        val coldReader = DeviceLinkOffers(commitOnlyPreferences(committedDisk))
                        assertEquals(DeviceLinkOfferStage.Offer, coldReader.stage(accountId))
                        ackedAfterDurableCommit = true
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
                        val found = foundOtherInstallation(notice)
                        trackedOffers.recordSignInSync(accountId, found) &&
                            sharedOffers.recordSignInSync(accountId, found)
                    },
                )
            controller.reconnect()
            runCurrent()
            assertEquals(true, ackedAfterDurableCommit)
            controller.close()

            // Fresh DeviceLinkOffers backed only by synchronously committed disk state (cold restart after death).
            val coldStage = DeviceLinkOffers(commitOnlyPreferences(committedDisk)).stage(accountId)
            assertEquals(DeviceLinkOfferStage.Offer, coldStage)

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
            sharedOffers.clear(accountId)
            assertNull(sharedOffers.stage(accountId))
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

    /** A negative re-check in the same mount clears the tracked token so onFinish never recreates the offer. */
    @Test fun negativeReCheckClearsPersistedOfferTokenSoFinishDoesNotRecreateOffer() =
        runTest {
            val accountId = SETUP_TEST_ACCOUNT
            val offers = DeviceLinkOffers.shared(context).apply { clear(accountId) }
            val otherFound =
                setupDeviceNotice(
                    OnboardingDeviceDiscoveryFfi.OTHER_INSTALLATION_POSSIBLE,
                    discoveryComplete = true,
                )
            val noneFound =
                setupDeviceNotice(
                    OnboardingDeviceDiscoveryFfi.NONE_FOUND,
                    discoveryComplete = true,
                )
            val readySnapshot = setupSnapshot(revision = 5uL, ready = true).also { it.singleDeviceNotice = noneFound }
            val client = FakeSetupClient(readySnapshot)
            val tracker = SingleDeviceOfferTracker()

            assertTrue(tracker.beforeAutoAck(1L, offers, accountId, otherFound))
            assertEquals(DeviceLinkOfferStage.Offer, offers.stage(accountId))

            assertTrue(tracker.beforeAutoAck(1L, offers, accountId, noneFound))
            assertNull(offers.stage(accountId))

            tracker.onFinish(1L, offers, client, accountId)
            assertNull(offers.stage(accountId))
        }

    /** Pre-import cleanup cannot erase a committed link offer during setup, and onFinish restores if pruned. */
    @Test fun preImportCleanupDoesNotEraseOfferBeforeOnboardingFinishes() =
        runTest {
            val existingAccount = "bb".repeat(32)
            val newAccount = SETUP_TEST_ACCOUNT
            val offers = DeviceLinkOffers.shared(context).apply { clear(newAccount) }
            val otherFound =
                setupDeviceNotice(
                    OnboardingDeviceDiscoveryFfi.OTHER_INSTALLATION_POSSIBLE,
                    discoveryComplete = true,
                )
            val readySnapshot = setupSnapshot(revision = 4uL, ready = true).also { it.singleDeviceNotice = otherFound }
            val client = FakeSetupClient(readySnapshot)
            val tracker = SingleDeviceOfferTracker()

            assertTrue(tracker.beforeAutoAck(1L, offers, newAccount, otherFound))
            assertEquals(DeviceLinkOfferStage.Offer, offers.stage(newAccount))

            // While onboarding is still running (phase != Ready), DeviceLinkOfferHost must not prune the new account.
            val existing = AccountSummaryFfi("personal", existingAccount, true, false, false, true, false)
            val app =
                WhiteNoiseAppState(
                    context = context,
                    draftStore = DraftStore.forContext(context),
                    accountIdHexResolver = { existingAccount },
                    accounts = listOf(existing),
                    activeAccountRef = existing.label,
                )
            compose.setContent { WhiteNoiseTheme { DeviceLinkOfferHost(app, blocked = false) } }
            compose.waitForIdle()
            assertEquals(DeviceLinkOfferStage.Offer, offers.stage(newAccount))

            // Even if retainAccounts ran with pre-import accounts before finish(), onFinish restores Offer.
            offers.retainAccounts(listOf(existingAccount))
            assertNull(offers.stage(newAccount))
            tracker.onFinish(1L, offers, client, newAccount)
            assertEquals(DeviceLinkOfferStage.Offer, offers.stage(newAccount))
            offers.clear(newAccount)
        }

    /** A commit() failure blocks OTHER_INSTALLATION_POSSIBLE auto-ack, but never blocks NONE_FOUND setup. */
    @Test fun commitFailureDoesNotBlockNoneFoundAutoAck() =
        runTest {
            val accountId = SETUP_TEST_ACCOUNT
            val failingOffers = DeviceLinkOffers(commitOnlyPreferences(mutableMapOf(), commitSucceeds = false))
            val tracker = SingleDeviceOfferTracker()

            val otherFound =
                setupDeviceNotice(
                    OnboardingDeviceDiscoveryFfi.OTHER_INSTALLATION_POSSIBLE,
                    discoveryComplete = true,
                )
            assertFalse(tracker.beforeAutoAck(1L, failingOffers, accountId, otherFound))

            val noneFoundSnapshot =
                setupSnapshot(OnboardingStepFfi.SINGLE_DEVICE, listOf(OnboardingActionFfi.CONTINUE_ANYWAY)).also {
                    it.singleDeviceNotice =
                        setupDeviceNotice(OnboardingDeviceDiscoveryFfi.NONE_FOUND, discoveryComplete = true)
                }
            var acked = false
            val client =
                FakeSetupClient(noneFoundSnapshot).apply {
                    executeResult = {
                        acked = true
                        setupSnapshot(revision = 4uL, ready = true).also { next -> current = next }
                    }
                }
            val controller =
                AccountSetupController(
                    accountId,
                    client,
                    backgroundScope,
                    { true },
                    { true },
                    {},
                    onBeforeAutoAcknowledgeSingleDevice = { notice ->
                        tracker.beforeAutoAck(2L, failingOffers, accountId, notice)
                    },
                )
            controller.reconnect()
            runCurrent()
            assertTrue(acked)
            val finalSnapshot = controller.state.value.snapshot
            assertTrue(finalSnapshot?.ready == true)
            controller.close()
        }

    /**
     * A SharedPreferences view backed strictly by synchronously committed entries: [SharedPreferences.Editor.commit]
     * flushes to [committedDisk], while [SharedPreferences.Editor.apply] leaves [committedDisk] untouched so process
     * death before async flush is faithfully reproduced.
     */
    private fun commitOnlyPreferences(
        committedDisk: MutableMap<String, String>,
        commitSucceeds: Boolean = true,
    ): SharedPreferences =
        Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getString" -> committedDisk[args[0] as String] ?: args[1] as? String
                "getAll" -> HashMap(committedDisk)
                "edit" -> commitOnlyEditor(committedDisk, commitSucceeds)
                else -> error("Unexpected SharedPreferences call: ${method.name}")
            }
        } as SharedPreferences

    private fun commitOnlyEditor(
        committedDisk: MutableMap<String, String>,
        commitSucceeds: Boolean,
    ): SharedPreferences.Editor {
        val stagedPut = mutableMapOf<String, String>()
        val stagedRemove = mutableSetOf<String>()
        var cleared = false
        return Proxy.newProxyInstance(
            SharedPreferences.Editor::class.java.classLoader,
            arrayOf(SharedPreferences.Editor::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "putString" -> {
                    val k = args[0] as String
                    val v = args[1] as? String
                    if (v == null) stagedRemove += k else stagedPut[k] = v
                    proxy
                }
                "remove" -> {
                    val k = args[0] as String
                    stagedPut.remove(k)
                    stagedRemove += k
                    proxy
                }
                "clear" -> {
                    cleared = true
                    stagedPut.clear()
                    stagedRemove.clear()
                    proxy
                }
                "commit" -> {
                    if (!commitSucceeds) return@newProxyInstance false
                    if (cleared) committedDisk.clear()
                    stagedRemove.forEach { committedDisk.remove(it) }
                    committedDisk.putAll(stagedPut)
                    true
                }
                "apply" -> Unit
                else -> error("Unexpected SharedPreferences.Editor call: ${method.name}")
            }
        } as SharedPreferences.Editor
    }
}
