package dev.ipf.whitenoise.android.ui.onboarding.setup

import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.OnboardingActionFfi
import dev.ipf.marmotkit.OnboardingDeviceDiscoveryFfi
import dev.ipf.marmotkit.OnboardingIssueFfi
import dev.ipf.marmotkit.OnboardingRelayCapabilityFfi
import dev.ipf.marmotkit.OnboardingRelayRemovalReasonFfi
import dev.ipf.marmotkit.OnboardingRelayRepairModeFfi
import dev.ipf.marmotkit.OnboardingRelayTagChangeFfi
import dev.ipf.marmotkit.OnboardingRelayTagDispositionFfi
import dev.ipf.marmotkit.OnboardingRelayTagFfi
import dev.ipf.marmotkit.OnboardingRelayTagRoleFfi
import dev.ipf.marmotkit.OnboardingRepairProposalFfi
import dev.ipf.marmotkit.OnboardingSnapshotFfi
import dev.ipf.marmotkit.OnboardingStatusFfi
import dev.ipf.marmotkit.OnboardingStepFfi
import dev.ipf.whitenoise.android.ui.FeatureShotTheme
import dev.ipf.whitenoise.android.ui.onboarding.remotesigner.RemoteSignerApprovalPrompt
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.setFeatureShotContent
import org.junit.Test
import org.robolectric.annotation.Config

/** Deterministic baselines for the materially different imported-account setup states. */
@Config(qualifiers = "en-w360dp-h1000dp-mdpi")
class AccountSetupContentScreenshotTest : ShotsComposeV2Test() {
    /** AMOLED overview shows the native cause and one primary recovery action. */
    @Test fun relayRecoveryOverviewAmoled() =
        capture(
            "relay_recovery_overview_amoled",
            relayChoicesState(endpoint = "wss://retired.example"),
            theme = FeatureShotTheme.AMOLED,
        )

    /** Staged editor removal exposes Undo before native review. */
    @Test fun relayEditorUndoAmoled() =
        capture(
            "relay_editor_undo_amoled",
            mixedRelayEditorState(),
            theme = FeatureShotTheme.AMOLED,
            removeFirstRelay = true,
        )

    /** Compact relay rows keep exact endpoint controls visible. */
    @Test fun relayEditorRemovalPreviewAmoled() {
        capture("relay_remove_controls_amoled", mixedRelayEditorState(), theme = FeatureShotTheme.AMOLED)
    }

    /** Both explicit choices are visible without opening diagnostic details. */
    @Test fun relayRepairChoices() = capture("relay_repair_choices", relayChoicesState())

    /** The repair choices retain contrast against the AMOLED black background. */
    @Test fun relayRepairChoicesAmoled() {
        capture("relay_repair_choices_amoled", relayChoicesState(), theme = FeatureShotTheme.AMOLED)
    }

    /** Narrow screens keep the two explicit relay choices reachable at double text size. */
    @Test
    @Config(qualifiers = NARROW_QUALIFIERS)
    fun relayChoicesNarrowLarge() = capture("relay_choices_narrow_large", relayChoicesState(), fontScale = 2f)

    /** A failed editor operation preserves its fields and exposes the retryable error in a short AMOLED viewport. */
    @Test
    @Config(qualifiers = NARROW_QUALIFIERS)
    fun relayEditorFailureNarrowAmoled() =
        capture(
            "relay_editor_failure_narrow_amoled",
            mixedRelayEditorState().copy(error = true),
            theme = FeatureShotTheme.AMOLED,
        )

    /** Supplies the same native repair decision to each theme baseline. */
    private fun relayChoicesState(endpoint: String? = null) =
        AccountSetupState(
            snapshot =
                relayDecision().apply {
                    step(OnboardingStepFfi.RELAYS).findings =
                        listOf(
                            setupFinding(
                                OnboardingIssueFfi.RETIRED_RELAY,
                                endpoint,
                                actions = listOf(OnboardingActionFfi.EDIT_RELAYS),
                            ),
                        )
                },
        )

    /** Records the exact declaration and native change labels before consent. */
    @Test fun relayRepairPreview() = capture("relay_repair_preview", AccountSetupState(snapshot = relayDiffSnapshot()))

