package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.NonRestartableComposable
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.EditState
import dev.ipf.whitenoise.android.core.ForwardEligibility
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.core.ReactionTally
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ReportOutcome
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.authoritativeEditHistory
import dev.ipf.whitenoise.android.state.dismissReports
import dev.ipf.whitenoise.android.state.reportsFor
import dev.ipf.whitenoise.android.state.teamReportingAvailable
import dev.ipf.whitenoise.android.translation.ConversationTranslationSession
import dev.ipf.whitenoise.android.translation.TranslationPreferences
import dev.ipf.whitenoise.android.translation.TranslationSource
import dev.ipf.whitenoise.android.ui.conversation.composer.EmojiPickerPurpose
import dev.ipf.whitenoise.android.ui.conversation.composer.EmojiPickerSheet
import dev.ipf.whitenoise.android.ui.conversation.media.AudioTranscriptionToggleState
import dev.ipf.whitenoise.android.ui.conversation.media.VoiceTranscriptionScope
import dev.ipf.whitenoise.android.ui.conversation.reactions.ConfigureReactionsSheet

/**
 * The values one composition of the bubble computed for its action menu and message sheets, beyond the
 * [MessageBubbleActions.Inputs] its actions share. [collapseOverride] and [translationNoticeOpen] are the
 * bubble's own states, which Show less and Translate write when they run.
 */
internal class MessageBubbleOverlayInputs(
    val menuOpen: Boolean,
    val selectionMode: Boolean,
    val textSelectionMode: Boolean,
    val batchSelectable: Boolean,
    val onToggleSelection: () -> Unit,
    val mine: Boolean,
    val persistedFailure: Boolean,
    val canEdit: Boolean,
    val editState: EditState?,
    val hasReports: Boolean,
    val collapsible: Boolean,
    val collapseOverride: MutableState<Boolean?>,
    val onBeforeBodyCollapse: () -> Unit,
    val translationSource: TranslationSource?,
    val translationSession: ConversationTranslationSession?,
    val translationPreferences: TranslationPreferences?,
    val translationNoticeOpen: MutableState<Boolean>,
    val translateMessage: () -> Unit,
    val audioTranscription: AudioTranscriptionToggleState?,
    val voiceTranscription: VoiceTranscriptionScope?,
    val canSpeakAloud: Boolean,
    val ttsPresentation: MessageBubbleTtsPresentation,
    val keptMessages: KeptMessagesController?,
    val keptMessageKey: KeptMessageKey?,
    val mediaReferences: List<MediaAttachmentReferenceFfi>,
    val canShare: Boolean,
    val onShare: () -> Unit,
    val onSave: () -> Unit,
    val forwardEligibility: ForwardEligibility,
    val openForwardPayload: ForwardMessagePayload?,
    val forwardPickerVisible: Boolean,
    val reactionTallies: List<ReactionTally>,
    val quickReactionEmojis: List<String>,
    val recentEmojis: List<String>,
    val onEmojiUsed: (String) -> Unit,
    val onQuickReactionsSave: (List<String>) -> Unit,
)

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
    MessageBubbleActionMenu(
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
    val hasReports = inputs.hasReports
    val mediaReferences = inputs.mediaReferences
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
                            surfaces.emojiPickerOpen = false
                            surfaces.customizeReactionsOpen = true
                        }
                    },
            )
        }
    }
    if (surfaces.customizeReactionsOpen && !deleted) {
        val onQuickReactionsSave = inputs.onQuickReactionsSave
        ConfigureReactionsSheet(
            current = surfaces.configureReactionsDraft,
            onDismiss = { surfaces.customizeReactionsOpen = false },
            onApply = { choices ->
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
            senderAvatarUrl = appState.contactAvatarSource(record.sender),
            reactions = controller.reactions[record.messageIdHex].orEmpty(),
            recipients = messageDetailsRecipients(controller, appState, mine),
            attachmentLabels = mediaReferences.map { it.fileName.ifBlank { it.mediaType } },
            onDismissRequest = { surfaces.infoSheetOpen = false },
            onCopy = { value ->
                clipboard.copy(value)
            },
        )
    }
    if (inputs.forwardPickerVisible && openForwardPayload != null) {
        val onActionMenuOpenChange = actionInputs.onActionMenuOpenChange
        ForwardMessageSheet(
            origin = surfaces.forwardOrigin,
            appState = appState,
            payloads = listOf(openForwardPayload),
            sourceAccountRef = controller.boundAccountRef,
            originGroupIdHex = record.groupIdHex,
            onDismiss = {
                surfaces.forwardSheetOpen = false
                surfaces.forwardSnapshot = null
                onActionMenuOpenChange(false)
            },
        )
    }
    if (surfaces.deleteDialogOpen) {
        MessageBubbleDeleteConfirmation(
            surfaces = surfaces,
            capability = actionInputs.deleteCapability,
            mine = mine,
            senderDisplayName = appState.displayName(record.sender),
            actions = messageActions,
        )
    }
}
