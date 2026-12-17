package dev.ipf.whitenoise.android.audio.tts

import android.content.Intent
import android.os.Looper
import android.speech.tts.TextToSpeech
import dev.ipf.whitenoise.android.notifications.QueuedStartShadowService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.Locale

/** Verifies [TtsPlaybackForegroundService] App Lock gating across words, sentences, and window replacements. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [QueuedStartShadowService::class])
class TtsPlaybackForegroundServiceAppLockTest {
    /** Restores the production host resolver after each test. */
    @After
    fun restoreResolver() {
        TtsPlaybackForegroundService.hostResolver = defaultResolver
    }

    /** Intra-sentence word ranges skip App Lock re-checks while sentence transitions still enforce expiry. */
    @Test
    fun wordProgressSkipsAppLockCheckWhileSentenceTransitionEnforcesExpiry() {
        val engine = BoundaryEngine()
        val controller = TtsController(TtsPlaybackForegroundServiceTest.GrantedFocus(), maxChunkLength = 4_000)
        controller.attachEngine(engine)
        var appLockAllowed = true
        var boundaryChecks = 0
        var stops = 0
        val host =
            object : TtsPlaybackSessionHost {
                override val controller: TtsController get() = controller

                override fun nextSentence() = Unit

                override fun previousSentence() = Unit

                override fun stopSession() {
                    stops += 1
                    controller.stop()
                }

                override fun enforceAppLockBoundary(): Boolean {
                    boundaryChecks += 1
                    if (!appLockAllowed) {
                        stopSession()
                        return false
                    }
                    return true
                }
            }
        TtsPlaybackForegroundService.hostResolver = { host }
        check(controller.speak("One two three. Four five six.", Locale.US))

        val lifecycle = Robolectric.buildService(TtsPlaybackForegroundService::class.java).create()
        val service = lifecycle.get()
        service.onStartCommand(Intent(RuntimeEnvironment.getApplication(), service::class.java), 0, 1)
        shadowOf(Looper.getMainLooper()).idle()
        val checksAfterStart = boundaryChecks

        // Word updates within the same chunk must not re-invoke enforceAppLockBoundary().
        engine.range(index = 0, start = 0, end = 3)
        engine.range(index = 0, start = 4, end = 7)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(checksAfterStart, boundaryChecks)

        // Advancing to the next sentence must re-evaluate App Lock and stop an expired session.
        appLockAllowed = false
        engine.complete(index = 0)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(checksAfterStart + 1, boundaryChecks)
        assertEquals(1, stops)
        assertTrue(controller.state.value is TtsState.Idle)
        lifecycle.destroy()
    }

    /** Window replacement landing on `(0, 0)` bumps progress generation and still enforces App Lock. */
    @Test
    fun windowReplacementAtOriginStillEnforcesAppLockBoundary() {
        val engine = BoundaryEngine()
        val controller = TtsController(TtsPlaybackForegroundServiceTest.GrantedFocus(), maxChunkLength = 4_000)
        controller.attachEngine(engine)
        var appLockAllowed = true
        var boundaryChecks = 0
        val host =
            object : TtsPlaybackSessionHost {
                override val controller: TtsController get() = controller

                override fun nextSentence() = Unit

                override fun previousSentence() = Unit

                override fun stopSession() {
                    controller.stop()
                }

                override fun enforceAppLockBoundary(): Boolean {
                    boundaryChecks += 1
                    if (!appLockAllowed) {
                        stopSession()
                        return false
                    }
                    return true
                }
            }
        TtsPlaybackForegroundService.hostResolver = { host }
        val first = TtsSpeakableEntry("alice", "Alice", "Initial.", messageIdHex = "m2", timelineAt = 2uL)
        check(controller.speak(listOf(first), Locale.US))

        val lifecycle = Robolectric.buildService(TtsPlaybackForegroundService::class.java).create()
        val service = lifecycle.get()
        service.onStartCommand(Intent(RuntimeEnvironment.getApplication(), service::class.java), 0, 1)
        shadowOf(Looper.getMainLooper()).idle()
        val checksAfterStart = boundaryChecks

        // Extend older so the target lands at (messageIndex = 0, chunkIndex = 0) with a new progress generation.
        appLockAllowed = false
        val older = TtsSpeakableEntry("bob", "Bob", "Older.", messageIdHex = "m1", timelineAt = 1uL)
        assertTrue(
            controller.extendReadAloudWindow(
                TtsHistoryDirection.Older,
                listOf(older),
                "m1",
                TtsWindowSentenceTarget.First,
            ),
        )
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(checksAfterStart + 1, boundaryChecks)
        assertTrue(controller.state.value is TtsState.Idle)
        lifecycle.destroy()
    }

    private class BoundaryEngine : TtsSpeechEngine {
        private var doneCallback: ((String?) -> Unit)? = null
        private var rangeCallback: ((String?, Int, Int, Int) -> Unit)? = null
        private val spoken = mutableListOf<String>()

        override fun setLanguage(locale: Locale): Int = TextToSpeech.LANG_AVAILABLE

        override fun setSpeechRate(rate: Float) = Unit

        override fun setCallbacks(
            onStart: (String?) -> Unit,
            onDone: (String?) -> Unit,
            onError: (String?, Int) -> Unit,
            onRangeStart: (String?, Int, Int, Int) -> Unit,
            onStop: (String?, Boolean) -> Unit,
        ) {
            doneCallback = onDone
            rangeCallback = onRangeStart
        }

        override fun clearCallbacks() {
            doneCallback = null
            rangeCallback = null
        }

        override fun speak(
            text: String,
            utteranceId: String,
        ): Int {
            spoken += utteranceId
            return TextToSpeech.SUCCESS
        }

        override fun stop() = Unit

        /** Reports a spoken word range for the utterance at [index]. */
        fun range(
            index: Int,
            start: Int,
            end: Int,
        ) {
            rangeCallback?.invoke(spoken[index], start, end, 0)
        }

        /** Reports completion for the utterance at [index]. */
        fun complete(index: Int) {
            doneCallback?.invoke(spoken[index])
        }
    }

    private companion object {
        val defaultResolver = TtsPlaybackForegroundService.hostResolver
    }
}
