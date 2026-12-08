package dev.ipf.whitenoise.android.ui.onboarding.setup

import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.OnboardingActionFfi
import dev.ipf.marmotkit.OnboardingRepairProposalFfi
import dev.ipf.marmotkit.OnboardingStatusFfi
import dev.ipf.marmotkit.OnboardingStepFfi
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import org.junit.Test
import org.robolectric.annotation.Config

/** Prototype checklist presentation uses only explicit local native snapshot fixtures. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class AccountSetupChecklistScreenshotTest : ShotsComposeTest() {
    @Test fun light() = capture("light")

    @Test fun dark() = capture("dark", dark = true)

    @Test fun amoled() = capture("amoled", dark = true, amoled = true)

    @Test
    @Config(qualifiers = "en-w1000dp-h780dp-mdpi")
    fun tablet() = capture("tablet")

    /** RTL double-size text keeps the primary action in the same scroll flow. */
    @Test fun rtlLargeText() = capture("rtl_200", rtl = true, scale = 2f)

    /** A short viewport keeps the focused decision and actions in one scroll flow. */
    @Test
    @Config(qualifiers = "en-w780dp-h360dp-mdpi")
    fun landscape() = capture("landscape", scale = 2f)

    /** A real native ready snapshot enables only the guarded Open Chats callback. */
    @Test fun ready() = capture("ready", state = AccountSetupState(snapshot = setupSnapshot(ready = true)))

    /** Every distinct native status remains visible, without converting skipped into completed. */
    @Test fun mixedNativeStatuses() {
        val snapshot = setupSnapshot(OnboardingStepFfi.RELAYS, listOf(OnboardingActionFfi.RETRY))
        snapshot.steps[0].status = OnboardingStatusFfi.PASSED
        snapshot.steps[1].status = OnboardingStatusFfi.SKIPPED
        snapshot.steps[2].status = OnboardingStatusFfi.RETRYABLE_FAILURE
        snapshot.steps[3].status = OnboardingStatusFfi.WAITING_FOR_SIGNER
        snapshot.steps[4].status = OnboardingStatusFfi.CHECKING
        capture("mixed_statuses", state = AccountSetupState(snapshot = snapshot))
    }

    /** No offered action can hide the retained approved-operation explanation on cold entry. */
    @Test fun noActionApprovedRepair() {
        val snapshot =
            setupSnapshot(OnboardingStepFfi.RELAYS, emptyList()).copy(
                proposal =
                    OnboardingRepairProposalFfi(
                        OnboardingStepFfi.RELAYS,
                        3uL,
                        "existing",
                        listOf("wss://read.example"),
                        listOf("wss://write.example"),
                        null,
                        null,
                        relayRepair = null,
                    ),
            )
        capture("no_action_approved", state = AccountSetupState(snapshot))
    }

    /** A saved cancellation remains visibly distinct even before the engine offers Retry or Cancel. */
    @Test fun noActionCancellation() {
        val snapshot = setupSnapshot(OnboardingStepFfi.INBOX_RELAYS, emptyList()).copy(cancellationPending = true)
        capture("no_action_cancellation", state = AccountSetupState(snapshot))
    }

    /** Theme owns font scale, including any composed windows; no source calls or clocks are simulated. */
    private fun capture(
        name: String,
        dark: Boolean = false,
        amoled: Boolean = false,
        rtl: Boolean = false,
        scale: Float = 1f,
        state: AccountSetupState = AccountSetupState(snapshot = setupSnapshot()),
    ) {
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = amoled, fontScale = scale, rtl = rtl) {
                AccountSetupContent(state, {}, { _, _, _ -> }, {}, {}, {}, {}, {}, {}, { "Quiet Otter" })
            }
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/account_setup_checklist_$name.png")
    }
}
