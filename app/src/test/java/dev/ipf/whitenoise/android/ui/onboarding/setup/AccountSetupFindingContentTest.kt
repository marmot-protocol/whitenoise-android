package dev.ipf.whitenoise.android.ui.onboarding.setup

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.test.getUnclippedBoundsInRoot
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

    /**
     * Retained Inbox repair rows only attribute current-stage findings, while Technical details keeps multi-stage
     * diagnostic states separated by stage label.
     */
    @Test fun inboxRetainedRepairRowDoesNotAttributeProfileStageFinding() {
        show(AccountSetupState(snapshot = crossStageInboxRepairSnapshot("wss://shared.example")))
        composeRule.onNodeWithTag("setup-details").performScrollTo().performClick()
        val checksTop = composeRule.onNodeWithText("Setup checks").getUnclippedBoundsInRoot().top
        val paymentTop = composeRule.onNodeWithText("This relay requires payment.").getUnclippedBoundsInRoot().top
        org.junit.Assert.assertTrue(
            "Expected Profile-stage finding only below Setup checks ($checksTop), got $paymentTop",
            paymentTop > checksTop,
        )
        val checksNode = composeRule.onNodeWithText("Setup checks").fetchSemanticsNode()
        val checksTopPx = checksNode.positionInRoot.y
        val timedOutNodes = composeRule.onAllNodesWithText("This check timed out.").fetchSemanticsNodes()
        org.junit.Assert.assertTrue(timedOutNodes.any { it.positionInRoot.y < checksTopPx })
        composeRule.onNodeWithTag("setup.repair.technical").performScrollTo().performClick()
        composeRule
            .onNodeWithText("Declared relay · Directory query · Check failed")
            .performScrollTo()
            .assertExists()
        composeRule
            .onNodeWithText("Record discovery · Record lookup · Result unknown")
            .performScrollTo()
            .assertExists()
        composeRule.onAllNodesWithText("Profile relays").fetchSemanticsNodes().let { nodes ->
            org.junit.Assert.assertTrue(nodes.size >= 2)
        }
    }

    /** Builds an Inbox-stage repair snapshot where [shared] has distinct Profile-stage and Inbox-stage findings. */
    private fun crossStageInboxRepairSnapshot(shared: String): dev.ipf.marmotkit.OnboardingSnapshotFfi {
        val retired = "wss://retired.example"
        val base = relayPreviewSnapshot()
        val repair =
            base.proposal!!.relayRepair!!.copy(
                mode = OnboardingRelayRepairModeFfi.REMOVAL_ONLY,
                changes =
                    listOf(
                        OnboardingRelayTagChangeFfi(
                            OnboardingRelayTagDispositionFfi.REMOVED,
                            0uL,
                            null,
                            listOf("relay", retired),
                            retired,
                            OnboardingRelayTagRoleFfi.INBOX,
                            OnboardingRelayCapabilityFfi.READ_AND_WRITE,
                            OnboardingRelayRemovalReasonFfi.RETIRED,
                        ),
                        OnboardingRelayTagChangeFfi(
                            OnboardingRelayTagDispositionFfi.RETAINED,
                            1uL,
                            0uL,
                            listOf("relay", shared),
                            shared,
                            OnboardingRelayTagRoleFfi.INBOX,
                            OnboardingRelayCapabilityFfi.READ_AND_WRITE,
                            OnboardingRelayRemovalReasonFfi.NONE,
                        ),
                    ),
            )
        val snapshot =
            setupSnapshot(
                OnboardingStepFfi.INBOX_RELAYS,
                listOf(OnboardingActionFfi.APPROVE_REPAIR, OnboardingActionFfi.EDIT_RELAYS),
            ).copy(proposal = base.proposal!!.copy(step = OnboardingStepFfi.INBOX_RELAYS, relayRepair = repair))
        snapshot.steps.first { it.step == OnboardingStepFfi.RELAYS }.findings =
            listOf(
                setupFinding(
                    OnboardingIssueFfi.PAYMENT_REQUIRED,
                    shared,
                    context = OnboardingFindingContextFfi.DECLARED_ROUTE,
                    purpose = OnboardingCheckPurposeFfi.DIRECTORY_QUERY,
                    outcome = OnboardingCheckOutcomeFfi.FAILURE,
                ),
            )
        snapshot.steps.first { it.step == OnboardingStepFfi.INBOX_RELAYS }.findings =
            listOf(
                setupFinding(
                    OnboardingIssueFfi.TIMED_OUT,
                    shared,
                    context = OnboardingFindingContextFfi.RECORD_DISCOVERY,
                    purpose = OnboardingCheckPurposeFfi.RECORD_LOOKUP,
                    outcome = OnboardingCheckOutcomeFfi.UNKNOWN,
                ),
            )
        return snapshot
    }

    /**
     * Approval review and unchanged Details rows fall back to exact raw addresses when a bare address and its `wss://`
     * counterpart would otherwise collapse to the same display name.
     */
    @Test fun approvalReviewShowsRawAddressesWhenRelayNamesCollide() {
        val bare = "relay.example"
        val secure = "wss://relay.example"
        val base = relayPreviewSnapshot()
        val repair =
            base.proposal!!.relayRepair!!.copy(
                mode = OnboardingRelayRepairModeFfi.REMOVAL_ONLY,
                changes =
                    listOf(
                        OnboardingRelayTagChangeFfi(
                            OnboardingRelayTagDispositionFfi.REMOVED,
                            0uL,
                            null,
                            listOf("r", bare),
                            bare,
                            OnboardingRelayTagRoleFfi.UNMARKED,
                            OnboardingRelayCapabilityFfi.READ_AND_WRITE,
                            OnboardingRelayRemovalReasonFfi.RETIRED,
                        ),
                        OnboardingRelayTagChangeFfi(
                            OnboardingRelayTagDispositionFfi.RETAINED,
                            1uL,
                            0uL,
                            listOf("r", secure),
                            secure,
                            OnboardingRelayTagRoleFfi.UNMARKED,
                            OnboardingRelayCapabilityFfi.READ_AND_WRITE,
                            OnboardingRelayRemovalReasonFfi.NONE,
                        ),
                    ),
            )
        val snapshot =
            setupSnapshot(
                OnboardingStepFfi.RELAYS,
                listOf(OnboardingActionFfi.APPROVE_REPAIR, OnboardingActionFfi.EDIT_RELAYS),
            ).copy(proposal = base.proposal!!.copy(relayRepair = repair))
        show(AccountSetupState(snapshot = snapshot))
        composeRule.onNodeWithText(bare).assertExists()
        composeRule.onNodeWithTag("setup-details").performScrollTo().performClick()
        composeRule.onNodeWithText(secure).performScrollTo().assertExists()
    }

    /** Older proposals without typed relay repair keep colliding bare and `wss://` addresses distinct. */
    @Test fun olderProposalShowsRawAddressesWhenRelayNamesCollide() {
        val bare = "relay.example"
        val secure = "wss://relay.example"
        val proposal =
            relayPreviewSnapshot().proposal!!.copy(
                step = OnboardingStepFfi.RELAYS,
                profile = null,
                readRelays = listOf(bare, secure),
                writeRelays = listOf(secure),
                previousEventId = null,
                inconclusive = false,
                relayRepair = null,
            )
        val snapshot =
            setupSnapshot(
                OnboardingStepFfi.RELAYS,
                listOf(OnboardingActionFfi.APPROVE_REPAIR),
            ).copy(proposal = proposal)
        show(AccountSetupState(snapshot = snapshot))
        composeRule.onNodeWithText("$bare\n$secure").assertExists()
        composeRule.onNodeWithText(secure).assertExists()
    }

    /**
     * Multiple retired relays alongside another finding use the stage heading and keep the retirement reason on each
     * retired row.
     */
    @Test fun multipleRetiredRelaysKeepRetirementReasonBesideOtherFindings() {
        val snapshot =
            setupSnapshot(
                OnboardingStepFfi.RELAYS,
                listOf(OnboardingActionFfi.EDIT_RELAYS, OnboardingActionFfi.RETRY),
            )
        snapshot.steps.first { it.step == OnboardingStepFfi.RELAYS }.findings =
            listOf(
                setupFinding(OnboardingIssueFfi.RETIRED_RELAY, "wss://retired-a.example"),
                setupFinding(OnboardingIssueFfi.RETIRED_RELAY, "wss://retired-b.example"),
                setupFinding(OnboardingIssueFfi.RATE_LIMITED, "wss://busy.example"),
            )
        show(AccountSetupState(snapshot = snapshot))
        composeRule.onNodeWithText("Profile relays").assertExists()
        composeRule.onAllNodesWithText("This relay is retired.").fetchSemanticsNodes().let { nodes ->
            org.junit.Assert.assertEquals(2, nodes.size)
        }
        composeRule.onNodeWithText("Too many requests. Try again shortly.").assertExists()
    }

    /** Profile validation failures in Details label the check as profile validation rather than relay-list checking. */
    @Test fun profileMalformedMetadataUsesProfileCheckLabel() {
        val snapshot = setupSnapshot(OnboardingStepFfi.PROFILE, listOf(OnboardingActionFfi.EDIT_PROFILE))
        snapshot.steps.first { it.step == OnboardingStepFfi.PROFILE }.findings =
            listOf(
                setupFinding(
                    OnboardingIssueFfi.MALFORMED,
                    endpoint = null,
                    context = OnboardingFindingContextFfi.PUBLISHED_DECLARATION,
                    purpose = OnboardingCheckPurposeFfi.DECLARATION_VALIDATION,
                    outcome = OnboardingCheckOutcomeFfi.FAILURE,
                ),
            )
        show(AccountSetupState(snapshot = snapshot))
        composeRule.onNodeWithTag("setup-details").performScrollTo().performClick()
        composeRule.onNodeWithText("Checking your published profile: failed").performScrollTo().assertExists()
        composeRule.onNodeWithText("Checking your published relay list: failed").assertDoesNotExist()
    }

    /** Messaging-key publication refusals label the operation as messaging-key publication, not relay changes. */
    @Test fun messagingKeyPublicationRefusalUsesMessagingKeysLabel() {
        val snapshot = setupSnapshot(OnboardingStepFfi.KEY_PACKAGE, listOf(OnboardingActionFfi.RETRY))
        snapshot.steps.first { it.step == OnboardingStepFfi.KEY_PACKAGE }.findings =
            listOf(
                setupFinding(
                    OnboardingIssueFfi.PUBLICATION_FAILED,
                    "wss://refusing.example",
                    context = OnboardingFindingContextFfi.REPAIR_PUBLICATION,
                    purpose = OnboardingCheckPurposeFfi.EVENT_PUBLICATION,
                    outcome = OnboardingCheckOutcomeFfi.FAILURE,
                ),
            )
        show(AccountSetupState(snapshot = snapshot))
        composeRule.onNodeWithText("Publishing messaging keys: failed").assertExists()
        composeRule.onNodeWithText("Publishing relay changes: failed").assertDoesNotExist()
    }

    /** Mixed checkpoints keep colliding bare and `wss://` endpoints distinct on decision and direct-removal rows. */
    @Test fun mixedCheckpointDistinguishesCollidingBareAndSecureRelayAddresses() {
        val bare = "relay.example"
        val secure = "wss://relay.example"
        val snapshot =
            setupSnapshot(
                OnboardingStepFfi.RELAYS,
                listOf(OnboardingActionFfi.EDIT_RELAYS, OnboardingActionFfi.RETRY),
            )
        snapshot.steps.first { it.step == OnboardingStepFfi.RELAYS }.findings =
            listOf(
                setupFinding(
                    OnboardingIssueFfi.RETIRED_RELAY,
                    bare,
                    actions = listOf(OnboardingActionFfi.EDIT_RELAYS),
                ),
                setupFinding(OnboardingIssueFfi.TIMED_OUT, secure),
            )
        show(AccountSetupState(snapshot = snapshot))
        composeRule.onNodeWithText(bare).assertExists()
        composeRule.onNodeWithText(secure).assertExists()
    }

    /** Retry-first timeout summaries keep distinct paths on the same host separate instead of collapsing them. */
    @Test fun retryTimeoutKeepsDistinctPathsOnSameHostSeparate() {
        val snapshot =
            setupSnapshot(OnboardingStepFfi.RELAYS, listOf(OnboardingActionFfi.RETRY, OnboardingActionFfi.EDIT_RELAYS))
        snapshot.steps.first { it.step == OnboardingStepFfi.RELAYS }.apply {
            status = dev.ipf.marmotkit.OnboardingStatusFfi.RETRYABLE_FAILURE
            findings =
                listOf(
                    setupFinding(OnboardingIssueFfi.TIMED_OUT, "wss://relay.example/inbox"),
                    setupFinding(OnboardingIssueFfi.TIMED_OUT, "wss://relay.example/backup"),
                )
        }
        show(AccountSetupState(snapshot = snapshot))
        composeRule.onNodeWithText("relay.example/inbox").assertExists()
        composeRule.onNodeWithText("relay.example/backup").assertExists()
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
