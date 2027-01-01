package dev.ipf.whitenoise.android.state

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.marmotkit.SelectedChatPreviewFfi
import dev.ipf.whitenoise.android.media.editor.CoalescingMessageDraftWriter
import dev.ipf.whitenoise.android.media.editor.MessageDraftConditionalDeleteResult
import dev.ipf.whitenoise.android.media.editor.MessageDraftGeneration
import dev.ipf.whitenoise.android.media.editor.MessageDraftMutationResult
import dev.ipf.whitenoise.android.media.editor.MessageDraftRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Keeps Android's composer geometry transaction aligned with the MDK-owned
 * draft transaction without putting UI state in the protocol repository.
 */
@Suppress("LongParameterList") // Every collaborator owns one distinct side of the draft/geometry transaction.
internal class ComposerDraftExpansionBridge(
    private val draftWriter: CoalescingMessageDraftWriter,
    private val draftStore: DraftStore,
    private val draftRepository: MessageDraftRepository,
    private val expansionRetention: ComposerExpansionStateRetention,
    private val scope: CoroutineScope,
    private val onDraftPresentationChanged: (
        accountRef: String,
        groupIdHex: String,
        nativeDraftConsumed: Boolean,
    ) -> Unit,
    private val onCleanupFailure: (groupIdHex: String, cause: Throwable) -> Unit,
) {
    internal val sentPresentation = SentComposerDraftPresentation()

    /** The edited translations that belong to these drafts. */
    internal val translations = ComposerTranslationDrafts()

    /** Waits until every keystroke already accepted for one draft has been written to MDK or superseded. */
    val flushText: suspend (accountRef: String, groupIdHex: String) -> Unit = draftWriter::flush

    /** Stores editor presentation and advances the stale-send fence only for changed text. */
    fun setDraft(
        accountRef: String,
        groupIdHex: String,
        value: TextFieldValue,
        textChanged: Boolean? = null,
    ) {
        val currentDraft = draftStore.getDraft(accountRef, groupIdHex)
        // The mounted editor knows whether raw text changed, including whitespace
        // omitted by DraftStore. Other producers retain the cached-text comparison.
        val currentText = currentDraft?.textFieldValue?.text.orEmpty()
        val changed = textChanged ?: (currentText != value.text)
        if (!changed && (currentDraft == null || currentText != value.text)) return
        draftStore.set(accountRef, groupIdHex, value)
        if (!changed) return
        val generation = draftWriter.submit(accountRef, groupIdHex, value.text)
        sentPresentation.onDraftChanged(accountRef, groupIdHex, generation, value.text)
        expansionRetention.onDraftGenerationAdvanced(accountRef, groupIdHex, generation.value)
    }

    /** Applies a delayed producer only while both draft and geometry still share its generation. */
    fun setDraftIfCurrent(
        accountRef: String,
        groupIdHex: String,
        expectedRevision: Long,
        value: TextFieldValue,
    ): Boolean = writeDraftIfCurrent(accountRef, groupIdHex, expectedRevision, value) != null

    /** Returns this write's own generation, never a later sample owned by another producer. */
    fun writeDraftIfCurrent(
        accountRef: String,
        groupIdHex: String,
        expectedRevision: Long,
        value: TextFieldValue,
    ): Long? {
        val generation =
            draftWriter.submitIfCurrent(
                accountRef = accountRef,
                groupIdHex = groupIdHex,
                expected = MessageDraftGeneration(expectedRevision),
                content = value.text,
            ) ?: return null
        draftStore.set(accountRef, groupIdHex, value)
        sentPresentation.onDraftChanged(accountRef, groupIdHex, generation, value.text)
        expansionRetention.onDraftGenerationAdvanced(accountRef, groupIdHex, generation.value)
        return generation.value
    }

    /** Returns the generation an explicit resize must capture for this exact draft owner. */
    fun generation(
        accountRef: String,
        groupIdHex: String,
    ): Long = draftWriter.generation(accountRef, groupIdHex).value

    /** Captures draft recovery and UI revision as one account/conversation send token. */
    fun captureForSend(
        accountRef: String?,
        groupIdHex: String,
    ): DraftSendClearToken? =
        accountRef?.let { owner ->
            val generation = draftWriter.generation(owner, groupIdHex)
            expansionRetention.onDraftGenerationAdvanced(owner, groupIdHex, generation.value)
            DraftSendClearToken(
                accountRef = owner,
                groupIdHex = groupIdHex,
                generation = generation,
                recoveryDraft = draftStore.getDraft(owner, groupIdHex),
                composerExpansionRevision = expansionRetention.revisionFor(owner, groupIdHex),
                translationEdit = translations.of(owner, groupIdHex).edit,
            )
        }

    /** Optimistically hides only the draft and geometry captured by [token]. */
    fun hideForPendingSend(token: DraftSendClearToken): Boolean {
        val claimed =
            draftWriter.beginPendingSendPresentation(token.accountRef, token.groupIdHex, token.generation) {
                if (token.recoveryDraft != null) {
                    draftStore.hideForPendingSend(token.accountRef, token.groupIdHex)
                }
            }
        if (claimed) {
            sentPresentation.hide(token)
            expansionRetention.onSendAccepted(
                token.accountRef,
                token.groupIdHex,
                token.generation.value,
                token.composerExpansionRevision,
            )
        }
        return claimed
    }

    /** Restores a definite failure and returns the draft token that a later Retry may clear. */
    fun restoreAfterTerminalFailure(
        token: DraftSendClearToken,
        dictationText: String? = null,
    ): DraftSendClearToken {
        val accountRef = token.accountRef
        val groupIdHex = token.groupIdHex

        fun restorePresentation() {
            sentPresentation.restore(token)
            val recovered = token.recoveryDraft
            val original = dictationText ?: recovered?.textFieldValue?.text.orEmpty()
            translations.of(accountRef, groupIdHex).refuse(token.translationEdit, original)
            if (dictationText == null && recovered != null) {
                draftStore.restoreSnapshot(accountRef, groupIdHex, recovered)
            }
            expansionRetention.onSendTerminalFailure(
                accountRef,
                groupIdHex,
                token.generation.value,
                token.composerExpansionRevision,
            )
        }

        return if (dictationText == null) {
            draftWriter.runIfCurrent(accountRef, groupIdHex, token.generation) {
                restorePresentation()
                onDraftPresentationChanged(accountRef, groupIdHex, false)
            }
            token
        } else {
            val generation =
                draftWriter.submitIfTextCurrent(accountRef, groupIdHex, token.generation, dictationText) ?: return token
            restorePresentation()
            draftStore.set(accountRef, groupIdHex, TextFieldValue(dictationText, TextRange(dictationText.length)))
            sentPresentation.onDraftChanged(accountRef, groupIdHex, generation, dictationText)
            expansionRetention.onDraftGenerationAdvanced(accountRef, groupIdHex, generation.value)
            onDraftPresentationChanged(accountRef, groupIdHex, false)
            token.copy(generation = generation, recoveryDraft = draftStore.getDraft(accountRef, groupIdHex))
        }
    }

    /**
     * Evicts only the accepted generation, then clears its native draft asynchronously. Text-only cleanup
     * preserves unsent files and still completes the same send presentation and expansion lifecycle.
     */
    fun clearAfterDurableAcceptance(
        token: DraftSendClearToken,
        keepAttachments: Boolean = false,
    ) {
        val accountRef = token.accountRef
        val groupIdHex = token.groupIdHex
        val sentGeneration = token.generation
        val translation = translations.of(accountRef, groupIdHex)
        translation.settle(token.translationEdit, clearsDraft = false)
        val current = if (keepAttachments) draftWriter.generation(accountRef, groupIdHex) else sentGeneration
        if (keepAttachments) {
            val ownsText = draftRepository.coordinated.isTextCurrent(accountRef, groupIdHex, sentGeneration)
            if (!ownsText) return
        }
        val cleanupGeneration =
            draftWriter.beginSuccessfulSendCleanup(accountRef, groupIdHex, current) {
                draftStore.set(accountRef, groupIdHex, TextFieldValue(""))
            } ?: return
        translation.settle(token.translationEdit, clearsDraft = true)
        sentPresentation.hide(token, cleanupGeneration, accepted = true)
        expansionRetention.onSendDurablyAccepted(
            accountRef,
            groupIdHex,
            sentGeneration.value,
            token.composerExpansionRevision,
        )
        scope.launch {
            val deletion = draftWriter.deleteIfCurrent(accountRef, groupIdHex, cleanupGeneration, keepAttachments)
            when (deletion) {
                is MessageDraftConditionalDeleteResult.Applied -> {
                    when (val result = deletion.result) {
                        is MessageDraftMutationResult.Success -> {
                            draftWriter.runIfCurrent(accountRef, groupIdHex, cleanupGeneration) {
                                draftStore.replaceFromAuthoritative(accountRef, groupIdHex, null, null)
                            }
                            // The native draft is now authoritative for any composer that
                            // reopened while this send's cleanup was still running.
                            onDraftPresentationChanged(accountRef, groupIdHex, true)
                        }
                        is MessageDraftMutationResult.Failure -> onCleanupFailure(groupIdHex, result.cause)
                        else -> Unit
                    }
                }
                MessageDraftConditionalDeleteResult.Superseded -> Unit
            }
        }
    }

    /** Keeps native draft selection behind the same account/group/generation fence as the composer. */
    fun selectedPreview(
        accountRef: String,
        groupIdHex: String,
        nativePreview: SelectedChatPreviewFfi?,
        hasOptimisticSendPreview: Boolean = false,
    ): SelectedChatPreviewFfi? =
        sentPresentation.selectedPreview(
            accountRef,
            groupIdHex,
            draftWriter.generation(accountRef, groupIdHex),
            draftStore.get(accountRef, groupIdHex),
            if (hasOptimisticSendPreview && nativePreview == SelectedChatPreviewFfi.Empty) {
                SelectedChatPreviewFfi.Message
            } else {
                nativePreview
            },
        )

    /** Forgets what this process keeps of [accountRef]'s drafts. */
    fun removeAccount(accountRef: String) {
        sentPresentation.removeAccount(accountRef)
        translations.removeAccount(accountRef)
    }

    /** Flushes queued edits before the owning group removes its authoritative draft. */
    suspend fun deleteBeforeGroupRemoval(
        accountRef: String,
        groupIdHex: String,
    ): MessageDraftMutationResult {
        draftWriter.flush()
        translations.clear(accountRef, groupIdHex)
        return draftRepository.delete(accountRef, groupIdHex)
    }
}
