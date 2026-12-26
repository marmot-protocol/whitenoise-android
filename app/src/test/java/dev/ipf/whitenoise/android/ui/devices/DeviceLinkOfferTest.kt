package dev.ipf.whitenoise.android.ui.devices

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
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
import dev.ipf.marmotkit.EventsSubscription
import dev.ipf.marmotkit.LinkedDeviceFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.NewDeviceLinkStateFfi
import dev.ipf.marmotkit.NoPointer
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.editor.nativeHandleStub
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.DeviceLinkOfferStage
import dev.ipf.whitenoise.android.state.DeviceLinkOffers
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

/** The sign-in offer and the chat list's reminder send only the answer the user chose. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h900dp-mdpi")
class DeviceLinkOfferTest {
    @get:Rule val compose = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val offers = DeviceLinkOffers.shared(context)

    /** Closes any linking steps a test opened and forgets its accounts' offers, as the store outlives a test. */
    @After fun closeLinking() {
        offers.closeLinking()
        PROFILES.forEach { offers.clear(it.accountIdHex) }
    }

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

    /** Blocking/unmounting the offer host mid-exit animation after Not now still records the Reminder stage. */
    @Test fun notNowPersistsReminderImmediatelyEvenIfHostIsBlockedMidAnimation() {
        val account = AccountSummaryFfi("local", "aa11", true, false, false, true, false)
        val app =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore.forContext(context),
                accountIdHexResolver = { account.accountIdHex },
                accounts = listOf(account),
                activeAccountRef = account.label,
            )
        offers.recordSignIn(account.accountIdHex, otherInstallationFound = true)
        val blocked = mutableStateOf(false)
        compose.setContent {
            CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                WhiteNoiseTheme { DeviceLinkOfferHost(app, blocked = blocked.value) }
            }
        }
        compose.onNodeWithTag(DEVICE_LINK_OFFER_TAG).assertIsDisplayed()
        compose.mainClock.autoAdvance = false
        compose.onNodeWithText(context.getString(R.string.link_request_not_now)).performClick()
        // Immediately lock/unmount the host before any dialog exit animation can complete.
        blocked.value = true
        compose.mainClock.advanceTimeByFrame()
        assertEquals(DeviceLinkOfferStage.Reminder, offers.stage(account.accountIdHex))
        offers.clear(account.accountIdHex)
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

    /**
     * App Lock hides the linking steps while White Noise is away. An unlock on them that did not go through is still
     * explained when they come back for the same account and linking flow, and nothing starts without a new unlock.
     * The unlock fails here because Robolectric has no Keystore, which a phone reports as unavailable (#6219).
     */
    @Test fun anUnlockReasonOnTheLinkingStepsSurvivesAppLock() {
        val blocked = mutableStateOf(false)
        val app = linkingApp()
        compose.setContent { WhiteNoiseTheme { DeviceLinkOfferHost(app, blocked = blocked.value) } }
        compose.runOnIdle { offers.openLinking(ACCOUNT.accountIdHex) }
        val unavailable = compose.onNodeWithText(context.getString(R.string.app_lock_auth_unavailable))
        unavailable.assertIsDisplayed()

        compose.runOnIdle { blocked.value = true }
        unavailable.assertDoesNotExist()
        compose.runOnIdle { blocked.value = false }

        unavailable.assertIsDisplayed()
        compose.onNodeWithTag(DEVICE_LINK_PRIMARY_TAG).assertIsDisplayed()
        compose.runOnIdle { assertEquals(ACCOUNT.accountIdHex, offers.linkingFor) }
    }

    /**
     * The reason kept while App Lock hides the steps belongs to one account and one opening of the steps: switching
     * profiles meanwhile, or closing and reopening the steps, shows them without it (#6219).
     */
    @Test fun anUnlockReasonIsNotCarriedToAnotherAccountOrANewLinkingFlow() {
        val blocked = mutableStateOf(false)
        val app = linkingApp()
        compose.setContent { WhiteNoiseTheme { DeviceLinkOfferHost(app, blocked = blocked.value) } }
        compose.runOnIdle { offers.openLinking(ACCOUNT.accountIdHex) }
        val unavailable = compose.onNodeWithText(context.getString(R.string.app_lock_auth_unavailable))
        unavailable.assertIsDisplayed()

        compose.runOnIdle {
            blocked.value = true
            app.switchMediaSessionForTest(OTHER_ACCOUNT.label)
        }
        compose.runOnIdle { app.switchMediaSessionForTest(ACCOUNT.label) }
        compose.runOnIdle { blocked.value = false }
        compose.onNodeWithTag(DEVICE_LINK_PRIMARY_TAG).assertIsDisplayed()
        unavailable.assertDoesNotExist()

        compose.onNodeWithTag(DEVICE_LINK_PRIMARY_TAG).performClick()
        unavailable.assertIsDisplayed()
        compose.runOnIdle { offers.closeLinking() }
        compose.runOnIdle { offers.openLinking(ACCOUNT.accountIdHex, startIfNeeded = false) }
        compose.onNodeWithTag(DEVICE_LINK_PRIMARY_TAG).assertIsDisplayed()
        unavailable.assertDoesNotExist()
    }

    /**
     * Two signed-in profiles on a runtime that reads no link and no other device, on a phone with a screen lock, so
     * the linking steps ask for an unlock as soon as they open.
     */
    private fun linkingApp(): WhiteNoiseAppState {
        shadowOf(context.getSystemService(KeyguardManager::class.java)).setIsDeviceSecure(true)
        shadowOf(ApplicationProvider.getApplicationContext<android.app.Application>())
            .grantPermissions(Manifest.permission.HIDE_OVERLAY_WINDOWS)
        return WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(UiOtherFixtures.NoDrafts),
            accountIdHexResolver = { label -> PROFILES.firstOrNull { it.label == label }?.accountIdHex },
            accounts = PROFILES,
            activeAccountRef = ACCOUNT.label,
            initialMarmotRuntime = AppMarmotRuntime("test", NoLinkNative()),
            marmotIoDispatcher = Dispatchers.Unconfined,
        )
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

    /** Reads no link here and only this device, and fails every other native call. */
    private class NoLinkNative : MarmotInterface by unusedNative() {
        /** No link under way on this device. */
        override suspend fun deviceLinkSnapshot(accountRef: String) =
            DeviceLinkSnapshotFfi(
                null,
                emptyList(),
                emptyList(),
                false,
            )

        /** Only this device, so the offer is not settled. */
        override suspend fun linkedDevices(accountRef: String): List<LinkedDeviceFfi> =
            listOf(
                ffiLinkedDevice("self", isThisDevice = true),
            )

        /** A stream that stays quiet, so nothing reads again on its own. */
        override fun subscribeEvents(): EventsSubscription = nativeHandleStub(QuietEvents::class.java)
    }

    /** Delivers no event and has no native handle to release. */
    private class QuietEvents : EventsSubscription(NoPointer) {
        /** Never returns an event. */
        override suspend fun next(): MarmotEventFfi? = awaitCancellation()

        /** Does nothing, as there is no handle. */
        override fun destroy() = Unit

        /** Does nothing, as there is no handle. */
        override fun close() = Unit
    }

    private companion object {
        val ACCOUNT = UiOtherFixtures.account("local", "aa".repeat(32))
        val OTHER_ACCOUNT = UiOtherFixtures.account("work", "bb".repeat(32))
        val PROFILES = listOf(ACCOUNT, OTHER_ACCOUNT)

        /** Fails every native call a test does not script. */
        fun unusedNative() =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { _, method, _ ->
                throw UnsupportedOperationException("Unused native test call: ${method.name}")
            } as MarmotInterface
    }
}
