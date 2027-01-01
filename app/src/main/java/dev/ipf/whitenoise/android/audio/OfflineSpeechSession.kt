package dev.ipf.whitenoise.android.audio

import android.content.Context
import android.content.Intent
import android.speech.SpeechRecognizer

/**
 * What only the verified offline provider gets from one recognition session: preferred words on the way out, and
 * the question why it failed on the way back. Sessions with any other provider have none.
 *
 * Every call belongs on the main thread.
 */
internal class OfflineSpeechSession(
    private val context: Context,
    private val preferredWords: () -> ArrayList<String>,
    private val requests: OfflineSpeechRequests = OfflineSpeechRequests.process,
) {
    private var request: OfflineSpeechRequest? = null
    private var question: ConversationDictationTimeoutHandle? = null

    /** Opens this session's one request and returns [intent] with the preferred words it may carry. */
    fun outgoing(intent: Intent): Intent {
        request = requests.begin()
        return intent.withPreferredWords(preferredWords())
    }

    /**
     * Asks at once why the request failed with [errorCode], since the provider keeps only the latest failure.
     *
     * The answer waits in the returned object until the session is ready to report it.
     */
    fun explain(errorCode: Int): OfflineSpeechExplanation {
        val fallback = errorCode.toOfflineDictationFailure()
        val explanation = OfflineSpeechExplanation(fallback)
        val failed = request
        if (failed == null) {
            explanation.settle(null)
        } else {
            question = askOfflineSpeechFailureReason(context, failed, errorCode, explanation::settle)
        }
        return explanation
    }

    /** Closes the request and drops an answer that is still on its way. */
    fun close() {
        question?.cancel()
        question = null
        request?.let(requests::end)
        request = null
    }
}

/** The failure to report for one provider error, known either at once or within the lookup's bounded time. */
internal class OfflineSpeechExplanation(
    val fallback: ConversationDictationFailure,
) {
    private var settled: ConversationDictationFailure? = null
    private var waiting: ((ConversationDictationFailure) -> Unit)? = null

    /** Takes the provider's reason, or null to keep Android's own error. */
    fun settle(reason: OfflineSpeechFailureReason?) {
        val failure = reason?.dictationFailure ?: fallback
        settled = failure
        waiting?.also { waiting = null }?.invoke(failure)
    }

    /** Calls [onFailure] now when the answer is in, or as soon as it arrives, in place of any earlier waiter. */
    fun whenSettled(onFailure: (ConversationDictationFailure) -> Unit) {
        val failure = settled
        if (failure == null) waiting = onFailure else onFailure(failure)
    }
}

/** An error the verified provider sends for one documented cause names that cause without a further question. */
private fun Int.toOfflineDictationFailure(): ConversationDictationFailure =
    if (this == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED) {
        ConversationDictationFailure.SpeechLanguageUnsupported
    } else {
        toConversationDictationFailure()
    }
