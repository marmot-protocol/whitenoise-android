package dev.ipf.whitenoise.android.ui.onboarding.setup

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import dev.ipf.marmotkit.OnboardingActionFfi
import dev.ipf.marmotkit.OnboardingCheckOutcomeFfi
import dev.ipf.marmotkit.OnboardingCheckPurposeFfi
import dev.ipf.marmotkit.OnboardingFindingContextFfi
import dev.ipf.marmotkit.OnboardingIssueFfi
import dev.ipf.marmotkit.OnboardingRelayCapabilityFfi
import dev.ipf.marmotkit.OnboardingRelayRemovalReasonFfi
import dev.ipf.marmotkit.OnboardingRelayRepairModeFfi
import dev.ipf.marmotkit.OnboardingRelayTagChangeFfi
import dev.ipf.marmotkit.OnboardingRelayTagDispositionFfi
import dev.ipf.marmotkit.OnboardingRelayTagRoleFfi
import dev.ipf.marmotkit.OnboardingStatusFfi
import dev.ipf.marmotkit.OnboardingStepFfi
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Verifies Stage 1 disclosure hiding, manual-review retirement deduplication, and cross-stage technical details. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h1000dp-mdpi")
class AccountSetupDisclosureTest {
    @get:Rule val composeRule = createComposeRule()

    /** Stage 1 Profile editor with zero findings keeps Details hidden. */
    @Test fun stageOneProfileEditorHidesDetailsWithNoFindings() {
        val snapshot =
            setupSnapshot(
                OnboardingStepFfi.PROFILE,
                listOf(OnboardingActionFfi.EDIT_PROFILE, OnboardingActionFfi.CONTINUE_WITHOUT),
            )
        show(
            AccountSetupState(
                snapshot = snapshot,
                editor = SetupEditor(snapshot.revision, OnboardingStepFfi.PROFILE, OnboardingActionFfi.EDIT_PROFILE),
            ),
        )
        composeRule.onNodeWithTag("setup-details").assertDoesNotExist()
    }

    /** A manual-review retired relay proposal does not repeat "This relay is retired" below its heading. */
    @Test fun manualReviewRetiredProposalDoesNotRepeatRetiredReason() {
        val retired = "wss://retired.example"
        val repair =
            relayRepairFixture().copy(
                mode = OnboardingRelayRepairModeFfi.MANUAL_REVIEW,
                changes =
                    listOf(
                        OnboardingRelayTagChangeFfi(
                            OnboardingRelayTagDispositionFfi.REMOVED,
                            0uL,
                            null,
                            listOf("r", retired),
                            retired,
                            OnboardingRelayTagRoleFfi.UNMARKED,
                            OnboardingRelayCapabilityFfi.NONE,
                            OnboardingRelayRemovalReasonFfi.RETIRED,
                        ),
                    ),
            )
        val snapshot =
            relayPreviewSnapshot().let { base ->
                base.copy(proposal = base.proposal?.copy(relayRepair = repair))
            }
        snapshot.steps.first { it.step == OnboardingStepFfi.RELAYS }.apply {
            actions = listOf(OnboardingActionFfi.EDIT_RELAYS, OnboardingActionFfi.RETRY)
            findings = listOf(setupFinding(OnboardingIssueFfi.RETIRED_RELAY, retired))
        }
        show(AccountSetupState(snapshot = snapshot))
        composeRule.onAllNodesWithText("This relay is retired").assertCountEquals(1)
        composeRule.onAllNodesWithText("This relay is retired.").assertCountEquals(0)
    }

    /** Technical details preserves check provenance from earlier passed stages, not only the active stage. */
    @Test fun previousStepDiagnosticEvidenceRemainsInspectableInTechnicalDetails() {
        val endpoint = "wss://warn.example/relay"
        val snapshot = setupSnapshot(OnboardingStepFfi.SINGLE_DEVICE, listOf(OnboardingActionFfi.CONTINUE_ANYWAY))
        snapshot.steps.first { it.step == OnboardingStepFfi.RELAYS }.apply {
            status = OnboardingStatusFfi.PASSED
            findings =
                listOf(
                    setupFinding(
                        OnboardingIssueFfi.UNREACHABLE,
                        endpoint,
                        context = OnboardingFindingContextFfi.RECORD_DISCOVERY,
                        purpose = OnboardingCheckPurposeFfi.RECORD_LOOKUP,
                        outcome = OnboardingCheckOutcomeFfi.FAILURE,
                    ),
                )
        }
        show(AccountSetupState(snapshot = snapshot))
        composeRule.onNodeWithTag("setup-details").performClick()
        composeRule.onNodeWithText(endpoint).assertDoesNotExist()
        composeRule.onNodeWithTag("setup.repair.technical").performScrollTo().performClick()
        composeRule.onNodeWithText(endpoint).performScrollTo().assertIsDisplayed()
        composeRule.onAllNodesWithText("Profile relays").assertCountEquals(2)
    }

    /** A stale profile proposal uses generic record-change wording rather than mentioning relay lists. */
    @Test fun staleProfileProposalUsesGenericRecordChangedCopy() {
        val snapshot = setupSnapshot(OnboardingStepFfi.PROFILE, listOf(OnboardingActionFfi.RETRY))
        snapshot.steps.first { it.step == OnboardingStepFfi.PROFILE }.findings =
            listOf(setupFinding(OnboardingIssueFfi.RECORD_CHANGED, endpoint = null))
        show(AccountSetupState(snapshot = snapshot))
        composeRule.onNodeWithTag("setup-details").performClick()
        composeRule.onNodeWithText("relay list", substring = true, ignoreCase = true).assertDoesNotExist()
        composeRule.onNodeWithText("another device", substring = true, ignoreCase = true).assertDoesNotExist()
        composeRule
            .onNodeWithText("This information changed. Review the latest version before continuing.")
            .assertExists()
    }

    private fun show(state: AccountSetupState) {
        composeRule.setContent {
            val viewState = remember { mutableStateOf(state) }
            WhiteNoiseTheme {
                AccountSetupContent(
                    viewState.value,
                    {},
                    { _, _, _ -> },
                    {},
                    {},
                    {},
                    {},
                    {},
                    {},
                    { "Quiet Otter" },
                    { viewState.value = viewState.value.copy(detailsExpanded = !viewState.value.detailsExpanded) },
                    { _, _, _, _ -> },
                )
            }
        }
    }
}