    /** Exact native declarations and content remain readable in the AMOLED palette. */
    @Test fun relayRepairPreviewAmoled() =
        capture(
            "relay_repair_preview_amoled",
            AccountSetupState(snapshot = relayDiffSnapshot(), detailsExpanded = true),
            theme = FeatureShotTheme.AMOLED,
        )

    /** Long exact source strings remain inspectable in a large-text mirrored viewport. */
    @Test fun relayRepairPreviewDarkRtlLarge() =
        capture(
            "relay_repair_preview_dark_rtl_large",
            AccountSetupState(snapshot = relayDiffSnapshot()),
            theme = FeatureShotTheme.DARK,
            rtl = true,
            fontScale = 2f,
        )

    /** A manual-review outcome cannot be confused with an approved publication still pending. */
    @Test fun relayRepairManualReview() {
        val snapshot = relayDiffSnapshot()
        snapshot.proposal!!.relayRepair!!.apply {
            mode = OnboardingRelayRepairModeFfi.MANUAL_REVIEW
            afterTags = beforeTags
            proposedContent = originalContent
            changes =
                beforeTags.mapIndexed { index, tag ->
                    relayTagChange(OnboardingRelayTagDispositionFfi.RETAINED, index.toULong(), index.toULong(), tag)
                }
        }
        snapshot.step(OnboardingStepFfi.RELAYS).actions =
            listOf(OnboardingActionFfi.EDIT_RELAYS, OnboardingActionFfi.CANCEL_REPAIR)
        capture("relay_repair_manual", AccountSetupState(snapshot = snapshot))
    }

    /** Captures the busy preflight state with the current decision and checklist visible. */
    @Test fun progress() = capture("progress", AccountSetupState(snapshot = setupSnapshot(), busy = true))

    /** Keeps the HTTPS browser approval prompt and button reachable while remote signing is in flight. */
    @Test fun remoteSignerApprovalBusy() =
        capture(
            "remote_signer_approval_busy",
            AccountSetupState(snapshot = relayProposalState().snapshot, busy = true),
            signerApproval = RemoteSignerApprovalPrompt("https://signer.example/approve", "signer.example", "req-1"),
        )

    /** Keeps the in-flight HTTPS browser approval controls readable in AMOLED. */
    @Test fun remoteSignerApprovalBusyAmoled() =
        capture(
            "remote_signer_approval_busy_amoled",
            AccountSetupState(snapshot = relayProposalState().snapshot, busy = true),
            theme = FeatureShotTheme.AMOLED,
            signerApproval = RemoteSignerApprovalPrompt("https://signer.example/approve", "signer.example", "req-1"),
        )

    /** Keeps the in-flight HTTPS browser approval controls reachable in dark RTL at 200% font scale. */
    @Test fun remoteSignerApprovalBusyDarkRtlLarge() =
        capture(
            "remote_signer_approval_busy_dark_rtl_large",
            AccountSetupState(snapshot = relayProposalState().snapshot, busy = true),
            theme = FeatureShotTheme.DARK,
            rtl = true,
            fontScale = 2f,
            signerApproval = RemoteSignerApprovalPrompt("https://signer.example/approve", "signer.example", "req-1"),
        )

    @Test fun profileInput() = capture("profile", AccountSetupState(snapshot = setupSnapshot()))

    /** Missing on the checked sources now stops for consent instead of silently publishing defaults. */
    @Test fun missingRelayConsent() {
        val snapshot =
            setupSnapshot(
                OnboardingStepFfi.RELAYS,
                listOf(OnboardingActionFfi.USE_RECOMMENDED_RELAYS, OnboardingActionFfi.EDIT_DISCOVERY_RELAYS),
            ).apply {
                step(OnboardingStepFfi.RELAYS).findings = listOf(setupFinding(OnboardingIssueFfi.MISSING, null))
            }
        capture("missing_relays", AccountSetupState(snapshot = snapshot))
    }

    /** Records the profile form with existing draft values and its review action. */
    @Test fun profileEditor() =
        capture(
            "profile_editor",
            AccountSetupState(
                snapshot = setupSnapshot(),
                editor = profileEditorDraft(displayName = "Alex", about = "Here for private conversations."),
            ),
        )

    /** A profile editor keeps the dice reachable with mirrored layout and large text. */
    @Test fun profileEditorRtlLarge() =
        capture(
            "profile_editor_rtl_large",
            AccountSetupState(snapshot = setupSnapshot(), editor = profileEditorDraft(displayName = "Alex")),
            rtl = true,
            fontScale = 2f,
        )

