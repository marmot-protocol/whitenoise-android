package dev.ipf.whitenoise.android.ui.screenshot

import android.Manifest
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.CompromiseWarningItemFfi
import dev.ipf.marmotkit.CompromiseWarningReasonFfi
import dev.ipf.marmotkit.UnrecognizedSignInStateFfi
import dev.ipf.whitenoise.android.state.DeviceLinkAttempt
import dev.ipf.whitenoise.android.state.LinkedDeviceChatCounts
import dev.ipf.whitenoise.android.state.SignInListState
import dev.ipf.whitenoise.android.ui.devices.DEVICE_DETAIL_REMOVE_TAG
import dev.ipf.whitenoise.android.ui.devices.DEVICE_DETAIL_RENAME_TAG
import dev.ipf.whitenoise.android.ui.devices.FIXTURE_LINKED_AT
import dev.ipf.whitenoise.android.ui.devices.LINKED_DEVICES_REPAIR_TAG
import dev.ipf.whitenoise.android.ui.devices.LinkedDeviceDetailContent
import dev.ipf.whitenoise.android.ui.devices.LinkedDevicesContent
import dev.ipf.whitenoise.android.ui.devices.LinkedDevicesHealth
import dev.ipf.whitenoise.android.ui.devices.PendingDeviceRemovalDialog
import dev.ipf.whitenoise.android.ui.devices.RepairDeviceLinkDialog
import dev.ipf.whitenoise.android.ui.devices.SignInReviewDialog
import dev.ipf.whitenoise.android.ui.devices.SignInReviewState
import dev.ipf.whitenoise.android.ui.devices.fixtureDevice
import dev.ipf.whitenoise.android.ui.devices.fixtureRoster
import dev.ipf.whitenoise.android.ui.devices.fixtureRosterState
import dev.ipf.whitenoise.android.ui.devices.pendingDeviceRemovalAdvice
import dev.ipf.whitenoise.android.ui.devices.signIn
import org.junit.Rule
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** A device's page, the roster's standing notices and counts, and the removal, repair and sign-in review dialogs. */
@Config(qualifiers = "en-rUS-w360dp-h900dp-mdpi")
class DeviceManagementScreenshotTest : ShotsComposeTest() {
    @get:Rule val clock = ShotsClockRule()

    @Test fun otherDeviceLight() {
        val tablet = fixtureDevice("tablet", label = "Tablet", lastActiveAtSeconds = 1_794_488_400)
        show(dark = false) { LinkedDeviceDetailContent(tablet, busy = false, onBack = {}) }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/linked_device_detail_other_light.png")
    }

    /** This device's page, which has no removal. */
    @Test fun thisDeviceDark() {
        val self = fixtureDevice("self", label = "Pixel", isThisDevice = true)
        show(dark = true) { LinkedDeviceDetailContent(self, busy = false, onBack = {}) }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/linked_device_detail_this_dark.png")
    }

    /** A device being removed, in RTL at double font scale on true-black surfaces. */
    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w360dp-h2200dp-mdpi")
    fun removingDeviceAmoledRtlLargeFont() {
        val old = fixtureDevice("old", label = "Old phone", removalPending = true)
        show(dark = true, amoled = true, rtl = true) { LinkedDeviceDetailContent(old, busy = false, onBack = {}) }
        composeRule.onRoot().captureRoboImage(
            "src/test/snapshots/linked_device_detail_removing_amoled_rtl_large_font.png",
        )
    }

    @Test fun renameDialogLight() {
        val tablet = fixtureDevice("tablet", label = "Tablet")
        show(dark = false) { LinkedDeviceDetailContent(tablet, busy = false, onBack = {}) }
        composeRule.onNodeWithTag(DEVICE_DETAIL_RENAME_TAG).performClick()
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/linked_device_rename_light.png")
    }

