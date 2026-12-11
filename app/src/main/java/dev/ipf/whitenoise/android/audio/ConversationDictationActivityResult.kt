package dev.ipf.whitenoise.android.audio

import android.app.Activity
import android.content.Intent
import android.speech.RecognizerIntent
import dev.ipf.whitenoise.android.readableInboundIntent

/**
 * Guards an untrusted external speech-recognition result [Intent] with [readableInboundIntent]
 * before reading [RecognizerIntent.EXTRA_RESULTS], cancelling only when a non-null result cannot
 * be unparcelled while preserving `RESULT_OK` with null data as a no-speech result.
 */
internal fun deliverDictationProviderActivityResult(
    dictation: ConversationDictationController,
    resultCode: Int,
    data: Intent?,
    requestId: Long,
) {
    val safeData = readableInboundIntent(data)
    val unreadable = data != null && safeData == null
    if (resultCode == Activity.RESULT_OK && !unreadable) {
        dictation.onProviderActivityResult(
            safeData?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull(),
            requestId,
        )
    } else {
        dictation.onProviderActivityCancelled(requestId)
    }
}