    /** Native work leaves the profile editor visible with its dice disabled. */
    @Test fun busyProfileEditor() =
        capture(
            "profile_editor_busy",
            AccountSetupState(snapshot = setupSnapshot(), busy = true, editor = profileEditorDraft()),
        )

    /** Records the inbox-specific publication field without a misleading read/write relay label. */
    @Test fun inboxEditor() =
        capture(
            "inbox_editor",
            AccountSetupState(
                snapshot = setupSnapshot(OnboardingStepFfi.INBOX_RELAYS),
                editor =
                    SetupEditor(3uL, OnboardingStepFfi.INBOX_RELAYS, OnboardingActionFfi.EDIT_RELAYS)
                        .withRelayDeclaration(relayRepairFixture().copy(beforeTags = emptyList()))
                        .copy(reads = "wss://inbox.example"),
            ),
        )

    /** Mixed native read/write declarations are editable without rebuilding their raw tags in Android. */
    @Test fun mixedRelayEditor() = capture("relay_repair_editor", mixedRelayEditorState())

    /** The lossless relay fields and review action retain visible boundaries in AMOLED. */
    @Test fun mixedRelayEditorAmoled() {
        capture("relay_repair_editor_amoled", mixedRelayEditorState(), theme = FeatureShotTheme.AMOLED)
    }

    /** The enabled mixed-role editor remains usable with mirrored layout and double-sized dark text. */
    @Test fun mixedRelayEditorDarkRtlLarge() =
        capture(
            "relay_repair_editor_dark_rtl_large",
            mixedRelayEditorState(),
            theme = FeatureShotTheme.DARK,
            rtl = true,
            fontScale = 2f,
        )

    /** Keeps the editor tied to the proposal that supplied its source declaration. */
    private fun mixedRelayEditorState(): AccountSetupState {
        val snapshot = relayDiffSnapshot()
        return AccountSetupState(
            snapshot = snapshot,
            editor =
                SetupEditor(snapshot.revision, OnboardingStepFfi.RELAYS, OnboardingActionFfi.EDIT_RELAYS)
                    .withRelayDeclaration(requireNotNull(snapshot.proposal?.relayRepair)),
        )
    }

    /** Checks the bounded content width on a tablet-sized surface. */
    @Test
    @Config(qualifiers = "en-w720dp-h1024dp-mdpi")
    fun tabletDevice() = capture("tablet_device", AccountSetupState(snapshot = deviceSnapshot()))

    /** Records the first visible decision in a short landscape viewport. */
    @Test
    @Config(qualifiers = "en-w780dp-h360dp-mdpi")
    fun landscapeDevice() = capture("landscape_device", AccountSetupState(snapshot = deviceSnapshot()))

    /** Relay approval explains preservation and replacement without assuming a proposal mode. */
    @Test fun relayProposal() = capture("relay_proposal", relayProposalState())

    @Test fun relayProposalDark() = capture("relay_proposal_dark", relayProposalState(), theme = FeatureShotTheme.DARK)

    @Test fun relayProposalRtlLarge() {
        capture("relay_proposal_rtl_large", relayProposalState(), rtl = true, fontScale = 2f)
    }

    private fun relayProposalState(): AccountSetupState {
        val snapshot =
            setupSnapshot(
                OnboardingStepFfi.RELAYS,
                listOf(OnboardingActionFfi.APPROVE_REPAIR, OnboardingActionFfi.CANCEL_REPAIR),
            )
        snapshot.proposal =
            relayProposal(
                listOf("wss://read.example", "wss://relay.eu.whitenoise.chat", "wss://relay.us.whitenoise.chat"),
                listOf("wss://write.example", "wss://relay.eu.whitenoise.chat", "wss://relay.us.whitenoise.chat"),
            )
        return AccountSetupState(snapshot = snapshot)
    }

    /** Covers the signer-recovery decision using the dark application theme. */
    @Test fun signerDark() = capture("signer_dark", signerState(), theme = FeatureShotTheme.DARK)

    /** A disconnected signer still exposes its exact native reconnect grant beside resume checks. */
    @Test fun signerDisconnectedAmoled() {
        capture("signer_disconnected_amoled", signerState(disconnected = true), theme = FeatureShotTheme.AMOLED)
    }

