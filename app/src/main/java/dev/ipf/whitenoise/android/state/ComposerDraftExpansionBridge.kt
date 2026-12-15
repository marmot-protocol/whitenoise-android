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

    /** Restores a definite failure and publishes a revision so the mounted field rehydrates. */
    fun restoreAfterTerminalFailure(token: DraftSendClearToken) {
        draftWriter.runIfCurrent(token.accountRef, token.groupIdHex, token.generation) {
            sentPresentation.restore(token)
            token.recoveryDraft?.let { recovery ->
                draftStore.restoreSnapshot(token.accountRef, token.groupIdHex, recovery)
            }
            expansionRetention.onSendTerminalFailure(
                token.accountRef,
                token.groupIdHex,
                token.generation.value,
                token.composerExpansionRevision,
            )
            onDraftPresentationChanged(token.accountRef, token.groupIdHex, false)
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
        val current = if (keepAttachments) draftWriter.generation(accountRef, groupIdHex) else sentGeneration
        if (keepAttachments) {
            val ownsText = draftRepository.coordinated.isTextCurrent(accountRef, groupIdHex, sentGeneration)
            if (!ownsText) return
        }
        val cleanupGeneration =
            draftWriter.beginSuccessfulSendCleanup(accountRef, groupIdHex, current) {
                draftStore.set(accountRef, groupIdHex, TextFieldValue(""))
            } ?: return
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

    fun removeAccount(accountRef: String) = sentPresentation.removeAccount(accountRef)

    /** Flushes queued edits before the owning group removes its authoritative draft. */
    suspend fun deleteBeforeGroupRemoval(
        accountRef: String,
        groupIdHex: String,
    ): MessageDraftMutationResult {
        draftWriter.flush()
        return draftRepository.delete(accountRef, groupIdHex)
    }
}

internal const val COMPOSER_DRAFT_VERSION_PREFIX = "\u0001WN\u0001v1\u0001"

private const val FIELD_SEPARATOR = '\u001E'
private const val VERSIONED_DRAFT_FIELD_COUNT = 4

// v2 adds a leading drafted-at (unix seconds) field so the chat-list draft-sort
// timestamp survives a process restart alongside the draft text. v1 blobs still
// decode (drafted-at absent); every write now emits v2.
internal const val COMPOSER_DRAFT_V2_PREFIX = "\u0001WN\u0001v2\u0001"
private const val VERSIONED_DRAFT_V2_FIELD_COUNT = 5
private const val DRAFTED_AT_UNSTAMPED = -1L

/**
 * Restored composer draft: field value plus whether returning to the chat should
 * auto-focus the composer. Only drafts saved in [COMPOSER_DRAFT_VERSION_PREFIX]
 * format request focus; legacy raw-string drafts keep end-of-text selection
 * without raising the keyboard.
 */
data class ComposerDraftSnapshot(
    val textFieldValue: TextFieldValue,
    val focusOnRestore: Boolean,
    val draftedAtSeconds: Long? = null,
)

internal fun encodeComposerDraft(
    value: TextFieldValue,
    draftedAtSeconds: Long? = null,
): String {
    val text = value.text
    val selection = value.selection
    return buildString {
        append(COMPOSER_DRAFT_V2_PREFIX)
        append(draftedAtSeconds ?: DRAFTED_AT_UNSTAMPED)
        append(FIELD_SEPARATOR)
        append(selection.start)
        append(FIELD_SEPARATOR)
        append(selection.end)
        append(FIELD_SEPARATOR)
        append(text.length)
        append(FIELD_SEPARATOR)
        append(text)
    }
}

internal fun decodeComposerDraftStored(stored: String): ComposerDraftSnapshot =
    when {
        stored.startsWith(COMPOSER_DRAFT_V2_PREFIX) -> decodeVersionedComposerDraftV2(stored)
        stored.startsWith(COMPOSER_DRAFT_VERSION_PREFIX) -> decodeVersionedComposerDraft(stored)
        else -> legacyComposerDraftSnapshot(stored)
    }

/**
 * Decodes a value from the retired Android draft store for one-time MDK migration.
 * Raw legacy text remains valid, while malformed versioned blobs are dropped instead
 * of being copied into MDK as control-character-prefixed message text.
 */
internal fun decodeLegacyDraftForMigration(stored: String): String? {
    val decoded = decodeComposerDraftStored(stored)
    val isVersioned =
        stored.startsWith(COMPOSER_DRAFT_V2_PREFIX) ||
            stored.startsWith(COMPOSER_DRAFT_VERSION_PREFIX)
    return decoded.textFieldValue.text.takeUnless { isVersioned && !decoded.focusOnRestore }
}

private fun decodeVersionedComposerDraftV2(stored: String): ComposerDraftSnapshot {
    val body = stored.substring(COMPOSER_DRAFT_V2_PREFIX.length)
    val fields = body.split(FIELD_SEPARATOR, limit = VERSIONED_DRAFT_V2_FIELD_COUNT)
    val draftedAtRaw = fields.getOrNull(0)?.toLongOrNull()
    val selectionStart = fields.getOrNull(1)?.toIntOrNull()
    val selectionEnd = fields.getOrNull(2)?.toIntOrNull()
    val declaredLength = fields.getOrNull(3)?.toIntOrNull()
    val text = fields.getOrNull(4)
    return when {
        fields.size != VERSIONED_DRAFT_V2_FIELD_COUNT -> malformedComposerDraftSnapshot(stored)
        draftedAtRaw == null || selectionStart == null || selectionEnd == null || declaredLength == null ->
            malformedComposerDraftSnapshot(stored)
        text == null || declaredLength != text.length -> malformedComposerDraftSnapshot(stored)
        else ->
            ComposerDraftSnapshot(
                textFieldValue =
                    TextFieldValue(
                        text = text,
                        selection = clampComposerDraftSelection(text, selectionStart, selectionEnd),
                    ),
                focusOnRestore = true,
                draftedAtSeconds = draftedAtRaw.takeIf { it >= 0 },
            )
    }
}

private fun decodeVersionedComposerDraft(stored: String): ComposerDraftSnapshot {
    val body = stored.substring(COMPOSER_DRAFT_VERSION_PREFIX.length)
    val fields = body.split(FIELD_SEPARATOR, limit = VERSIONED_DRAFT_FIELD_COUNT)
    val selectionStart = fields.getOrNull(0)?.toIntOrNull()
    val selectionEnd = fields.getOrNull(1)?.toIntOrNull()
    val declaredLength = fields.getOrNull(2)?.toIntOrNull()
    val text = fields.getOrNull(3)
    return when {
        fields.size != VERSIONED_DRAFT_FIELD_COUNT -> malformedComposerDraftSnapshot(stored)
        selectionStart == null ||
            selectionEnd == null ||
            declaredLength == null -> malformedComposerDraftSnapshot(stored)
        text == null || declaredLength != text.length -> malformedComposerDraftSnapshot(stored)
        else ->
            ComposerDraftSnapshot(
                textFieldValue =
                    TextFieldValue(
                        text = text,
                        selection = clampComposerDraftSelection(text, selectionStart, selectionEnd),
                    ),
                focusOnRestore = true,
            )
    }
}

internal fun shouldFocusComposerOnDraftRestore(snapshot: ComposerDraftSnapshot?): Boolean =
    snapshot?.focusOnRestore == true && snapshot.textFieldValue.text.isNotBlank()

private fun legacyComposerDraftSnapshot(stored: String): ComposerDraftSnapshot {
    val selection = TextRange(stored.length)
    return ComposerDraftSnapshot(
        textFieldValue = TextFieldValue(text = stored, selection = selection),
        focusOnRestore = false,
    )
}

private fun malformedComposerDraftSnapshot(stored: String): ComposerDraftSnapshot {
    val selection = TextRange(stored.length)
    return ComposerDraftSnapshot(
        textFieldValue = TextFieldValue(text = stored, selection = selection),
        focusOnRestore = false,
    )
}

private fun clampComposerDraftSelection(
    text: String,
    start: Int,
    end: Int,
): TextRange {
    val length = text.length
    val safeStart = start.coerceIn(0, length)
    val safeEnd = end.coerceIn(0, length)
    return TextRange(start = safeStart, end = safeEnd)
}
