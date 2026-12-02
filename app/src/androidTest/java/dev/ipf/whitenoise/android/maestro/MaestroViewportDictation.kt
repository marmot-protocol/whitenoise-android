package dev.ipf.whitenoise.android.maestro

import android.content.Context
import android.os.Handler
import android.os.Looper
import dev.ipf.whitenoise.android.audio.ConversationDictationController
import dev.ipf.whitenoise.android.audio.ConversationDictationForegroundService
import dev.ipf.whitenoise.android.audio.ConversationDictationPlatform
import dev.ipf.whitenoise.android.audio.ConversationDictationRecognitionListener
import dev.ipf.whitenoise.android.audio.ConversationDictationRecognitionSession
import dev.ipf.whitenoise.android.audio.ConversationDictationServiceHost
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState

/** Replaces speech input for the disposable viewport replay and preserves real send and foreground owners. */
internal fun installMaestroViewportRecognizer(context: Context, app: WhiteNoiseAppState): () -> Unit {
    check(context.packageName == MaestroFixtureRunner.FIXTURE_PACKAGE)
    check(
        context
            .getSharedPreferences(ConversationDictationController.PREFERENCES_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(ConversationDictationController.DISCLOSURE_ACCEPTED_KEY, true)
            .commit(),
    )
    val original = ConversationDictationForegroundService.hostResolver
    ConversationDictationController.viewportFixturePlatform = MaestroViewportDictationPlatform()
    ConversationDictationForegroundService.hostResolver = {
        app.initializedConversationDictation()?.let { controller ->
            object : ConversationDictationServiceHost {
                override val conversationDictation = controller
                override val notificationSendAllowed: Boolean
                    get() = app.appLock.notificationActionsAllowed
            }
        }
    }
    return {
        ConversationDictationForegroundService.hostResolver = original
        ConversationDictationController.viewportFixturePlatform = null
    }
}

private class MaestroViewportDictationPlatform : ConversationDictationPlatform {
    override fun hasRecordAudioPermission(): Boolean = true

    override fun recognitionAvailable(): Boolean = true

    override fun createSession(listener: ConversationDictationRecognitionListener): ConversationDictationRecognitionSession =
        object : ConversationDictationRecognitionSession {
            private val main = Handler(Looper.getMainLooper())
            private val ready = Runnable {
                listener.onReady()
                listener.onBeginningOfSpeech()
            }
            private val result = Runnable { listener.onResult("Maestro verified send") }

            override fun start() {
                main.post(ready)
            }

            override fun stop() {
                main.postDelayed(result, 75)
            }

            override fun cancel() = destroy()

            override fun destroy() {
                main.removeCallbacks(ready)
                main.removeCallbacks(result)
            }
        }
}
