package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.whitenoise.android.audio.tts.speakableProjectionFromDocument
import dev.ipf.whitenoise.android.audio.tts.speech.SpeechRole
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.ui.SpeakableTextProjection
import dev.ipf.whitenoise.android.ui.SpeakableTextProjectionSpan

/** Whether the long-press menu should offer Speak aloud for this bubble. */
internal fun messageBubbleCanSpeak(
    record: AppMessageRecordFfi,
    editedText: String?,
    deleted: Boolean,
    invalidated: Boolean,
    ttsCanOfferPlayback: Boolean,
): Boolean =
    !deleted &&
        !invalidated &&
        ttsCanOfferPlayback &&
        MessageProjector.canSpeak(
            record,
            editedText = editedText,
        )

/** Memoizes lazy literal-code eligibility while the action menu is open to avoid recomposition projections. */
@Composable
internal fun rememberCanSpeakCodeLiterally(
    menuExpanded: Boolean,
    deleted: Boolean,
    inputs: MessageBubbleOverlayInputs,
    focused: MessageBubbleFocusedContent,
    record: AppMessageRecordFfi,
): Boolean {
    val tts = inputs.ttsPresentation
    return remember(
        menuExpanded,
        deleted,
        inputs.canSpeakAloud,
        tts.speakableProjection,
        tts.speakableSourceText,
        focused.displayedMarkdownDocument,
        tts.editedMarkdownDocument,
        record.contentTokens,
        tts.usesStoredContentTokens,
    ) {
        menuExpanded && messageBubbleCanSpeakCodeLiterally(deleted, inputs, focused, record)
    }
}

/**
 * Whether the long-press menu should offer Read code literally, evaluated lazily when the menu opens.
 * Uses the same production Markdown projection and role gates as speech preparation so truncated
 * documents, beyond-budget code, and diagram-only blocks never advertise an unsupported literal mode.
 */
internal fun messageBubbleCanSpeakCodeLiterally(
    deleted: Boolean,
    inputs: MessageBubbleOverlayInputs,
    focused: MessageBubbleFocusedContent,
    record: AppMessageRecordFfi,
): Boolean {
    val tts = inputs.ttsPresentation
    return messageBubbleCanSpeakCodeLiterally(
        deleted = deleted,
        canSpeakAloud = inputs.canSpeakAloud,
        speakableProjection = tts.speakableProjection,
        sourceText = tts.speakableSourceText,
        displayedMarkdownDocument = focused.displayedMarkdownDocument,
        editedMarkdownDocument = tts.editedMarkdownDocument,
        storedMarkdownDocument = record.contentTokens,
        usesStoredContentTokens = tts.usesStoredContentTokens,
    )
}

/** Pure literal-code eligibility gate shared by menu wiring and unit tests. */
@Suppress("LongParameterList")
internal fun messageBubbleCanSpeakCodeLiterally(
    deleted: Boolean,
    canSpeakAloud: Boolean,
    speakableProjection: SpeakableTextProjection?,
    sourceText: String?,
    displayedMarkdownDocument: MarkdownDocumentFfi?,
    editedMarkdownDocument: MarkdownDocumentFfi?,
    storedMarkdownDocument: MarkdownDocumentFfi?,
    usesStoredContentTokens: Boolean,
): Boolean {
    if (deleted || !canSpeakAloud) return false
    val projection =
        speakableProjection
            ?: run {
                val source = sourceText?.takeIf(String::isNotBlank)
                val document =
                    displayedMarkdownDocument
                        ?: if (usesStoredContentTokens) storedMarkdownDocument else editedMarkdownDocument
                if (source != null && document != null) speakableProjectionFromDocument(source, document) else null
            }
    return projection?.hasLiteralSpeechRun() == true
}

/** Reports whether [SpeakableTextProjection] contains a surviving mapped non-blank literal-capable speech run. */
internal fun SpeakableTextProjection.hasLiteralSpeechRun(): Boolean {
    val mappedLeafIds =
        spans
            .asSequence()
            .filter { it.spokenEnd > it.spokenStart }
            .map(SpeakableTextProjectionSpan::leafId)
            .toSet()
    return speechRoles.any { (leafId, run) ->
        val isLiteralRole = run.role != SpeechRole.Prose && run.role != SpeechRole.Diagram
        isLiteralRole && leafId in mappedLeafIds && run.text.isNotBlank()
    }
}