    @Test fun removeDialogDark() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.HIDE_OVERLAY_WINDOWS)
        val tablet = fixtureDevice("tablet", label = "Tablet")
        show(dark = true) { LinkedDeviceDetailContent(tablet, busy = false, onBack = {}) }
        composeRule.onNodeWithTag(DEVICE_DETAIL_REMOVE_TAG).performScrollTo().performClick()
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/linked_device_remove_dark.png")
    }

    @Test fun expiredLinkAttemptLight() {
        val attempt = DeviceLinkAttempt("expired", 1_794_488_400L, reviewed = false)
        val health = LinkedDevicesHealth(missedLinks = listOf(attempt))
        show(dark = false) { LinkedDevicesContent(fixtureRosterState(), onBack = {}, health = health) }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/linked_devices_expired_attempt_light.png")
    }

    /** The roster with a security warning, a stalled device, an overdue refresh, chat counts and sign-ins. */
    @Test
    @Config(qualifiers = "en-rUS-w360dp-h2600dp-mdpi")
    fun rosterWithEverythingLight() {
        show(dark = false) { LinkedDevicesContent(fixtureRosterState(), onBack = {}, health = everything()) }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/linked_devices_health_light.png")
    }

    /** Reviewing a new sign-in: Not now, Mine, don't link and This wasn't me. */
    @Test fun signInReviewNewLight() {
        show(dark = false) { SignInReviewDialog(signIn("a"), onAnswer = {}, onClose = {}) }
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/sign_in_review_new_light.png")
    }

    /** The warning and primary action for a sign-in with a missing or different security key. */
    @Test fun signInReviewOtherKeyLight() {
        val other = signIn("a").copy(otherPqKey = true)
        show(dark = false) { SignInReviewDialog(other, onAnswer = {}, onClose = {}) }
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/sign_in_review_other_key_light.png")
    }

    /** The security warning and all choices remain readable in right-to-left layouts at double font scale. */
    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w360dp-h1800dp-mdpi")
    fun signInReviewOtherKeyRtlLargeFont() {
        val other = signIn("a").copy(otherPqKey = true)
        show(dark = true, amoled = true, rtl = true) {
            SignInReviewDialog(other, onAnswer = {}, onClose = {})
        }
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/sign_in_review_other_key_rtl_large.png")
    }

    /** Reviewing a sign-in from before this device, with the missing-link note and I don't recognize this. */
    @Test fun signInReviewBeforeDark() {
        val before = signIn("a", beforeThisDevice = true).copy(previouslyLinkedHere = true)
        show(dark = true) { SignInReviewDialog(before, onAnswer = {}, onClose = {}, linkHere = true) }
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/sign_in_review_before_dark.png")
    }

    /** With another sibling already linked, the earlier device must initiate linking. */
    @Test fun signInReviewBeforeLinkedLight() {
        val before = signIn("a", beforeThisDevice = true)
        show(dark = false) { SignInReviewDialog(before, onAnswer = {}, onClose = {}) }
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/sign_in_review_before_linked_light.png")
    }

    /** A sign-in another device rejected, which can only be dismissed here. */
    @Test fun signInReviewRejectedElsewhereLight() {
        val rejected = signIn("a").copy(state = UnrecognizedSignInStateFfi.REJECTED_ELSEWHERE)
        show(dark = false) { SignInReviewDialog(rejected, onAnswer = {}, onClose = {}) }
        composeRule
            .onNode(isDialog())
            .captureRoboImage("src/test/snapshots/sign_in_review_rejected_elsewhere_light.png")
    }

    /** An uncertain discard keeps the repair explanation and its action together on an otherwise healthy roster. */
    @Test fun repairNeedsConfirmation() {
        val health = LinkedDevicesHealth(repairNeedsConfirmation = true)
        show(dark = false) { LinkedDevicesContent(fixtureRosterState(), onBack = {}, health = health) }
        composeRule.onNodeWithTag(LINKED_DEVICES_REPAIR_TAG).performScrollTo()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/linked_devices_repair_needs_confirmation.png")
    }

    @Test fun repairDialogLight() {
        show(dark = false) { RepairDeviceLinkDialog(onRepair = {}, onDismiss = {}) }
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/linked_devices_repair_light.png")
    }

    /** A recent link approved on a different device, on a narrow phone at 200% font size. */
    @Test
    @Config(qualifiers = "en-rUS-w360dp-h720dp-mdpi", fontScale = 2f)
    fun pendingRemovalLargeFont() {
        val roster = fixtureRoster()
        val pending = fixtureDevice("tablet").copy(linkedBySlotIdHex = "laptop")
        val named = roster.copy(others = listOf(pending, fixtureDevice("laptop", label = "Laptop")))
        val advice = pendingDeviceRemovalAdvice(named, "tablet", FIXTURE_LINKED_AT + 900)
        composeRule.setThemedContent(ShotsLook(darkTheme = true, amoled = true)) {
            PendingDeviceRemovalDialog(advice, onDismiss = {})
        }
        val dialog = composeRule.onNode(isDialog())
        val dialogNode = dialog.fetchSemanticsNode()
        check(dialogNode.layoutInfo.density.fontScale == 2f) { "Dialog must use 200% font size" }
        dialog.captureRoboImage("src/test/snapshots/linked_device_pending_removal_large_font.png")
    }

    /**
     * Every standing notice at once: warning, stalled, overdue, both counts, a failed check and three sign-ins, one of
     * them marked Mine, don't link.
     */
    private fun everything(): LinkedDevicesHealth {
        val warning = CompromiseWarningItemFfi(CompromiseWarningReasonFfi.REJECTED_SIGN_IN, "slot", null, 1u)
        val notNow = signIn("b", beforeThisDevice = true).copy(state = UnrecognizedSignInStateFfi.NOT_NOW)
        val mine = signIn("c").copy(client = "Desktop bot", state = UnrecognizedSignInStateFfi.NOT_NOW)
        val list = SignInListState(listOf(signIn("a"), notNow, mine), loaded = true, checkFailed = true)
        return LinkedDevicesHealth(
            counts = LinkedDeviceChatCounts(closedToLinkedDevices = 3, holdingRemovedDevice = 1),
            keyPackageRefreshOverdue = true,
            stalled = true,
            review = SignInReviewState(list = list, warning = listOf(warning), startedFresh = true, mine = setOf("c")),
        )
    }

    /** Renders [content] in the light, dark or AMOLED theme, right to left at double font scale when [rtl]. */
    private fun show(
        dark: Boolean,
        amoled: Boolean = false,
        rtl: Boolean = false,
        content: @Composable () -> Unit,
    ) {
        composeRule.setContent {
            ShotsScaledTheme(
                darkTheme = dark,
                amoled = amoled,
                fontScale = if (rtl) 2f else 1f,
                layoutDirection = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                content = content,
            )
        }
    }
}
