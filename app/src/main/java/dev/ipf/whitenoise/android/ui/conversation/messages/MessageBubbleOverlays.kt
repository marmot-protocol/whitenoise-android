package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.NonRestartableComposable
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.media.MediaReferenceSupport
import dev.ipf.whitenoise.android.media.attachmentLabel
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ReportOutcome
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.authoritativeEditHistory
import dev.ipf.whitenoise.android.state.automaticMediaBlockedFor
import dev.ipf.whitenoise.android.state.dismissReports
import dev.ipf.whitenoise.android.state.localForwardSlots
import dev.ipf.whitenoise.android.state.nativeOnlyForwardSlots
import dev.ipf.whitenoise.android.state.nativeSourceMessageIdsByMessage
import dev.ipf.whitenoise.android.state.ownsForwardProbe
import dev.ipf.whitenoise.android.state.reportsFor
import dev.ipf.whitenoise.android.state.restrictsLocalMessageActions
import dev.ipf.whitenoise.android.state.teamReportingAvailable
import dev.ipf.whitenoise.android.ui.common.allowedAvatarSource
import dev.ipf.whitenoise.android.ui.conversation.composer.EmojiPickerPurpose
import dev.ipf.whitenoise.android.ui.conversation.composer.EmojiPickerSheet
import dev.ipf.whitenoise.android.ui.conversation.probeBatchSlotsWithRetry
import dev.ipf.whitenoise.android.ui.conversation.reactions.ConfigureReactionsSheet

/**
 * The bubble's action menu, then the sheets and dialogs its actions open. Non-restartable, as are the two parts,
 * so every value they read belongs to the bubble's own recomposition scope, as when they were composed inline.
 */
@Composable
@NonRestartableComposable
@Suppress("FunctionNaming", "LongParameterList")
internal fun MessageBubbleOverlays(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    surfaces: MessageBubbleSurfaceState,
    pressState: MessageBubblePressState,
    messageActions: MessageBubbleActions,
    readAloud: MessageBubbleReadAloud,
    textSelection: MessageBubbleTextSelection,
    actionInputs: MessageBubbleActions.Inputs,
    inputs: MessageBubbleOverlayInputs,
    focused: MessageBubbleFocusedContent,
) {
    val reportAudience =
        messageReportAudience(
            mine = inputs.mine,
            deleted = actionInputs.deleted,
            directConversation = controller.isDirectConversation,
            teamAvailable = appState.teamReportingAvailable,
        )
    MessageBubbleActionMenuHost(
        controller = controller,
        appState = appState,
        surfaces = surfaces,
        pressState = pressState,
        messageActions = messageActions,
        readAloud = readAloud,
        textSelection = textSelection,
        actionInputs = actionInputs,
        inputs = inputs,
        focused = focused,
        reportAudience = reportAudience,
    )
    MessageBubbleSheets(controller, appState, surfaces, messageActions, actionInputs, inputs, reportAudience)
}

