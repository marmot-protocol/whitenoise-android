package dev.ipf.whitenoise.android.audio

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.channels.Pipe

@OptIn(ExperimentalCoroutinesApi::class)
class AttachmentRecognitionTimingTest {
    /** A slow reader can pause between bursts and still receive the complete recording. */
    @Test
    fun deliversAllBytesAfterAnAcceptingPipePausesForThirtySeconds() =
        runTest {
            val input = ByteArray(256 * 1_024) { it.toByte() }
            val pipe = Pipe.open()
            pipe.source().use { source ->
                pipe.sink().use { sink ->
                    source.configureBlocking(false)
                    sink.configureBlocking(false)
                    val reader =
                        async {
                            delay(30_000)
                            val received = ByteBuffer.allocate(input.size)
                            while (received.hasRemaining()) {
                                val count = source.read(received)
                                check(count >= 0) { "Pipe closed before all bytes arrived" }
                                if (count == 0) delay(20)
                            }
                            received.array()
                        }
                    var observedBackpressure = false
                    writeAttachmentPcm(input.size, started = false) { offset, count ->
                        sink.write(ByteBuffer.wrap(input, offset, count)).also { written ->
                            if (written == 0 && currentTime < 30_000) observedBackpressure = true
                        }
                    }
                    assertArrayEquals(input, reader.await())
                    assertTrue(observedBackpressure)
                }
            }
        }

    /** Initial acceptance and a stalled active reader have separate deadlines. */
    @Test
    fun aStalledReaderTimesOutAndAnUnstartedReaderTimesOutSooner() =
        runTest {
            val beforeFirstByte = runCatching { writeAttachmentPcm(1, started = false) { _, _ -> 0 } }
            assertEquals(
                AttachmentSpeechFailure.TIMEOUT,
                (beforeFirstByte.exceptionOrNull() as AttachmentSpeechException).failure,
            )
            assertEquals(10_000L, currentTime)

            val afterFirstByte = runCatching { writeAttachmentPcm(1, started = true) { _, _ -> 0 } }
            assertEquals(
                AttachmentSpeechFailure.TIMEOUT,
                (afterFirstByte.exceptionOrNull() as AttachmentSpeechException).failure,
            )
            assertEquals(100_000L, currentTime)
        }

    /** Every successful write renews the stall deadline and leaves the next wait cancellable. */
    @Test
    fun progressRestartsTheStallDeadlineAndCancellationStillStopsAWrite() =
        runTest {
            writeAttachmentPcm(3, started = true) { offset, _ ->
                if (currentTime >= (offset + 1) * 60_000L) 1 else 0
            }
            assertEquals(180_000L, currentTime)

            val writer = async { writeAttachmentPcm(1, started = true) { _, _ -> 0 } }
            delay(20)
            writer.cancelAndJoin()
            assertTrue(writer.isCancelled)
            assertEquals(180_020L, currentTime)
        }

    /** Duration scales the deadline without letting absent or excessive metadata make it unbounded. */
    @Test
    fun longRecognitionHasADurationBasedBoundAndUnknownDurationHasAFiniteFallback() {
        assertEquals(660_000L, attachmentRecognitionTimeoutMs(4 * 60 * 1_000_000L))
        assertEquals(3_000_000L, attachmentRecognitionTimeoutMs(30 * 60 * 1_000_000L))
        assertEquals(5_700_000L, attachmentRecognitionTimeoutMs(0))
        assertEquals(attachmentRecognitionTimeoutMs(0), attachmentRecognitionTimeoutMs(Long.MAX_VALUE))
    }
}
