package dev.ipf.whitenoise.android.ui.onboarding.setup

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import dev.ipf.marmotkit.OnboardingActionFfi
import dev.ipf.marmotkit.OnboardingCheckPurposeFfi
import dev.ipf.marmotkit.OnboardingFindingContextFfi
import dev.ipf.marmotkit.OnboardingIssueFfi
import dev.ipf.marmotkit.OnboardingRelayCapabilityFfi
import dev.ipf.marmotkit.OnboardingRelayRemovalReasonFfi
import dev.ipf.marmotkit.OnboardingRelayRepairModeFfi
import dev.ipf.marmotkit.OnboardingRelayTagChangeFfi
import dev.ipf.marmotkit.OnboardingRelayTagDispositionFfi
import dev.ipf.marmotkit.OnboardingStepFfi
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Primary decision screens show plain-English relay findings and keep raw check provenance in Technical details. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class AccountSetupFindingContentTest {
    @get:Rule val composeRule = createComposeRule()

    /** A native rate-limit finding identifies the affected relay without wss:// and explains when to retry. */
    @Test fun rateLimitedRelayShowsItsFinding() {
        val snapshot = setupSnapshot(OnboardingStepFfi.RELAYS, listOf(OnboardingActionFfi.RETRY))
        snapshot.steps.first { it.step == OnboardingStepFfi.RELAYS }.findings =
            listOf(setupFinding(OnboardingIssueFfi.RATE_LIMITED, "wss://rate-limited.example"))
        show(AccountSetupState(snapshot = snapshot))
        composeRule.onNodeWithText("rate-limited.example").assertExists()
        composeRule.onNodeWithText("Too many requests. Try again shortly.").assertExists()
    }

    /** Primary direct removal hides raw state-machine triples until Details and Technical details are expanded. */
    @Test fun directRemovalKeepsNativeFindingEvidenceInTechnicalDetails() {
        val snapshot = setupSnapshot(OnboardingStepFfi.RELAYS, listOf(OnboardingActionFfi.EDIT_RELAYS))
        snapshot.steps.first { it.step == OnboardingStepFfi.RELAYS }.findings =
            listOf(
                setupFinding(
                    OnboardingIssueFfi.RETIRED_RELAY,
                    "wss://retired.example",
                    actions = listOf(OnboardingActionFfi.EDIT_RELAYS),
                    context = OnboardingFindingContextFfi.PUBLISHED_DECLARATION,
                    purpose = OnboardingCheckPurposeFfi.DECLARATION_VALIDATION,
                ),
                setupFinding(
                    OnboardingIssueFfi.RETIRED_RELAY,
                    "wss://retired.example",
                    context = OnboardingFindingContextFfi.DECLARED_ROUTE,
                    purpose = OnboardingCheckPurposeFfi.DIRECTORY_QUERY,
                ),
            )
        show(AccountSetupState(snapshot = snapshot))
        composeRule.onNodeWithTag("setup-remove-relay").assertExists()
        composeRule.onNodeWithText("retired.example").assertExists()
        composeRule
            .onNodeWithText("Published declaration · Declaration validation · Result unknown")
            .assertDoesNotExist()
        composeRule.onNodeWithTag("setup-details").performScrollTo().performClick()
        composeRule
            .onNodeWithText("Published declaration · Declaration validation · Result unknown")
            .assertDoesNotExist()
        composeRule.onNodeWithTag("setup.repair.technical").performScrollTo().performClick()
        composeRule
            .onNodeWithText("Published declaration · Declaration validation · Result unknown")
            .performScrollTo()
            .assertExists()
        composeRule
            .onNodeWithText("Declared relay · Directory query · Result unknown")
            .performScrollTo()
            .assertExists()
    }

    /** Proposal review keeps check-provenance triples inside Technical details rather than on the primary row. */
    @Test fun relayRepairKeepsNativeFindingEvidenceInTechnicalDetails() {
        val snapshot = relayPreviewSnapshot()
        val repair = snapshot.proposal!!.relayRepair!!
        val tag = repair.beforeTags.single()
        val endpoint = tag.endpoint
        repair.mode = OnboardingRelayRepairModeFfi.REMOVAL_ONLY
        repair.afterTags = emptyList()
        repair.changes =
            listOf(
                OnboardingRelayTagChangeFfi(
                    OnboardingRelayTagDispositionFfi.REMOVED,
                    0uL,
                    null,
                    tag.fields,
                    endpoint,
                    tag.role,
                    OnboardingRelayCapabilityFfi.READ_AND_WRITE,
                    OnboardingRelayRemovalReasonFfi.NONE,
                ),
            )
        snapshot.steps.first { it.step == OnboardingStepFfi.RELAYS }.findings =
            listOf(
                setupFinding(
                    OnboardingIssueFfi.TIMED_OUT,
                    endpoint,
                    context = OnboardingFindingContextFfi.REPAIR_APPROVAL,
                    purpose = OnboardingCheckPurposeFfi.SOURCE_FRESHNESS,
                ),
            )
        show(AccountSetupState(snapshot = snapshot))
        composeRule.onNodeWithText("Repair approval · Source freshness · Result unknown").assertDoesNotExist()
        composeRule.onNodeWithTag("setup-details").performScrollTo().performClick()
        composeRule.onNodeWithTag("setup.repair.technical").performScrollTo().performClick()
        composeRule
            .onNodeWithText("Repair approval · Source freshness · Result unknown")
            .performScrollTo()
            .assertExists()
    }

    /** Mounts the production screen with a live Details toggle and inert native callbacks. */
    private fun show(state: AccountSetupState) {
        composeRule.setUiOtherContent {
            val viewState = remember { mutableStateOf(state) }
            AccountSetupContent(
                state = viewState.value,
                onAction = {},
                onEdit = { _, _, _ -> },
                onEditorChange = {},
                onSaveEditor = {},
                onDismissEditor = {},
                onReconnect = {},
                onOpenChats = {},
                onLater = {},
                randomName = { "Quiet Otter" },
                onToggleDetails = {
                    viewState.value = viewState.value.copy(detailsExpanded = !viewState.value.detailsExpanded)
                },
            )
        }
    }
}
