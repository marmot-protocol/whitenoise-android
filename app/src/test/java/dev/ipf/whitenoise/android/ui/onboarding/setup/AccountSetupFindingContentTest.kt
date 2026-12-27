package dev.ipf.whitenoise.android.ui.onboarding.setup

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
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

/** Native finding provenance remains visible on production decision surfaces without opening Details. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class AccountSetupFindingContentTest {
    @get:Rule val composeRule = createComposeRule()

    /** A native rate-limit finding identifies the affected relay and explains when to retry. */
    @Test fun rateLimitedRelayShowsItsFinding() {
        val snapshot = setupSnapshot(OnboardingStepFfi.RELAYS, listOf(OnboardingActionFfi.RETRY))
        snapshot.steps.first { it.step == OnboardingStepFfi.RELAYS }.findings =
            listOf(setupFinding(OnboardingIssueFfi.RATE_LIMITED, "wss://rate-limited.example"))
        show(AccountSetupState(snapshot = snapshot))
        composeRule.onNodeWithText("rate-limited.example").assertExists()
        composeRule.onNodeWithText("Too many requests. Try again shortly.").assertExists()
    }

    /** The inline Remove shortcut cannot suppress the provenance of the finding that offered it. */
    @Test fun directRemovalRetainsNativeFindingEvidence() {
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
        composeRule.onNodeWithText("Checking your published relay list: result unconfirmed").assertExists()
        composeRule.onNodeWithText("Checking relay: result unconfirmed").assertExists()
    }

    /** The proposal's endpoint row keeps its check purpose before the user approves any publication. */
    @Test fun relayRepairRetainsNativeFindingEvidence() {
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
        composeRule.onNodeWithText("Checking for newer relay changes: result unconfirmed").assertExists()
    }

    /** Stage 1 keeps Details visible when alternative actions exist even if findings are empty. */
    @Test fun stageOneProfileKeepsDetailsWhenAlternativeActionsExist() {
        val snapshot =
            setupSnapshot(
                OnboardingStepFfi.PROFILE,
                listOf(
                    OnboardingActionFfi.EDIT_PROFILE,
                    OnboardingActionFfi.CONTINUE_WITHOUT,
                    OnboardingActionFfi.RETRY,
                ),
            )
        show(AccountSetupState(snapshot = snapshot))
        composeRule.onNodeWithTag("setup-details").assertExists()
    }

    /** Approval lists keep ws://, wss://, and trailing-slash variants of one host visibly distinct. */
    @Test fun relayRepairApprovalKeepsSchemeAndTrailingSlashDistinct() {
        val snapshot = relayPreviewSnapshot()
        val repair = snapshot.proposal!!.relayRepair!!
        val variants =
            listOf(
                "ws://relay.example",
                "wss://relay.example",
                "wss://relay.example/path",
                "wss://relay.example/path/",
            )
        val role = repair.beforeTags.single().role
        repair.mode = OnboardingRelayRepairModeFfi.REMOVAL_ONLY
        repair.beforeTags =
            variants.map { dev.ipf.marmotkit.OnboardingRelayTagFfi(listOf("r", it), it, role) }
        repair.afterTags = emptyList()
        repair.changes =
            variants.mapIndexed { index, endpoint ->
                OnboardingRelayTagChangeFfi(
                    OnboardingRelayTagDispositionFfi.REMOVED,
                    index.toULong(),
                    null,
                    listOf("r", endpoint),
                    endpoint,
                    role,
                    OnboardingRelayCapabilityFfi.READ_AND_WRITE,
                    OnboardingRelayRemovalReasonFfi.NONE,
                )
            }
        show(AccountSetupState(snapshot = snapshot))
        composeRule.onNodeWithText("ws://relay.example").assertExists()
        composeRule.onNodeWithText("relay.example").assertExists()
        composeRule.onNodeWithText("relay.example/path").assertExists()
        composeRule.onNodeWithText("relay.example/path/").assertExists()
    }

    /** Device-discovery record lookups describe an account lookup rather than claiming a relay-list lookup. */
    @Test fun deviceDiscoveryLookupUsesAccountLabelInsteadOfRelayListLabel() {
        val snapshot = passedWithWarningsSnapshot()
        show(AccountSetupState(snapshot = snapshot))
        composeRule.onNodeWithText("Looking up your account: failed").assertExists()
        composeRule.onNodeWithText("Looking up your relay list: failed").assertDoesNotExist()
    }

    /** Retry-first timeout keeps default plain English, shows full URL in Details, and raw state in Technical. */
    @Test fun retryTimeoutDetailsShowFullEndpointAndTechnicalCheckState() {
        val endpoint = "wss://relay_edge.example:7443/inbox"
        val snapshot =
            setupSnapshot(OnboardingStepFfi.RELAYS, listOf(OnboardingActionFfi.RETRY, OnboardingActionFfi.EDIT_RELAYS))
        snapshot.steps.first { it.step == OnboardingStepFfi.RELAYS }.apply {
            status = dev.ipf.marmotkit.OnboardingStatusFfi.RETRYABLE_FAILURE
            findings =
                listOf(
                    setupFinding(
                        OnboardingIssueFfi.TIMED_OUT,
                        endpoint,
                        context = OnboardingFindingContextFfi.RECORD_DISCOVERY,
                        purpose = OnboardingCheckPurposeFfi.RECORD_LOOKUP,
                    ),
                )
        }
        show(AccountSetupState(snapshot = snapshot))
        composeRule.onNodeWithText(endpoint).assertDoesNotExist()
        composeRule.onNodeWithText("Record discovery · Record lookup · Result unknown").assertDoesNotExist()
        composeRule.onNodeWithTag("setup-details").performClick()
        composeRule.onNodeWithText(endpoint).performScrollTo().assertExists()
        composeRule.onNodeWithText("Record discovery · Record lookup · Result unknown").assertDoesNotExist()
        composeRule.onNodeWithTag("setup.repair.technical").performScrollTo().performClick()
        composeRule
            .onNodeWithText("Record discovery · Record lookup · Result unknown")
            .performScrollTo()
            .assertExists()
        composeRule.onAllNodesWithText(endpoint).fetchSemanticsNodes().let { nodes ->
            org.junit.Assert.assertTrue(nodes.size >= 2)
        }
    }

    /** Mounts the production screen without expanding details or submitting any native action. */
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