/** The emoji picker, reaction setup, edit history, report, Info, forward and delete surfaces, in that order. */
@Composable
@NonRestartableComposable
@Suppress("FunctionNaming", "LongMethod", "LongParameterList", "CyclomaticComplexMethod")
private fun MessageBubbleSheets(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    surfaces: MessageBubbleSurfaceState,
    messageActions: MessageBubbleActions,
    actionInputs: MessageBubbleActions.Inputs,
    inputs: MessageBubbleOverlayInputs,
    reportAudience: ReportAudience?,
) {
    val item = actionInputs.item
    val record = item.record
    val deleted = actionInputs.deleted
    val actionsReadOnly = actionInputs.actionsReadOnly
    val mine = inputs.mine
    val quickReactionEmojis = inputs.quickReactionEmojis
    val openForwardPayload = inputs.openForwardPayload
    if (surfaces.emojiPickerOpen && !deleted && !actionsReadOnly) {
        val pickingSlot = surfaces.configureReactionSlot
        dev.ipf.whitenoise.android.ui.ComposerEmojiLibrary(
            dev.ipf.whitenoise.android.ui
                .rememberInstalledEmojiPicker(appState),
            dev.ipf.whitenoise.android.ui
                .rememberConversationEmojiPicker(controller),
        ) {
            EmojiPickerSheet(
                purpose =
                    if (pickingSlot == null) {
                        EmojiPickerPurpose.USE
                    } else {
                        EmojiPickerPurpose.CONFIGURE_QUICK_REACTION
                    },
                recentEmojis = inputs.recentEmojis,
                onEmojiUsed = inputs.onEmojiUsed,
                onDismissRequest = {
                    surfaces.emojiPickerOpen = false
                    surfaces.configureReactionSlot = null
                },
                onEmojiPicked = { emoji ->
                    surfaces.emojiPickerOpen = false
                    if (pickingSlot == null) {
                        messageActions.reactWithEmoji(emoji)
                    } else {
                        surfaces.pickConfigureReaction(pickingSlot, emoji)
                        surfaces.configureReactionSlot = null
                        surfaces.customizeReactionsOpen = true
                    }
                },
                onConfigure =
                    if (pickingSlot != null) {
                        null
                    } else {
                        {
                            surfaces.configureReactionsDraft = quickReactionEmojis
                            surfaces.doubleTapReactionDraft = appState.swipePreferences.state.doubleTapReaction
                            surfaces.emojiPickerOpen = false
                            surfaces.customizeReactionsOpen = true
                        }
                    },
            )
        }
    }
    if (surfaces.customizeReactionsOpen && !deleted) {
        ReactionConfiguration(appState, surfaces, inputs)
    }
    val editState = inputs.editState
    if (surfaces.editHistoryOpen && !deleted && editState != null) {
        EditHistoryDialog(
            origin = surfaces.editHistoryOrigin,
            // With an engine edit summary the record's plaintext is already the edited body.
            original = record.plaintext.takeIf { item.projected?.edit == null },
            originalTimestamp = record.recordedAt,
            editState = editState,
            onDismissRequest = { surfaces.editHistoryOpen = false },
            loadAuthoritativeHistory = { controller.authoritativeEditHistory(record.messageIdHex) },
        )
    }
    if (surfaces.reportSheetOpen) {
        reportAudience?.let { MessageReportSheetHost(appState, controller, record, it, surfaces) }
    }
    if (surfaces.infoSheetOpen && !deleted) {
        MessageBubbleInfoHost(controller, appState, surfaces, actionInputs, inputs)
    }
    if (inputs.forwardPickerVisible && openForwardPayload != null) {
        MessageBubbleForwardSheetHost(
            controller = controller,
            appState = appState,
            surfaces = surfaces,
            actionInputs = actionInputs,
            inputs = inputs,
            openForwardPayload = openForwardPayload,
        )
    }
    if (surfaces.deleteDialogOpen) {
        MessageBubbleDeleteConfirmation(
            surfaces = surfaces,
            capability = actionInputs.deleteCapability,
            mine = mine,
            senderDisplayName = appState.displayNameForAccount(controller.conversationAccountRef, record.sender),
            actions = messageActions,
        )
    }
}

/** Forward sheet host for one bubble, preserving request persistence and confirmation gating. */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
private fun MessageBubbleForwardSheetHost(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    surfaces: MessageBubbleSurfaceState,
    actionInputs: MessageBubbleActions.Inputs,
    inputs: MessageBubbleOverlayInputs,
    openForwardPayload: dev.ipf.whitenoise.android.core.ForwardMessagePayload,
) {
    val onActionMenuOpenChange = actionInputs.onActionMenuOpenChange
    val payloads = listOf(openForwardPayload)
    val verifySubmit: (suspend () -> Boolean)? =
        if (payloadsNeedNativeSubmitVerification(payloads, controller)) {
            {
                val mediaPayload = openForwardPayload as? ForwardMessagePayload.Media
                val slots = mediaPayload?.localForwardSlots().orEmpty()
                val nativeOnly = mediaPayload?.nativeOnlyForwardSlots().orEmpty()
                val missing =
                    slots.filter { slot ->
                        slot in nativeOnly || !controller.hasCachedAttachment(slot.messageIdHex, slot.attachmentIndex)
                    }
                if (missing.isEmpty()) {
                    true
                } else {
                    val account = controller.boundAccountRef
                    val generation = appState.runtimeGeneration
                    val groupIdHex = controller.group.groupIdHex
                    val revision = appState.mediaCacheRevision.value
                    val sameContext = {
                        account != null &&
                            controller.ownsForwardProbe(account, generation, groupIdHex) &&
                            appState.mediaCacheRevision.value == revision
                    }
                    val sourceIds = listOfNotNull(mediaPayload).nativeSourceMessageIdsByMessage()
                    val outcome = probeBatchSlotsWithRetry(controller, missing, nativeOnly, sourceIds, sameContext)
                    val available = sameContext() && outcome.authoritative && outcome.available.containsAll(missing)
                    if (!available && outcome.authoritative && sameContext()) {
                        retireInvalidBubbleForward(appState, surfaces, onActionMenuOpenChange)
                    }
                    available
                }
            }
        } else {
            null
        }
    ForwardMessageSheet(
        origin = surfaces.forwardOrigin,
        appState = appState,
        payloads = payloads,
        sourceAccountRef = controller.boundAccountRef,
        originGroupIdHex = actionInputs.item.record.groupIdHex,
        newRequestId = surfaces.forwardRequestId,
        confirmEnabled = inputs.forwardConfirmEnabled,
        canSubmit = inputs.canConfirmForward,
        verifySubmit = verifySubmit,
        sourceActionsRestricted = { controller.restrictsLocalMessageActions },
        onDismiss = {
            surfaces.forwardRequestId = null
            surfaces.forwardSheetOpen = false
            surfaces.forwardSnapshot = null
            onActionMenuOpenChange(false)
        },
    )
}

