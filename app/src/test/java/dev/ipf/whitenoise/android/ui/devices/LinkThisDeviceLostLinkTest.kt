package dev.ipf.whitenoise.android.ui.devices

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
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

        /** MDK's snapshot with this device's own link in [state], or none. */
        fun snapshotWith(state: NewDeviceLinkStateFfi?) = DeviceLinkSnapshotFfi(state, emptyList(), emptyList(), false)
    }
}
