package dev.ipf.whitenoise.android.ui.devices

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.ipf.marmotkit.DeviceLinkEndReasonFfi
import dev.ipf.marmotkit.DeviceLinkSnapshotFfi
import dev.ipf.marmotkit.NewDeviceLinkStateFfi
import dev.ipf.whitenoise.android.state.DeviceLinkController
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The new device's link page tells a link MDK stopped reporting while it was under way from one that never started,
 * so returning to the first step always says why (#6219).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h2000dp-mdpi")
class LinkThisDeviceLostLinkTest {
    @get:Rule val compose = createComposeRule()

    /** Waiting for an answer, then no link: the page says the link was interrupted and offers Try again. */
    @Test fun aLinkThatVanishesWhileWaitingSaysItWasInterrupted() = vanishes(NewDeviceLinkStateFfi.WaitingForAnswer)

    /** Comparing the emoji, then no link: the page says the link was interrupted and offers Try again. */
    @Test
    fun aLinkThatVanishesWhileComparingSaysItWasInterrupted() = vanishes(NewDeviceLinkStateFfi.Comparing(fixtureCode()))

    /** A page opened with no earlier link offers to link without claiming that one was interrupted. */
    @Test
    fun aPageOpenedWithNoLinkDoesNotSayOneWasInterrupted() =
        runTest {
            val controller = DeviceLinkController(ACCOUNT, ScriptedDeviceLinkNative()).apply { refreshLink() }
            mount(controller)

            compose.onNodeWithText(JOIN_DETAIL).assertIsDisplayed()
            compose.onNodeWithText(LOST_DETAIL).assertDoesNotExist()
        }

    /** A link that ended with MDK's reason and is later forgotten is not reported as interrupted. */
    @Test
    fun anEndedLinkThatIsForgottenIsNotReportedAsInterrupted() =
        runTest {
            val native =
                ScriptedDeviceLinkNative().apply {
                    snapshot = snapshotWith(NewDeviceLinkStateFfi.Ended(DeviceLinkEndReasonFfi.TIMED_OUT))
                }
            val controller = DeviceLinkController(ACCOUNT, native).apply { refreshLink() }
            mount(controller)
            native.snapshot = snapshotWith(null)
            controller.refreshLink()

            compose.onNodeWithText(JOIN_DETAIL).assertIsDisplayed()
            compose.onNodeWithText(LOST_DETAIL).assertDoesNotExist()
        }

    /**
     * A link MDK stops reporting while it joins is not reported as interrupted: MDK keeps its wait for the Welcome on
     * disk, so the link can still finish.
     */
    @Test
    fun aLinkThatVanishesWhileJoiningIsNotReportedAsInterrupted() =
        runTest {
            val native = ScriptedDeviceLinkNative().apply { snapshot = snapshotWith(NewDeviceLinkStateFfi.Joining) }
            val controller = DeviceLinkController(ACCOUNT, native).apply { refreshLink() }
            mount(controller)
            native.snapshot = snapshotWith(null)
            controller.refreshLink()

            compose.onNodeWithText(LOST_DETAIL).assertDoesNotExist()
        }

    /** Cancelling here is not reported as an interruption, even when MDK forgets the link at once. */
    @Test
    fun cancellingHereIsNotReportedAsInterrupted() =
        runTest {
            val native =
                ScriptedDeviceLinkNative().apply { snapshot = snapshotWith(NewDeviceLinkStateFfi.WaitingForAnswer) }
            val controller = DeviceLinkController(ACCOUNT, native).apply { refreshLink() }
            mount(controller)
            native.snapshot = snapshotWith(null)
            compose.onNodeWithTag(DEVICE_LINK_SECONDARY_TAG).performClick()

            compose.onNodeWithText(JOIN_DETAIL).assertIsDisplayed()
            compose.onNodeWithText(LOST_DETAIL).assertDoesNotExist()
        }

    /**
     * A page recreated while a link waits, whose first read of MDK fails, says the check failed and offers Retry. It
     * does not say the link was interrupted, which would send the user to close a request that may still be valid.
     * Only a read that succeeds and lists no link here shows the lost-link step, and Retry starts nothing (#6219).
     */
    @Test
    fun aFailedReadAfterRecreationOffersRetryUntilARealReadShowsTheLinkIsGone() =
        runTest {
            val native =
                ScriptedDeviceLinkNative().apply { snapshot = snapshotWith(NewDeviceLinkStateFfi.WaitingForAnswer) }
            var controller = DeviceLinkController(ACCOUNT, native).apply { refreshLink() }
            var newLinks = 0
            val restoration = StateRestorationTester(compose)
            restoration.setContent {
                WhiteNoiseTheme { LinkThisDeviceRoute(controller = controller, onClose = {}) { newLinks++ } }
            }
            compose.onNodeWithText(WAITING_DETAIL).assertIsDisplayed()

            native.readFailure = IllegalStateException("MDK read failed")
            controller = DeviceLinkController(ACCOUNT, native)
            restoration.emulateSavedInstanceStateRestore()
            controller.refreshLink()

            compose.onNodeWithText(LOST_DETAIL).assertDoesNotExist()
            compose.onNodeWithText(READ_FAILED_DETAIL).assertIsDisplayed()
            compose.onNodeWithTag(DEVICE_LINK_PRIMARY_TAG).assertTextEquals("Retry")

            native.readFailure = null
            native.snapshot = snapshotWith(null)
            compose.onNodeWithTag(DEVICE_LINK_PRIMARY_TAG).performClick()

            compose.onNodeWithText(LOST_DETAIL).assertIsDisplayed()
            compose.onNodeWithText(READ_FAILED_DETAIL).assertDoesNotExist()
            assertEquals(0 to 0, native.startCalls to newLinks)
        }

    /** Shows [state] on the page, then MDK no longer lists a link, and checks the page explains it. */
    private fun vanishes(state: NewDeviceLinkStateFfi) =
        runTest {
            val native = ScriptedDeviceLinkNative().apply { snapshot = snapshotWith(state) }
            val controller = DeviceLinkController(ACCOUNT, native).apply { refreshLink() }
            mount(controller)
            compose.onNodeWithText(LOST_DETAIL).assertDoesNotExist()

            native.snapshot = snapshotWith(null)
            controller.refreshLink()

            compose.onNodeWithText(LOST_DETAIL).assertIsDisplayed()
            compose.onNodeWithTag(DEVICE_LINK_PRIMARY_TAG).assertTextEquals("Try again")
        }

    /** The new device's link page for [controller], as Devices shows it. */
    private fun mount(controller: DeviceLinkController) {
        compose.setContent {
            WhiteNoiseTheme { LinkThisDeviceRoute(controller = controller, onClose = {}, onStartNewLink = {}) }
        }
    }

    private companion object {
        const val ACCOUNT = "npub-test"
        const val JOIN_DETAIL = "Join the devices already linked to this account."
        const val LOST_DETAIL = "The link was interrupted. Close the old request on your other device, then try again."
        const val READ_FAILED_DETAIL = "Couldn’t check whether this device is being linked. Nothing was cancelled."
        const val WAITING_DETAIL =
            "Open White Noise on another device signed in to this account. Look for the link request there and keep " +
                "both apps open."

        /** MDK's snapshot with this device's own link in [state], or none. */
        fun snapshotWith(state: NewDeviceLinkStateFfi?) = DeviceLinkSnapshotFfi(state, emptyList(), emptyList(), false)
    }
}