/** Message details sheet for a bubble, loading reports and enforcing live sender avatar eligibility. */
@Composable
@Suppress("FunctionNaming")
private fun MessageBubbleInfoHost(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    surfaces: MessageBubbleSurfaceState,
    actionInputs: MessageBubbleActions.Inputs,
    inputs: MessageBubbleOverlayInputs,
) {
    val item = actionInputs.item
    val record = item.record
    val hasReports = inputs.hasReports
    val mine = inputs.mine
    LaunchedEffect(hasReports, surfaces.reportsRevision) {
        surfaces.messageReports = if (hasReports) controller.reportsFor(record.messageIdHex) else null
    }
    val clipboard = actionInputs.clipboard
    MessageDetailsScreen(
        origin = surfaces.infoOrigin,
        record = record,
        reports = surfaces.messageReports?.takeIf { hasReports },
        reporterName = appState::displayName,
        canDismissReports = controller.isSelfAdmin && !controller.isDirectConversation,
        onDismissReport = { report ->
            appState.launchMutation {
                when (controller.dismissReports(listOf(report.reportIdHex), "")) {
                    ReportOutcome.Sent, ReportOutcome.Queued -> {
                        appState.present(R.string.report_dismissed)
                        surfaces.reportsRevision += 1
                    }
                    ReportOutcome.NotAllowed -> appState.present(R.string.report_dismiss_failed)
                    // The controller already presented the failure with its report.
                    ReportOutcome.Failed -> Unit
                }
            }
        },
        status = item.status,
        mine = mine,
        senderDisplayName = appState.displayName(record.sender),
        senderNpub = appState.npubForDisplay(record.sender),
        senderAvatarUrl = messageDetailsSenderAvatarUrl(controller, appState, record.sender),
        allowSenderRemoteAvatarFetch = !controller.automaticMediaBlockedFor(record.sender),
        reactions = controller.reactions[record.messageIdHex].orEmpty(),
        recipients = messageDetailsRecipients(controller, appState, mine),
        attachmentLabels = inputs.mediaReferences.map { it.attachmentLabel.ifBlank { it.mediaType } },
        onDismissRequest = { surfaces.infoSheetOpen = false },
        onCopy = { value -> clipboard.copy(value) },
        mentionDisplayName = appState::mentionDisplayName,
    )
}

/** Resolves the sender avatar source for [MessageDetailsScreen], failing closed on pending/blocked states. */
internal fun messageDetailsSenderAvatarUrl(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    senderPubkeyHex: String,
): String? =
    allowedAvatarSource(
        pictureUrl = appState.contactAvatarSource(senderPubkeyHex, controller.boundAccountRef),
        allowRemoteFetch = !controller.automaticMediaBlockedFor(senderPubkeyHex),
    )

/** Extracts attachment filename/media-type labels for [MessageDetailsScreen]. */
internal fun messageDetailsAttachmentLabels(record: AppMessageRecordFfi): List<String> =
    MediaReferenceSupport
        .parseAllImetaTags(record.tags, record.sourceEpoch ?: 0uL)
        .map { it.attachmentLabel.ifBlank { it.mediaType } }

/** Keeps the shortcut in the slot picker draft until Done applies both choices. */
@Composable
@Suppress("FunctionNaming")
private fun ReactionConfiguration(
    appState: WhiteNoiseAppState,
    surfaces: MessageBubbleSurfaceState,
    inputs: MessageBubbleOverlayInputs,
) {
    val onQuickReactionsSave = inputs.onQuickReactionsSave
    ConfigureReactionsSheet(
        current = surfaces.configureReactionsDraft,
        doubleTapReaction = surfaces.doubleTapReactionDraft,
        onDoubleTapChange = { surfaces.doubleTapReactionDraft = it },
        onDismiss = { surfaces.customizeReactionsOpen = false },
        onApply = { choices ->
            val reaction = surfaces.doubleTapReactionDraft?.takeIf { it in choices }
            appState.swipePreferences.setDoubleTapReaction(reaction)
            onQuickReactionsSave(choices)
            surfaces.customizeReactionsOpen = false
        },
        onPickSlot = { index, draft ->
            surfaces.configureReactionsDraft = draft
            surfaces.configureReactionSlot = index
            surfaces.customizeReactionsOpen = false
            surfaces.emojiPickerOpen = true
        },
    )
}