    private fun signerState(disconnected: Boolean = false) =
        AccountSetupState(
            snapshot =
                setupSnapshot(
                    OnboardingStepFfi.KEY_PACKAGE,
                    listOf(OnboardingActionFfi.RECONNECT_SIGNER, OnboardingActionFfi.RETRY),
                ),
            disconnected = disconnected,
        )

    /** Expanded device diagnostics after an incomplete check that found no keys elsewhere state that once. */
    @Test fun deviceDiscoveryDetails() =
        capture(
            "device_discovery_details",
            AccountSetupState(
                snapshot =
                    setupSnapshot(OnboardingStepFfi.SINGLE_DEVICE, listOf(OnboardingActionFfi.CONTINUE_ANYWAY)).also {
                        it.singleDeviceNotice =
                            setupDeviceNotice(OnboardingDeviceDiscoveryFfi.NONE_FOUND, discoveryComplete = false)
                    },
                detailsExpanded = true,
            ),
        )

    /** Records the recoverable error presentation without losing the current decision. */
    @Test fun failure() = capture("failure", AccountSetupState(snapshot = setupSnapshot(), error = true))

    /** Captures the notice for a publication that was approved before interruption. */
    @Test fun approvedRepairRetry() {
        val snapshot = setupSnapshot(OnboardingStepFfi.RELAYS, listOf(OnboardingActionFfi.RETRY))
        snapshot.proposal = relayProposal(listOf("wss://read.example"), listOf("wss://write.example"))
        capture("approved_repair_retry", AccountSetupState(snapshot = snapshot))
    }

    @Test fun cancellationRetry() {
        val snapshot = setupSnapshot(OnboardingStepFfi.INBOX_RELAYS, listOf(OnboardingActionFfi.CANCEL_ONBOARDING))
        snapshot.cancellationPending = true
        capture("cancellation_retry", AccountSetupState(snapshot = snapshot))
    }

    /** Records the acknowledgment and the separate-chats explanation for another possible installation. */
    @Test fun singleDevice() =
        capture(
            "single_device",
            AccountSetupState(
                snapshot =
                    deviceSnapshot().also { snapshot ->
                        snapshot.singleDeviceNotice =
                            setupDeviceNotice(
                                OnboardingDeviceDiscoveryFfi.OTHER_INSTALLATION_POSSIBLE,
                                discoveryComplete = false,
                            )
                        snapshot.step(OnboardingStepFfi.SINGLE_DEVICE).findings =
                            listOf(setupFinding(OnboardingIssueFfi.OTHER_INSTALLATION_POSSIBLE, null))
                    },
            ),
        )

    /** A record with a publication date shows the same undated sign-in finding. */
    @Test fun singleDeviceFoundOnDate() =
        capture(
            "device_found_on_date",
            AccountSetupState(
                snapshot =
                    setupSnapshot(OnboardingStepFfi.SINGLE_DEVICE, listOf(OnboardingActionFfi.CONTINUE_ANYWAY)).also {
                        it.singleDeviceNotice =
                            setupDeviceNotice(
                                OnboardingDeviceDiscoveryFfi.OTHER_INSTALLATION_POSSIBLE,
                                publishedAt = listOf(1_773_576_000uL),
                                discoveryComplete = false,
                            )
                    },
            ),
        )

    /** Keeps completion visible when the native stream has already disconnected. */
    @Test fun ready() = capture("ready", AccountSetupState(snapshot = setupSnapshot(ready = true), disconnected = true))

    /** Checks readable decisions and reachable controls at double font scale in RTL. */
    @Test fun largeRtl() =
        capture(
            "large_rtl",
            AccountSetupState(snapshot = deviceSnapshot()),
            theme = FeatureShotTheme.DARK,
            rtl = true,
            fontScale = 2f,
        )

    /** Represents the only routine decision after automatic metadata and relay checks. */
    private fun deviceSnapshot() =
        setupSnapshot(
            OnboardingStepFfi.SINGLE_DEVICE,
            listOf(
                OnboardingActionFfi.CONTINUE_ANYWAY,
                OnboardingActionFfi.RETRY,
                OnboardingActionFfi.CANCEL_ONBOARDING,
            ),
        )

