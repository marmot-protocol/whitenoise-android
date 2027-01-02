package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.input.TextFieldValue

/** Owns the completed text and conditional draft writes for its captured origin. */
internal class ConversationDictationCompletionOwner(
    private val readDraft: (ConversationDictationTarget) -> ConversationDictationDraftSnapshot?,
    private val writeDraft: (ConversationDictationTarget, Long, TextFieldValue) -> Long?,
    private val completionWrite: (
        (ConversationDictationTarget, Long, TextFieldValue) -> ConversationDictationDraftWrite
    )? = null,
) {
    internal enum class PasteResult { Accepted, Retained, DeferredByHost, Superseded, Abandoned }

    internal data class DraftOperation(
        val sessionId: Long,
        val target: ConversationDictationTarget,
        val text: String,
        val attempts: Int,
        val currentSessionId: () -> Long?,
        val validate: () -> ConversationDictationTargetValidation,
    )

    private data class DeferredWrite(
        val operation: DraftOperation,
        val revision: Long,
        val value: TextFieldValue,
    )

    private var deferredWrite: DeferredWrite? = null

    /** Retries the exact refused draft revision, even if a deleted reply left it attached to the chat alone. */
    fun retryDeferred(
        sessionId: Long,
        target: ConversationDictationTarget,
        validateWithoutReply: (() -> ConversationDictationTargetValidation)? = null,
    ): PasteResult =
        try {
            val pending = deferredWrite
            val original = pending?.operation
            when {
                pending == null || original == null -> PasteResult.Retained
                original.sessionId != sessionId || original.currentSessionId() != sessionId -> PasteResult.Abandoned
                original.target == target -> retryCapturedDraft(pending)
                validateWithoutReply != null &&
                    original.target.editingMessageId == null &&
                    original.target.replyToMessageIdHex != null &&
                    original.target.withoutReply() == target -> {
                    val operation = original.copy(target = target, validate = validateWithoutReply)
                    retryCapturedDraft(pending.copy(operation = operation))
                }
                else -> PasteResult.Abandoned
            }
        } catch (_: Throwable) {
            // Keep the captured text without rebasing or making a second recovery write.
            PasteResult.Retained
        }

    /** Repeats a deferred write only while its target exists and the text it was built on is unchanged. */
    private fun retryCapturedDraft(pending: DeferredWrite): PasteResult =
        when (pending.operation.validate()) {
            ConversationDictationTargetValidation.Indeterminate -> PasteResult.DeferredByHost
            ConversationDictationTargetValidation.DefinitelyRemoved -> PasteResult.Retained
            ConversationDictationTargetValidation.Available -> {
                if (readDraft(pending.operation.target)?.revision != pending.revision) {
                    PasteResult.Superseded
                } else {
                    when (writeCompletionDraft(pending.operation, pending.revision, pending.value)) {
                        is ConversationDictationDraftWrite.Written -> PasteResult.Accepted
                        ConversationDictationDraftWrite.DeferredByHost -> PasteResult.DeferredByHost
                        ConversationDictationDraftWrite.Refused -> PasteResult.Retained
                    }
                }
            }
        }

    var draftRecovery = ConversationDictationDraftRecovery(readDraft, writeDraft)
        private set
    val intent = ConversationDictationCompletionIntent()
    var detachedReplyDeleted = false
    var replyDeleted = false
    var transcript = ""
        private set
    val validation = ConversationDictationCompletionValidationOwner()
    val dispatch = ConversationDictationCompletionDispatchOwner { draftRecovery }

    fun parkDraftRecovery(): ConversationDictationDraftRecovery =
        draftRecovery.also { draftRecovery = ConversationDictationDraftRecovery(readDraft, writeDraft) }

    fun restoreDraftRecovery(parked: ConversationDictationDraftRecovery) {
        draftRecovery = parked
    }

    fun recordTranscript(text: String) {
        transcript = text
    }

    /** Recognition teardown retires validation and an unadmitted send. */
    fun reset() {
        deferredWrite = null
        validation.reset()
        dispatch.reset()
        detachedReplyDeleted = false
        replyDeleted = false
        transcript = ""
        intent.reset()
    }

    /** Applies the captured insertion or appends to a concurrent edit using conditional draft writes. */
    fun paste(operation: DraftOperation): PasteResult =
        runDraftAttempts(
            operation = operation,
            fallback = { appendLatest(operation) },
        ) { current ->
            val merge =
                mergeConversationDictationTranscript(
                    operation.target.capturedDraft,
                    current.value,
                    operation.text,
                )
            when (merge) {
                is ConversationDictationMerge.Applied -> merge.value
                ConversationDictationMerge.NeedsAppendFallback -> null
            }
        }

    /** Prefers the host's completing write, which may be deferred, over a plain one. */
    private fun writeCompletionDraft(
        operation: DraftOperation,
        revision: Long,
        value: TextFieldValue,
    ): ConversationDictationDraftWrite {
        val target = operation.target
        val result =
            completionWrite?.invoke(target, revision, value)
                ?: writeDraft(target, revision, value)
                    ?.let(ConversationDictationDraftWrite::Written)
                ?: ConversationDictationDraftWrite.Refused
        if (result == ConversationDictationDraftWrite.DeferredByHost) {
            deferredWrite = DeferredWrite(operation, revision, value)
        }
        if (result is ConversationDictationDraftWrite.Written) deferredWrite = null
        return result
    }

    /** Appends the transcript to the latest draft, retaining it when no write lands. */
    fun appendLatest(operation: DraftOperation): PasteResult =
        runDraftAttempts(
            operation = operation,
            fallback = { PasteResult.Retained },
        ) { current ->
            appendConversationDictationTranscript(current.value, operation.text)
        }

    /** Retries the draft merge until it settles, the session changes, or attempts run out. */
    private fun runDraftAttempts(
        operation: DraftOperation,
        fallback: () -> PasteResult,
        mergedValue: (ConversationDictationDraftSnapshot) -> TextFieldValue?,
    ): PasteResult {
        var result: PasteResult? = null
        var remaining = operation.attempts
        while (remaining > 0 && result == null) {
            remaining -= 1
            if (operation.currentSessionId() != operation.sessionId) {
                result = PasteResult.Abandoned
            } else if (operation.validate() != ConversationDictationTargetValidation.Available) {
                result = PasteResult.Retained
            } else {
                val current = readDraft(operation.target)
                val merged = current?.let(mergedValue)
                result =
                    when {
                        current == null -> PasteResult.Retained
                        merged == null -> fallback()
                        else -> attemptWrite(operation, current.revision, merged)
                    }
            }
        }
        return result ?: fallback()
    }

    /** Writes one merged draft revision; null means the host refused it and another attempt may run. */
    private fun attemptWrite(
        operation: DraftOperation,
        revision: Long,
        value: TextFieldValue,
    ): PasteResult? =
        try {
            when (writeCompletionDraft(operation, revision, value)) {
                is ConversationDictationDraftWrite.Written -> PasteResult.Accepted
                ConversationDictationDraftWrite.DeferredByHost -> PasteResult.DeferredByHost
                ConversationDictationDraftWrite.Refused -> null
            }
        } catch (_: Throwable) {
            PasteResult.Retained
        }
}
