package dev.ipf.whitenoise.android.audio

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoicePlaybackRequestSerializerTest {
    @Test
    fun playbackRequestsDoNotOverlapAcrossSuspendingPrepareWork() =
        runTest {
            // MediaPlayer itself is not usable in JVM tests, so this covers the
            // serialization seam that VoicePlaybackController.play() holds around prepare().
            val serializer = VoicePlaybackRequestSerializer()
            val releaseFirst = CompletableDeferred<Unit>()
            val events = mutableListOf<String>()

            launch {
                serializer.withSerializedPlayback {
                    events += "first-enter"
                    releaseFirst.await()
                    events += "first-exit"
                }
            }
            runCurrent()
            launch { serializer.withSerializedPlayback { events += "second-enter" } }
            runCurrent()

            assertEquals(listOf("first-enter"), events)

            releaseFirst.complete(Unit)
            advanceUntilIdle()

            assertEquals(listOf("first-enter", "first-exit", "second-enter"), events)
        }
}