    /** Records diagnostics only after the user requests them. */
    @Test fun expandedDetails() {
        capture("details", AccountSetupState(snapshot = deviceSnapshot(), detailsExpanded = true))
    }

    /** Identifies the retired endpoint beside the actionable finding before Details is expanded. */
    @Test fun retiredRelay() {
        val snapshot =
            retiredRelaySnapshot(OnboardingActionFfi.USE_RECOMMENDED_RELAYS, OnboardingActionFfi.RETRY)
        capture("retired_relay", AccountSetupState(snapshot = snapshot))
    }

    /** Keeps a failed device check distinct from the routine one-action consent screen. */
    @Test fun failedDeviceCheck() {
        val snapshot = setupSnapshot(OnboardingStepFfi.SINGLE_DEVICE, listOf(OnboardingActionFfi.RETRY))
        snapshot.step(OnboardingStepFfi.SINGLE_DEVICE).apply {
            status = OnboardingStatusFfi.RETRYABLE_FAILURE
            findings = listOf(setupFinding(OnboardingIssueFfi.TIMED_OUT, null))
        }
        capture("device_retry", AccountSetupState(snapshot = snapshot))
    }

    /** Includes real occurrence changes so the visual fixture exercises every native disposition. */
    private fun relayDiffSnapshot() =
        relayPreviewSnapshot().apply {
            val read = relayTag("wss://read.example", OnboardingRelayTagRoleFfi.READ)
            val old = relayTag("wss://old.example", OnboardingRelayTagRoleFfi.WRITE)
            val added = relayTag("wss://new.example", OnboardingRelayTagRoleFfi.WRITE)
            proposal!!.relayRepair =
                relayRepairFixture().copy(
                    mode = OnboardingRelayRepairModeFfi.REMOVAL_AND_ADDITIVE,
                    beforeTags = listOf(read, old),
                    afterTags = listOf(read, added),
                    changes =
                        listOf(
                            relayTagChange(OnboardingRelayTagDispositionFfi.RETAINED, 0uL, 0uL, read),
                            relayTagChange(OnboardingRelayTagDispositionFfi.REMOVED, 1uL, null, old),
                            relayTagChange(
                                OnboardingRelayTagDispositionFfi.ADDED,
                                null,
                                1uL,
                                added,
                                OnboardingRelayCapabilityFfi.WRITE,
                            ),
                        ),
                )
        }

    /** The six design-review frames are actual Compose renders of the focused surface. */
    @Test fun focusedConnectingAmoled() {
        val snapshot = setupSnapshot()
        snapshot.step(OnboardingStepFfi.PROFILE).status = OnboardingStatusFfi.CHECKING
        capture("focused_connecting_amoled", AccountSetupState(snapshot, busy = true), theme = FeatureShotTheme.AMOLED)
    }

    @Test fun focusedOptionalProfileAmoled() {
        capture("focused_profile_amoled", AccountSetupState(setupSnapshot()), theme = FeatureShotTheme.AMOLED)
    }

    @Test fun focusedTimeoutAmoled() = focusedTimeout("focused_timeout_amoled")

    @Test fun focusedTimeoutDetailsAmoled() = focusedTimeout("focused_timeout_details_amoled", expanded = true)

    private fun focusedTimeout(
        file: String,
        expanded: Boolean = false,
    ) {
        val snapshot =
            setupSnapshot(OnboardingStepFfi.RELAYS, listOf(OnboardingActionFfi.RETRY, OnboardingActionFfi.EDIT_RELAYS))
        snapshot.step(OnboardingStepFfi.RELAYS).apply {
            status = OnboardingStatusFfi.RETRYABLE_FAILURE
            findings = listOf(setupFinding(OnboardingIssueFfi.TIMED_OUT, "wss://slow.example"))
        }
        capture(file, AccountSetupState(snapshot, detailsExpanded = expanded), theme = FeatureShotTheme.AMOLED)
    }

    @Test fun focusedRetiredRemoveAmoled() {
        val snapshot = retiredRelaySnapshot(OnboardingActionFfi.EDIT_RELAYS, OnboardingActionFfi.RETRY)
        capture("focused_retired_remove_amoled", AccountSetupState(snapshot), theme = FeatureShotTheme.AMOLED)
    }

