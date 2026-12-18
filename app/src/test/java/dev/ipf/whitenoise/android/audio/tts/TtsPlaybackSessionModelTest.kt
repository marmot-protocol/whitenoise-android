package dev.ipf.whitenoise.android.audio.tts

import org.junit.Assert.assertEquals
import org.junit.Test

class TtsPlaybackSessionModelTest {
    @Test
    fun speakingIsAnActivePlayingSession() {
        assertEquals(
            TtsPlaybackSessionModel(isActive = true, isPlaying = true, navigationEnabled = true),
            TtsPlaybackSessionModel.from(speakingTts(chunkIndex = 0, chunkCount = 2)),
        )
    }

    @Test
    fun pausedKeepsTheSessionAliveWithoutPlaying() {
        assertEquals(
            TtsPlaybackSessionModel(isActive = true, isPlaying = false, navigationEnabled = true),
            TtsPlaybackSessionModel.from(pausedTts(chunkIndex = 1, chunkCount = 2)),
        )
    }

    @Test
    fun idleAndErrorAreTerminalForTheService() {
        assertEquals(
            TtsPlaybackSessionModel(isActive = false, isPlaying = false, navigationEnabled = false),
            TtsPlaybackSessionModel.from(TtsState.Idle()),
        )
        assertEquals(
            TtsPlaybackSessionModel(isActive = false, isPlaying = false, navigationEnabled = false),
            TtsPlaybackSessionModel.from(
                TtsState.Error(
                    error = TtsError.Synthesis,
                    chunkIndex = 0,
                    chunkCount = 1,
                    messageIndex = 0,
                    messageCount = 1,
                    sentenceIndexWithinMessage = 0,
                    sentenceCountWithinMessage = 1,
                    messagePreview = "",
                ),
            ),
        )
    }

    /** Speaking publishes applied positive speed; paused and preparing always report 0f per Android spec. */
    @Test
    fun playbackSpeedAndMessageNavigationReflectTransportState() {
        val speaking =
            TtsPlaybackSessionModel.from(
                speakingTts(chunkIndex = 0, chunkCount = 2),
                messageNavigationEnabled = true,
                playbackSpeed = 1.75f,
            )
        assertEquals(1.75f, speaking.playbackSpeed)
        assertEquals(true, speaking.messageNavigationEnabled)

        val paused =
            TtsPlaybackSessionModel.from(
                pausedTts(chunkIndex = 0, chunkCount = 2),
                messageNavigationEnabled = true,
                playbackSpeed = 1.75f,
            )
        assertEquals(0f, paused.playbackSpeed)
        assertEquals(true, paused.messageNavigationEnabled)

        val preparing =
            TtsPlaybackSessionModel.from(
                TtsState.Preparing(TtsState.Idle(sessionId = 1)),
                messageNavigationEnabled = true,
                playbackSpeed = 1.75f,
            )
        assertEquals(0f, preparing.playbackSpeed)
        assertEquals(false, preparing.messageNavigationEnabled)
    }
}
