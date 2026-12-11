package dev.ipf.whitenoise.android.audio

import android.app.Activity
import android.content.Intent
import android.speech.RecognizerIntent
import dev.ipf.whitenoise.android.readableInboundIntent

/**
 * Guards an untrusted external speech-recognition result [Intent] with [readableInboundIntent]
 * before reading [RecognizerIntent.EXTRA_RESULTS], treating unreadable or missing results as
 * cancelled so a malicious provider cannot crash the main thread with a BadParcelableException.
 */
internal fun deliverDictationProviderActivityResult(
    dictation: ConversationDictationController,
    resultCode: Int,
    data: Intent?,
    requestId: Long,
) {
    val safeData = readableInboundIntent(data)
    if (resultCode == Activity.RESULT_OK && safeData != null) {
        dictation.onProviderActivityResult(
            safeData.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull(),
            requestId,
        )
    } else {
        dictation.onProviderActivityCancelled(requestId)
    }
}