    @Test fun focusedNativeSaveReviewAmoled() =
        capture(
            "focused_native_save_review_amoled",
            AccountSetupState(snapshot = relayDiffSnapshot(), removalReview = true),
            theme = FeatureShotTheme.AMOLED,
        )

    @Test
    @Config(qualifiers = NARROW_QUALIFIERS)
    fun focusedManualEditorNarrowRtlLargeAmoled() {
        val state = mixedRelayEditorState()
        val editor =
            checkNotNull(state.editor).copy(
                reads = "wss://a-very-long-community-relay-name-for-private-conversations.example",
                writes = "wss://new.example",
            )
        capture(
            "focused_manual_editor_narrow_rtl_200_amoled",
            state.copy(editor = editor),
            theme = FeatureShotTheme.AMOLED,
            rtl = true,
            fontScale = 2f,
        )
    }

    /** Captures a deterministic AccountSetupContent screenshot for [name]. */
    private fun capture(
        name: String,
        state: AccountSetupState,
        theme: FeatureShotTheme = FeatureShotTheme.LIGHT,
        rtl: Boolean = false,
        fontScale: Float = 1f,
        removeFirstRelay: Boolean = false,
        signerApproval: RemoteSignerApprovalPrompt? = null,
    ) {
        composeRule.mainClock.autoAdvance = false
        composeRule.setFeatureShotContent(
            darkTheme = theme.darkTheme,
            amoled = theme.amoled,
            fontScale = fontScale,
            rtl = rtl,
        ) {
            AccountSetupContent(
                state,
                {},
                { _, _, _ -> },
                {},
                {},
                {},
                {},
                {},
                {},
                { "Quiet Otter" },
                signerApproval = signerApproval,
            )
        }
        composeRule.mainClock.autoAdvance = true
        if (removeFirstRelay) composeRule.onNodeWithTag("setup.relay.remove.0").performScrollTo().performClick()
        composeRule.mainClock.autoAdvance = false
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/account_setup_$name.png")
        if (name == "large_rtl") {
            composeRule.mainClock.autoAdvance = true
            composeRule.onNodeWithTag("setup-details").performScrollTo()
            composeRule.onRoot().captureRoboImage("src/test/snapshots/account_setup_large_rtl_actions.png")
        }
    }

    private fun OnboardingSnapshotFfi.step(step: OnboardingStepFfi) = steps.first { it.step == step }

    private fun profileEditorDraft(
        displayName: String = "",
        about: String = "",
    ) = SetupEditor(
        3uL,
        OnboardingStepFfi.PROFILE,
        OnboardingActionFfi.EDIT_PROFILE,
        displayName = displayName,
        about = about,
    )

    private fun retiredRelaySnapshot(vararg actions: OnboardingActionFfi) =
        setupSnapshot(OnboardingStepFfi.RELAYS, actions.toList()).apply {
            step(OnboardingStepFfi.RELAYS).findings =
                listOf(
                    setupFinding(
                        OnboardingIssueFfi.RETIRED_RELAY,
                        "wss://retired.example",
                        actions = listOf(OnboardingActionFfi.EDIT_RELAYS),
                    ),
                )
        }

    private fun relayProposal(
        reads: List<String>,
        writes: List<String>,
    ) = OnboardingRepairProposalFfi(
        OnboardingStepFfi.RELAYS,
        3uL,
        "existing-relay-record",
        reads,
        writes,
        null,
        null,
        relayRepair = null,
    )

    private fun relayTag(
        endpoint: String,
        role: OnboardingRelayTagRoleFfi,
    ) = OnboardingRelayTagFfi(listOf("r", endpoint, role.name.lowercase()), endpoint, role)

    private fun relayTagChange(
        disposition: OnboardingRelayTagDispositionFfi,
        beforeIndex: ULong?,
        afterIndex: ULong?,
        tag: OnboardingRelayTagFfi,
        capability: OnboardingRelayCapabilityFfi = OnboardingRelayCapabilityFfi.NONE,
    ) = OnboardingRelayTagChangeFfi(
        disposition,
        beforeIndex,
        afterIndex,
        tag.fields,
        tag.endpoint,
        tag.role,
        capability,
        OnboardingRelayRemovalReasonFfi.NONE,
    )

    private companion object {
        const val NARROW_QUALIFIERS = "en-w320dp-h640dp-mdpi"
    }
}
