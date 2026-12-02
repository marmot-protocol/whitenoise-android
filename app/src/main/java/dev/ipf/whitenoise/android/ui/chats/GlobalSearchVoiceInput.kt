package dev.ipf.whitenoise.android.ui.chats

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.speech.RecognizerIntent
import androidx.activity.result.ActivityResult
import androidx.activity.result.ActivityResultLauncher

/** Returns the trimmed first transcript when system recognition succeeds and the text is nonblank. */
internal fun globalSearchVoiceTranscript(result: ActivityResult): String? {
    if (result.resultCode != Activity.RESULT_OK) return null
    return result.data
        ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
        ?.firstOrNull()
        ?.trim()
        ?.takeIf { it.isNotBlank() }
}

/** Opens the system recognizer, which handles microphone access, or reports a missing handler. */
internal fun launchGlobalSearchVoiceInput(
    launcher: ActivityResultLauncher<Intent>,
    onUnavailable: () -> Unit,
) {
    val intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
            )
    try {
        launcher.launch(intent)
    } catch (_: ActivityNotFoundException) {
        onUnavailable()
    }
}
