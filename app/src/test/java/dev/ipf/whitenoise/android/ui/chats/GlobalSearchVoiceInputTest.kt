package dev.ipf.whitenoise.android.ui.chats

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.speech.RecognizerIntent
import androidx.activity.result.ActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityOptionsCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class GlobalSearchVoiceInputTest {
    @Test
    fun usesOnlyTheFirstTranscriptAndTrimsIt() {
        val success = recognitionResult(Activity.RESULT_OK, listOf("  first query  ", "alternative"))
        val blank = recognitionResult(Activity.RESULT_OK, listOf("  ", "alternative"))

        assertEquals("first query", globalSearchVoiceTranscript(success))
        assertNull(globalSearchVoiceTranscript(blank))
    }

    @Test
    fun ignoresCancellationAndMissingTranscripts() {
        val canceled = recognitionResult(Activity.RESULT_CANCELED, listOf("old result"))
        val empty = recognitionResult(Activity.RESULT_OK, emptyList())

        assertNull(globalSearchVoiceTranscript(canceled))
        assertNull(globalSearchVoiceTranscript(empty))
        assertNull(globalSearchVoiceTranscript(ActivityResult(Activity.RESULT_OK, null)))
    }

    @Test
    fun launchesFreeFormSystemRecognition() {
        val launcher =
            TestVoiceLauncher { intent ->
                assertEquals(RecognizerIntent.ACTION_RECOGNIZE_SPEECH, intent.action)
                assertEquals(setOf(RecognizerIntent.EXTRA_LANGUAGE_MODEL), intent.extras?.keySet())
                assertEquals(
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
                    intent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL),
                )
            }

        launchGlobalSearchVoiceInput(launcher) { error("The recognizer was available") }
        assertEquals(1, launcher.launchCount)
    }

    @Test
    fun reportsOnlyAnUnavailableRecognizer() {
        var unavailable = 0
        val missing = TestVoiceLauncher { throw ActivityNotFoundException() }
        launchGlobalSearchVoiceInput(missing) { unavailable++ }
        assertEquals(1, unavailable)

        val failure = IllegalStateException("Launcher failed")
        val other = TestVoiceLauncher { throw failure }
        val thrown =
            assertThrows(IllegalStateException::class.java) {
                launchGlobalSearchVoiceInput(other) { unavailable++ }
            }

        assertSame(failure, thrown)
        assertEquals(1, unavailable)
    }

    private fun recognitionResult(
        resultCode: Int,
        transcripts: List<String>,
    ): ActivityResult =
        ActivityResult(
            resultCode,
            Intent().putStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS, ArrayList(transcripts)),
        )

    private class TestVoiceLauncher(
        private val onLaunch: (Intent) -> Unit,
    ) : ActivityResultLauncher<Intent>() {
        var launchCount = 0
            private set

        override val contract: ActivityResultContract<Intent, *> = ActivityResultContracts.StartActivityForResult()

        override fun launch(
            input: Intent,
            options: ActivityOptionsCompat?,
        ) {
            launchCount++
            onLaunch(input)
        }

        override fun unregister() = Unit
    }
}
