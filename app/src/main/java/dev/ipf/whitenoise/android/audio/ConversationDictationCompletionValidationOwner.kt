package dev.ipf.whitenoise.android.audio

import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.withTimeoutOrNull

/** Owns a pending target-validation answer; late completions cannot outlive its token. */
internal class ConversationDictationCompletionValidationOwner {
    var validatingSessionId: Long? = null
        private set
    private var validationToken: Any? = null
    private var recoveryTranscript: String? = null

    fun beginValidation(
        sessionId: Long,
        recoveryTranscript: String? = null,
    ): Any? {
        if (validatingSessionId == sessionId) return null
        validatingSessionId = sessionId
        this.recoveryTranscript = recoveryTranscript
        return Any().also { validationToken = it }
    }

    fun validationInProgress(sessionId: Long): Boolean = validatingSessionId == sessionId

    /** Words kept for recovery while membership is pending, separate from a completed transcript ready for delivery. */
    fun recoveryWords(sessionId: Long?): String? = recoveryTranscript.takeIf { validatingSessionId == sessionId }

    fun finishValidation(token: Any): Boolean {
        if (validationToken !== token) return false
        reset()
        return true
    }

    fun reset() {
        validatingSessionId = null
        validationToken = null
        recoveryTranscript = null
    }

    /** An unavailable MDK answer remains indeterminate, preserving the original target. */
    suspend fun validate(
        timeoutMillis: Long,
        validator: suspend (String, String) -> ConversationDictationTargetValidation,
        target: ConversationDictationTarget,
    ): ConversationDictationTargetValidation =
        runCatchingCancellable {
            withTimeoutOrNull(timeoutMillis) { validator(target.accountRef, target.groupIdHex) }
                ?: ConversationDictationTargetValidation.Indeterminate
        }.getOrDefault(ConversationDictationTargetValidation.Indeterminate)
}
