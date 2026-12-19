package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.runtime.MutableState
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.core.EditState
import dev.ipf.whitenoise.android.core.ForwardEligibility
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.core.ReactionTally
import dev.ipf.whitenoise.android.translation.ConversationTranslationSession
import dev.ipf.whitenoise.android.translation.TranslationPreferences
import dev.ipf.whitenoise.android.translation.TranslationSource
import dev.ipf.whitenoise.android.ui.conversation.media.AudioTranscriptionToggleState
import dev.ipf.whitenoise.android.ui.conversation.media.VoiceTranscriptionScope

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
    val forwardOverlay: MessageBubbleForwardOverlayState,
    val reactionTallies: List<ReactionTally>,
    val quickReactionEmojis: List<String>,
    val recentEmojis: List<String>,
    val onEmojiUsed: (String) -> Unit,
    val onQuickReactionsSave: (List<String>) -> Unit,
) {
    val forwardEligibility: ForwardEligibility? get() = forwardOverlay.eligibility
    val openForwardPayload: ForwardMessagePayload? get() = forwardOverlay.openPayload
    val forwardPickerVisible: Boolean get() = forwardOverlay.pickerVisible
    val forwardConfirmEnabled: Boolean get() = forwardOverlay.confirmEnabled
    val canConfirmForward: () -> Boolean get() = forwardOverlay.canConfirm
}
