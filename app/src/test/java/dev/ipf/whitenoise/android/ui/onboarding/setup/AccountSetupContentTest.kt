package dev.ipf.whitenoise.android.ui.onboarding.setup

import android.content.Context
import android.content.res.Configuration
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.OnboardingActionFfi
import dev.ipf.marmotkit.OnboardingIssueFfi
import dev.ipf.marmotkit.OnboardingRepairProposalFfi
import dev.ipf.marmotkit.OnboardingSnapshotFfi
import dev.ipf.marmotkit.OnboardingStatusFfi
import dev.ipf.marmotkit.OnboardingStepFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

/** Drives every visible decision through its real callback, including scrolling to offscreen actions. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class AccountSetupContentTest {
    @get:Rule val composeRule = createComposeRule()
    private val actions = mutableListOf<SetupRequest>()
    private val edits = mutableListOf<OnboardingActionFfi>()
    private val removals = mutableListOf<Triple<ULong, String?, String>>()
    private var later = 0
    private var opened = 0
    private var reconnected = 0
    private var details = 0

    /** A French device/profile flow cannot inherit the old vague button translations. */
    @Test fun changedConsentAndSkipLabelsUseNewLocalizedResourceKeys() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val configuration = Configuration(context.resources.configuration).apply { setLocale(Locale.FRENCH) }
        val french = context.createConfigurationContext(configuration)
        val device = french.getString(setupActionTitle(OnboardingActionFfi.CONTINUE_ANYWAY))
        val skip = french.getString(setupActionTitle(OnboardingActionFfi.CONTINUE_WITHOUT))
        assertFalse(device.contains("Utiliser cet appareil"))
        assertFalse(skip.contains("Pas maintenant"))
        assertFalse(
            french
                .getString(R.string.setup_device_separate_chats_if_other_app)
                .contains("White Noise fonctionne sur un seul appareil"),
        )
    }

    /** The one Details control reveals native diagnostics, keeping raw Technical details collapsed until opened. */
    @Test fun nativeReviewUsesOneDetailsDisclosure() {
        show(AccountSetupState(snapshot = relayPreviewSnapshot()))
        composeRule.onNodeWithTag("setup-action-APPROVE_REPAIR").assertIsDisplayed()
        composeRule.onNodeWithText("Technical details").assertDoesNotExist()
        composeRule.onNodeWithTag("setup.repair.technical").assertDoesNotExist()
        composeRule.onNodeWithTag("setup-details").performScrollTo().performClick()
        composeRule.onNodeWithTag("setup.repair.technical").performScrollTo().assertExists()
        composeRule.onNodeWithText("Current declaration").assertDoesNotExist()
        composeRule.onNodeWithTag("setup.repair.technical").performScrollTo().performClick()
        composeRule.onNodeWithText("Current declaration").performScrollTo().assertExists()
        composeRule.onNodeWithText("Setup checks").performScrollTo().assertExists()
        composeRule.onNodeWithTag("setup-action-APPROVE_REPAIR").assertExists()
    }

    /** The two useful relay choices stay visible while Retry remains available in Details. */
    @Test fun relayChoicesDoNotRequireExpandedDetails() {
        show(AccountSetupState(snapshot = relayDecision()))
        composeRule.onNodeWithTag("setup-action-RETRY").assertDoesNotExist()
        composeRule.onNodeWithText("Review suggested changes").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("Edit relays").scrollToIfScrollable().performClick()
        assertEquals(OnboardingActionFfi.USE_RECOMMENDED_RELAYS, actions.single().action)
        assertEquals(listOf(OnboardingActionFfi.EDIT_RELAYS), edits)
        composeRule.onNodeWithTag("setup-reset-relays").assertDoesNotExist()
    }

    /** A manual-review preview does not masquerade as signed work or offer an approval. */
    @Test fun manualReviewHasNoPublishActionOrPendingPublicationClaim() {
        val snapshot = relayPreviewSnapshot()
        snapshot.proposal!!.relayRepair!!.mode = dev.ipf.marmotkit.OnboardingRelayRepairModeFfi.MANUAL_REVIEW
        snapshot.steps.first { it.step == OnboardingStepFfi.RELAYS }.actions =
            listOf(OnboardingActionFfi.EDIT_RELAYS, OnboardingActionFfi.CANCEL_REPAIR)
        show(AccountSetupState(snapshot = snapshot))
        composeRule.onNodeWithTag("setup-action-APPROVE_REPAIR").assertDoesNotExist()
        composeRule.onNodeWithText("Review this relay list before making changes.", substring = true).assertExists()
    }

    /** The dice edits only the profile draft; native publication still requires Save and approval. */
    @Test fun profileEditorDiceStagesSuggestedName() {
        show(
            AccountSetupState(
                snapshot = setupSnapshot(),
                editor =
                    SetupEditor(
                        3uL,
                        OnboardingStepFfi.PROFILE,
                        OnboardingActionFfi.EDIT_PROFILE,
                        displayName = "Alice",
                    ),
            ),
        )
        composeRule.onNodeWithContentDescription("Suggest name").assertExists()
        composeRule.onNodeWithTag("setup.profile.suggest_name").performClick()
        composeRule.onNode(hasSetTextAction() and hasText("Quiet Otter")).assertExists()
        assertTrue(actions.isEmpty())
    }

    /** Missing profile metadata offers working edit and skip choices and hides Details when there are no findings. */
    @Test fun missingProfileOffersEditAndSkip() {
        show(AccountSetupState(snapshot = setupSnapshot()))
        composeRule.onNodeWithText("Add a profile").assertIsDisplayed()
        composeRule.onNodeWithTag("setup-action-EDIT_PROFILE").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("setup-action-CONTINUE_WITHOUT").assertIsDisplayed().performClick()
        assertEquals(listOf(OnboardingActionFfi.EDIT_PROFILE), edits)
        val skip = SetupRequest(3uL, OnboardingStepFfi.PROFILE, OnboardingActionFfi.CONTINUE_WITHOUT)
        assertEquals(listOf(skip), actions)
        composeRule.onNodeWithText("Optional. You can add a profile later.", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("Follow list").assertDoesNotExist()
        composeRule.onNodeWithTag("setup-details").assertDoesNotExist()
    }

    /** Stage 1 reveals the Details toggle whenever the profile step has native findings to inspect. */
    @Test fun stageOneProfileShowsDetailsWhenFindingsExist() {
        val snapshot = setupSnapshot()
        snapshot.steps.first { it.step == OnboardingStepFfi.PROFILE }.findings =
            listOf(setupFinding(OnboardingIssueFfi.MISSING, null))
        show(AccountSetupState(snapshot = snapshot))
        composeRule.onNodeWithTag("setup-details").assertIsDisplayed()
    }

    /** A retired relay heading names the relay once without repeating "This relay is retired." underneath. */
    @Test fun retiredRelayDoesNotRepeatRetiredHeadingInBody() {
        val snapshot = relayDecision()
        snapshot.steps.first { it.step == OnboardingStepFfi.RELAYS }.findings =
            listOf(setupFinding(OnboardingIssueFfi.RETIRED_RELAY, "wss://retired.example"))
        show(AccountSetupState(snapshot = snapshot))
        composeRule.onNodeWithText("This relay is retired").assertIsDisplayed()
        composeRule.onNodeWithText("retired.example").assertIsDisplayed()
        composeRule.onNodeWithText("This relay is retired.").assertDoesNotExist()
    }

    /** Setup checks label uses display name when available and falls back to a shortened npub instead of raw hex. */
    @Test fun accountLabelUsesDisplayNameOrShortenedNpub() {
        val unnamed = AccountSetupState(snapshot = setupSnapshot())
        assertTrue(unnamed.accountLabel, unnamed.accountLabel.startsWith("npub1"))
        assertFalse(unnamed.accountLabel, unnamed.accountLabel.startsWith("ababab"))
        val named = AccountSetupState(snapshot = setupSnapshot(), accountDisplayName = "Alice")
        assertEquals("Alice", named.accountLabel)
    }

    /** Visible actions preserve their decision revision and recovery epoch and invoke the matching callback. */
    @Test fun everyOfferedActionHasAWorkingCallbackAndUsesRenderedRevision() {
        val snapshot = setupSnapshot(actions = OnboardingActionFfi.entries).copy(recoveryEpoch = "reviewed-epoch")
        snapshot.proposal =
            OnboardingRepairProposalFfi(
                OnboardingStepFfi.PROFILE,
                3uL,
                null,
                emptyList(),
                emptyList(),
                null,
                null,
                relayRepair = null,
            )
        show(AccountSetupState(snapshot = snapshot, detailsExpanded = true))
        OnboardingActionFfi.entries.filter { it != OnboardingActionFfi.EDIT_FOLLOWS }.forEach { action ->
            composeRule
                .onNodeWithTag("setup-action-${action.name}")
                .scrollToIfScrollable()
                .assertIsEnabled()
                .performClick()
        }
        assertEquals(setupEditorActions, edits.toSet())
        assertEquals(
            OnboardingActionFfi.entries.toSet() - setupEditorActions - OnboardingActionFfi.EDIT_FOLLOWS,
            actions.map { it.action }.toSet(),
        )
        assertTrue(actions.all { it.revision == 3uL })
        assertTrue(actions.all { it.recoveryEpoch == "reviewed-epoch" })
    }

    /** A mutable native record cannot change the epoch paired with an already rendered decision revision. */
    @Test fun deviceCallbackKeepsTheRenderedEpochWhenTheRecordChanges() {
        val snapshot =
            setupSnapshot(OnboardingStepFfi.SINGLE_DEVICE, listOf(OnboardingActionFfi.CONTINUE_ANYWAY))
                .copy(recoveryEpoch = "displayed-epoch")
        show(AccountSetupState(snapshot = snapshot))
        composeRule.runOnIdle { snapshot.recoveryEpoch = "later-epoch" }
        composeRule.onNodeWithTag("setup-action-CONTINUE_ANYWAY").performClick()
        assertEquals("displayed-epoch", actions.single().recoveryEpoch)
        assertEquals(3uL, actions.single().revision)
    }

    /** A saved repair for another step must not hide profile help or imply publication at this step. */
    @Test fun unrelatedProposalDoesNotChangeTheCurrentDecision() {
        val snapshot = setupSnapshot()
        snapshot.proposal =
            OnboardingRepairProposalFfi(
                OnboardingStepFfi.RELAYS,
                7uL,
                null,
                listOf("wss://unrelated.example"),
                emptyList(),
                null,
                null,
                relayRepair = null,
            )
        show(AccountSetupState(snapshot = snapshot))
        composeRule.onNodeWithText("Optional. You can add a profile later.", substring = true).assertExists()
        composeRule.onNodeWithText("Review before publishing").assertDoesNotExist()
        composeRule.onNodeWithText("wss://unrelated.example").assertDoesNotExist()
        composeRule.onNodeWithText("Your approval is saved.", substring = true).assertDoesNotExist()
    }

    /** A malformed cross-step approval cannot publish a repair that this screen has not shown. */
    @Test fun approvalRequiresAProposalForTheDisplayedStep() {
        val snapshot = setupSnapshot(actions = listOf(OnboardingActionFfi.APPROVE_REPAIR))
        snapshot.proposal =
            OnboardingRepairProposalFfi(
                OnboardingStepFfi.RELAYS,
                7uL,
                null,
                emptyList(),
                emptyList(),
                null,
                null,
                relayRepair = null,
            )
        show(AccountSetupState(snapshot = snapshot))
        composeRule.onNodeWithTag("setup-action-APPROVE_REPAIR").assertIsNotEnabled()
        assertTrue(actions.isEmpty())
    }

    /** Inbox publication is labeled distinctly from NIP-65 read/write capabilities. */
    @Test fun inboxEditorUsesTheInboxLabel() {
        show(
            AccountSetupState(
                snapshot = setupSnapshot(OnboardingStepFfi.INBOX_RELAYS),
                editor =
                    SetupEditor(3uL, OnboardingStepFfi.INBOX_RELAYS, OnboardingActionFfi.EDIT_RELAYS)
                        .withRelayDeclaration(relayRepairFixture().copy(beforeTags = emptyList())),
            ),
        )
        composeRule.onNodeWithTag("setup.relay.edit_addresses").performClick()
        composeRule.onNode(hasSetTextAction() and hasText("Inbox relays")).assertExists()
        composeRule.onNodeWithText("Read relays").assertDoesNotExist()
        composeRule.onNodeWithText("Write relays").assertDoesNotExist()
        composeRule.onNodeWithTag("setup-editor-save").assertIsNotEnabled()
        composeRule.onNodeWithText("full replacement list", substring = true).assertDoesNotExist()
    }

    /** Lookup relay overrides retain their own label even while diagnosing an inbox step. */
    @Test fun inboxDiscoveryEditorKeepsTheDiscoveryLabel() {
        show(
            AccountSetupState(
                snapshot = setupSnapshot(OnboardingStepFfi.INBOX_RELAYS),
                editor = SetupEditor(3uL, OnboardingStepFfi.INBOX_RELAYS, OnboardingActionFfi.EDIT_DISCOVERY_RELAYS),
            ),
        )
        composeRule.onNodeWithText("Discovery relays").assertExists()
        composeRule.onNodeWithText("Read relays").assertDoesNotExist()
    }

    /** Follows have no confirmation screen while the controller advances the optional check. */
    @Test fun followsAdvanceWithoutAConfirmationOrReplacementEditor() {
        show(
            AccountSetupState(
                snapshot =
                    setupSnapshot(
                        OnboardingStepFfi.FOLLOWS,
                        listOf(
                            OnboardingActionFfi.EDIT_FOLLOWS,
                            OnboardingActionFfi.RETRY,
                            OnboardingActionFfi.CONTINUE_WITHOUT,
                        ),
                    ),
            ),
        )
        composeRule.onNodeWithTag("setup-action-EDIT_FOLLOWS").assertDoesNotExist()
        composeRule.onNodeWithTag("setup-action-CONTINUE_WITHOUT").assertDoesNotExist()
        composeRule.onNodeWithText("Connecting your account…").assertIsDisplayed()
        assertTrue(actions.isEmpty())
    }

    /** Prevents duplicate decisions while keeping the non-destructive exit available during work. */
    @Test fun busyDecisionsCannotBeTappedButLaterRemainsReachable() {
        show(AccountSetupState(snapshot = setupSnapshot(), busy = true))
        composeRule.onNodeWithTag("setup-action-CONTINUE_WITHOUT").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Back").performClick()
        assertEquals(1, later)
        assertTrue(actions.isEmpty())
    }

    /** Ensures an inconclusive relay lookup never silently offers replacement defaults. */
    @Test fun incompleteDiscoveryOffersRetryWithoutDefaultReplacement() {
        show(
            AccountSetupState(
                snapshot =
                    setupSnapshot(
                        OnboardingStepFfi.RELAYS,
                        listOf(OnboardingActionFfi.RETRY, OnboardingActionFfi.EDIT_DISCOVERY_RELAYS),
                    ),
            ),
        )
        composeRule.onNodeWithTag("setup-action-USE_RECOMMENDED_RELAYS").assertDoesNotExist()
        composeRule.onNodeWithTag("setup-action-RETRY").scrollToIfScrollable().performClick()
        assertEquals(OnboardingActionFfi.RETRY, actions.single().action)
    }

    /** Reviews endpoints and approves the proposal revision rather than the surrounding snapshot revision. */
    @Test fun proposalApprovalUsesRevision() {
        val snapshot =
            setupSnapshot(
                OnboardingStepFfi.RELAYS,
                listOf(OnboardingActionFfi.APPROVE_REPAIR, OnboardingActionFfi.CANCEL_REPAIR),
                revision = 5uL,
            )
        snapshot.proposal =
            OnboardingRepairProposalFfi(
                OnboardingStepFfi.RELAYS,
                3uL,
                "previous",
                listOf("wss://read.example"),
                listOf("wss://write.example"),
                null,
                null,
                relayRepair = null,
            )
        show(AccountSetupState(snapshot = snapshot))
        composeRule.onNodeWithText("read.example").performScrollTo().assertExists()
        composeRule.onNodeWithText("write.example").performScrollTo().assertExists()
        assertTrue(actions.isEmpty())
        composeRule.onNodeWithTag("setup-action-APPROVE_REPAIR").scrollToIfScrollable().performClick()
        assertEquals(3uL, actions.single().revision)
    }

    /** Exercises signer reconnection independently from the completion route. */
    @Test fun signerReconnectAndReadyAfterStreamEndBothHaveWorkingRoutes() {
        show(
            AccountSetupState(
                snapshot = setupSnapshot(OnboardingStepFfi.KEY_PACKAGE, listOf(OnboardingActionFfi.RECONNECT_SIGNER)),
                disconnected = true,
            ),
        )
        composeRule.onNodeWithTag("setup-action-RECONNECT_SIGNER").scrollToIfScrollable().performClick()
        assertEquals(OnboardingActionFfi.RECONNECT_SIGNER, actions.single().action)
        composeRule.onNodeWithText("Resume checks").scrollToIfScrollable().performClick()
        assertEquals(1, reconnected)
    }

    /** Keeps a certified account actionable after its native update stream ends. */
    @Test fun readyAfterStreamEndStillEnablesOpenChats() {
        show(AccountSetupState(snapshot = setupSnapshot(ready = true), disconnected = true))
        composeRule.onNodeWithText("Setup stopped.", substring = true).assertDoesNotExist()
        composeRule
            .onNodeWithTag("setup-open-chats")
            .scrollToIfScrollable()
            .assertIsEnabled()
            .performClick()
        assertEquals(1, opened)
    }

    /** Explains saved-publication recovery without pretending an approved repair can be discarded. */
    @Test fun interruptedApprovedRepairExplainsWhyOnlyRetryIsAvailable() {
        val snapshot = setupSnapshot(OnboardingStepFfi.RELAYS, listOf(OnboardingActionFfi.RETRY))
        snapshot.proposal =
            OnboardingRepairProposalFfi(
                OnboardingStepFfi.RELAYS,
                3uL,
                null,
                listOf("wss://read.example"),
                listOf("wss://write.example"),
                null,
                null,
                relayRepair = null,
            )
        show(AccountSetupState(snapshot = snapshot))
        composeRule.onNodeWithText("Your approval is saved.", substring = true).assertExists()
        composeRule.onNodeWithTag("setup-action-CANCEL_ONBOARDING").assertDoesNotExist()
        composeRule.onNodeWithTag("setup-action-RETRY").scrollToIfScrollable().performClick()
        assertEquals(OnboardingActionFfi.RETRY, actions.single().action)
    }

    /** Distinguishes an interrupted cancellation from an already approved publication. */
    @Test fun interruptedCancellationOffersCancellationInsteadOfClaimingARepairWasApproved() {
        val snapshot =
            setupSnapshot(OnboardingStepFfi.INBOX_RELAYS, listOf(OnboardingActionFfi.CANCEL_ONBOARDING))
        snapshot.cancellationPending = true
        show(AccountSetupState(snapshot = snapshot))
        composeRule.onNodeWithText("Cancellation pending", substring = true).assertExists()
        composeRule.onNodeWithText("Your approval is saved.", substring = true).assertDoesNotExist()
        composeRule.onNodeWithTag("setup-action-CANCEL_ONBOARDING").scrollToIfScrollable().performClick()
        assertEquals(OnboardingActionFfi.CANCEL_ONBOARDING, actions.single().action)
        assertEquals(OnboardingStepFfi.INBOX_RELAYS, actions.single().step)
    }

    /** The routine device notice has one decision, with diagnostics and cancellation kept out of the way. */
    @Test fun deviceScreenHasOneDecisionAndOptionalDetails() {
        show(
            AccountSetupState(
                snapshot =
                    setupSnapshot(
                        OnboardingStepFfi.SINGLE_DEVICE,
                        listOf(
                            OnboardingActionFfi.CONTINUE_ANYWAY,
                            OnboardingActionFfi.RETRY,
                            OnboardingActionFfi.CANCEL_ONBOARDING,
                        ),
                    ),
            ),
        )
        composeRule.onNodeWithTag("setup-action-CONTINUE_ANYWAY").assertIsDisplayed()
        composeRule.onNodeWithTag("setup-action-RETRY").assertDoesNotExist()
        composeRule.onNodeWithTag("setup-later").assertDoesNotExist()
        composeRule.onNodeWithTag("setup-action-CANCEL_ONBOARDING").assertDoesNotExist()
        composeRule.onNodeWithText("Follow list").assertDoesNotExist()
        composeRule.onNodeWithTag("setup-details").performClick()
        assertEquals(1, details)
        assertTrue(actions.isEmpty())
    }

    /** Missing finding grants retain the full native step actions without offering an inline shortcut. */
    @Test fun stepActionsRemainAvailableWithoutFindingActions() {
        val snapshot = setupSnapshot(OnboardingStepFfi.RELAYS, listOf(OnboardingActionFfi.EDIT_RELAYS))
        snapshot.steps.first { it.step == OnboardingStepFfi.RELAYS }.findings =
            listOf(setupFinding(OnboardingIssueFfi.RETIRED_RELAY, "wss://retired.example"))
        show(AccountSetupState(snapshot = snapshot))
        composeRule.onNodeWithTag("setup-remove-relay").assertDoesNotExist()
        composeRule.onNodeWithTag("setup-action-EDIT_RELAYS").performClick()
        assertEquals(listOf(OnboardingActionFfi.EDIT_RELAYS), edits)
    }

    /** Relay diagnostics identify the exact endpoint before Details or a replacement proposal is opened. */
    @Test fun retiredRelayIsNamedBesideItsFinding() {
        val snapshot = setupSnapshot(OnboardingStepFfi.RELAYS, listOf(OnboardingActionFfi.USE_RECOMMENDED_RELAYS))
        snapshot.steps.first { it.step == OnboardingStepFfi.RELAYS }.findings =
            listOf(
                setupFinding(
                    OnboardingIssueFfi.RETIRED_RELAY,
                    "wss://retired.example",
                    actions = listOf(OnboardingActionFfi.EDIT_RELAYS),
                ),
            )
        show(AccountSetupState(snapshot = snapshot))
        composeRule.onNodeWithText("This relay is retired").assertIsDisplayed()
        composeRule.onNodeWithText("retired.example").assertIsDisplayed()
        composeRule.onNodeWithText("This relay is retired.").assertDoesNotExist()
        composeRule.onNodeWithTag("setup-action-USE_RECOMMENDED_RELAYS").assertIsDisplayed()
        assertTrue(actions.isEmpty())
    }

    /** A proposal for another step cannot hide a retired finding when direct Remove is unavailable. */
    @Test fun pendingOtherStepKeepsRetiredFindingVisible() {
        val snapshot =
            setupSnapshot(OnboardingStepFfi.RELAYS, listOf(OnboardingActionFfi.EDIT_RELAYS)).copy(
                proposal = relayPreviewSnapshot().proposal!!.copy(step = OnboardingStepFfi.PROFILE),
            )
        snapshot.steps.first { it.step == OnboardingStepFfi.RELAYS }.findings =
            listOf(
                setupFinding(
                    OnboardingIssueFfi.RETIRED_RELAY,
                    "wss://retired.example",
                    actions = listOf(OnboardingActionFfi.EDIT_RELAYS),
                ),
            )
        show(AccountSetupState(snapshot = snapshot))
        composeRule.onNodeWithText("This relay is retired").assertIsDisplayed()
        composeRule.onNodeWithText("retired.example").assertIsDisplayed()
        composeRule.onNodeWithText("This relay is retired.").assertDoesNotExist()
        composeRule.onNodeWithTag("setup-remove-relay").assertDoesNotExist()
    }

    /** A real device-check failure keeps an explained, working retry and a non-destructive exit. */
    @Test fun failedDeviceCheckRetainsRetryAndLater() {
        val snapshot = setupSnapshot(OnboardingStepFfi.SINGLE_DEVICE, listOf(OnboardingActionFfi.RETRY))
        snapshot.steps.first { it.step == OnboardingStepFfi.SINGLE_DEVICE }.apply {
            status = OnboardingStatusFfi.RETRYABLE_FAILURE
            findings = listOf(setupFinding(OnboardingIssueFfi.TIMED_OUT, null))
        }
        show(AccountSetupState(snapshot = snapshot))
        composeRule.onNodeWithText("This check timed out.").assertIsDisplayed()
        composeRule.onNodeWithTag("setup-action-RETRY").assertIsDisplayed().performClick()
        assertEquals(OnboardingActionFfi.RETRY, actions.single().action)
        composeRule.onNodeWithContentDescription("Back").performClick()
        assertEquals(1, later)
    }

    /** A ready screen sheds diagnostics and exit links rather than asking the user to finish setup again. */
    @Test fun completionDoesNotKeepSetupChrome() {
        show(AccountSetupState(snapshot = setupSnapshot(ready = true)))
        composeRule.onNodeWithTag("setup-later").assertDoesNotExist()
        composeRule.onNodeWithTag("setup-details").assertDoesNotExist()
        composeRule
            .onNodeWithTag("setup-stage-progress")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "5 of 5 stages complete"))
    }

    /** Default entry exposes the exact relay findings and Retry without entering a detail destination. */
    @Test fun relayOverviewRetainsAllFindingsAndExactRetryGrant() {
        val snapshot =
            setupSnapshot(
                OnboardingStepFfi.RELAYS,
                listOf(
                    OnboardingActionFfi.USE_RECOMMENDED_RELAYS,
                    OnboardingActionFfi.EDIT_RELAYS,
                    OnboardingActionFfi.RETRY,
                ),
            ).copy(recoveryEpoch = "saved-recovery-epoch")
        snapshot.steps.first { it.step == OnboardingStepFfi.RELAYS }.findings =
            listOf(
                setupFinding(
                    OnboardingIssueFfi.RETIRED_RELAY,
                    "wss://retired.example",
                    actions = listOf(OnboardingActionFfi.EDIT_RELAYS),
                ),
                setupFinding(OnboardingIssueFfi.TIMED_OUT, "wss://slow.example"),
            )
        show(AccountSetupState(snapshot = snapshot))
        composeRule
            .onNodeWithTag("setup-stage-progress")
            .assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.StateDescription,
                    "2 of 5 stages complete. Stage 3 of 5 · Profile relays. Needs attention",
                ),
            )
        composeRule.onNodeWithText("retired.example").assertExists()
        composeRule.onNodeWithText("This relay is retired.").assertExists()
        composeRule.onNodeWithText("slow.example").assertExists()
        composeRule.onNodeWithTag("setup-details").performClick()
        composeRule.onNodeWithTag("setup-action-USE_RECOMMENDED_RELAYS").assertExists()
        composeRule.onNodeWithTag("setup-action-EDIT_RELAYS").assertExists()
        composeRule.onNodeWithTag("setup-action-RETRY").performScrollTo().performClick()
        assertEquals(
            listOf(
                SetupRequest(
                    snapshot.revision,
                    OnboardingStepFfi.RELAYS,
                    OnboardingActionFfi.RETRY,
                    recoveryEpoch = "saved-recovery-epoch",
                ),
            ),
            actions,
        )
    }

    /**
     * A Retry-first relay timeout names the host, keeps the full relay address under Details, and Retry still submits.
     */
    @Test fun focusedRelayTimeoutShowsHostAndKeepsFullEndpointInDetails() {
        val endpoint = "wss://relay_edge.example:7443/inbox"
        val snapshot = focusedRelayTimeoutSnapshot(endpoint)
        show(AccountSetupState(snapshot))
        val retry = composeRule.onNodeWithTag("setup-action-RETRY")
        retry.assertIsDisplayed()
        composeRule.onNodeWithText("A relay didn’t respond in time").assertIsDisplayed()
        composeRule.onNodeWithText("relay_edge.example").assertIsDisplayed()
        composeRule.onNodeWithTag("setup-stage-progress").assert(
            SemanticsMatcher.expectValue(
                SemanticsProperties.StateDescription,
                "2 of 5 stages complete. Stage 3 of 5 · Profile relays. Try again",
            ),
        )
        composeRule.onNodeWithText(endpoint).assertDoesNotExist()
        composeRule.onNodeWithTag("setup-action-EDIT_RELAYS").assertIsDisplayed()
        composeRule.onNodeWithTag("setup-details").performClick()
        composeRule.onNodeWithText(endpoint).performScrollTo().assertIsDisplayed()
        retry.scrollToIfScrollable().performClick()
        assertEquals(listOf(OnboardingActionFfi.RETRY), actions.map { it.action })
    }

    @Test fun blockedRetryKeepsOriginalRelayFinding() {
        val endpoint = "wss://slow.example/inbox"
        show(AccountSetupState(focusedRelayTimeoutSnapshot(endpoint), error = true))
        composeRule.onNodeWithTag("setup-action-RETRY").assertDoesNotExist()
        composeRule.onNodeWithText("A relay didn’t respond in time").assertDoesNotExist()
        composeRule.onNodeWithText("slow.example/inbox").assertExists()
    }

    private fun focusedRelayTimeoutSnapshot(endpoint: String): OnboardingSnapshotFfi {
        val snapshot =
            setupSnapshot(OnboardingStepFfi.RELAYS, listOf(OnboardingActionFfi.RETRY, OnboardingActionFfi.EDIT_RELAYS))
        snapshot.steps.first { it.step == OnboardingStepFfi.RELAYS }.apply {
            status = OnboardingStatusFfi.RETRYABLE_FAILURE
            findings = listOf(setupFinding(OnboardingIssueFfi.TIMED_OUT, endpoint))
        }
        return snapshot
    }

    /** A direct Remove uses the rendered native revision/epoch and has no approval side effect. */
    @Test fun retiredRemoveBindsRenderedNativeDecision() {
        val snapshot =
            setupSnapshot(
                OnboardingStepFfi.RELAYS,
                listOf(OnboardingActionFfi.EDIT_RELAYS, OnboardingActionFfi.RETRY),
            ).copy(recoveryEpoch = "displayed-epoch")
        snapshot.steps.first { it.step == OnboardingStepFfi.RELAYS }.findings =
            listOf(
                setupFinding(
                    OnboardingIssueFfi.RETIRED_RELAY,
                    "wss://retired.example",
                    actions = listOf(OnboardingActionFfi.EDIT_RELAYS),
                ),
            )
        show(AccountSetupState(snapshot = snapshot))
        composeRule.onNodeWithTag("setup-stage-progress").assertExists()
        composeRule.onNodeWithTag("setup-step-RELAYS").assertDoesNotExist()
        composeRule.runOnIdle { snapshot.recoveryEpoch = "later-epoch" }
        composeRule.onNodeWithTag("setup-remove-relay").scrollToIfScrollable().performClick()
        assertEquals(listOf(Triple(3uL, "displayed-epoch", "wss://retired.example")), removals)
        assertTrue(actions.isEmpty())
    }

    /** Native passed and skipped checkpoints both count as finished, without asserting readiness. */
    @Test fun stageProgressUsesTheCurrentNativeSnapshot() {
        val snapshot = setupSnapshot(OnboardingStepFfi.RELAYS, listOf(OnboardingActionFfi.RETRY))
        snapshot.steps.first { it.step == OnboardingStepFfi.FOLLOWS }.status = OnboardingStatusFfi.SKIPPED
        show(AccountSetupState(snapshot = snapshot))
        composeRule
            .onNodeWithTag("setup-stage-progress")
            .assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.StateDescription,
                    "2 of 5 stages complete. Stage 3 of 5 · Profile relays. Needs attention",
                ),
            )
        composeRule.onNodeWithTag("setup-open-chats").assertDoesNotExist()
    }

    /** Mounts the stateless screen with callback recorders for the supplied native setup state. */
    private fun show(state: AccountSetupState) {
        composeRule.setContent {
            val viewState = remember { mutableStateOf(state) }
            WhiteNoiseTheme {
                AccountSetupContent(
                    viewState.value,
                    actions::add,
                    { _, action, _ -> edits += action },
                    {},
                    {},
                    {},
                    { reconnected++ },
                    { opened++ },
                    { later++ },
                    { "Quiet Otter" },
                    {
                        details++
                        viewState.value = viewState.value.copy(detailsExpanded = !viewState.value.detailsExpanded)
                    },
                    { _, endpoint, revision, epoch -> removals += Triple(revision, epoch, endpoint) },
                )
            }
        }
    }
}
