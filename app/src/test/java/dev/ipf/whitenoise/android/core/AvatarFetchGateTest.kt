package dev.ipf.whitenoise.android.core

import dev.ipf.whitenoise.android.media.MediaTrustDomain
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AvatarFetchGateTest {
    /** A queued single-use decode leaves the other stored-avatar permit available to a reusable worker. */
    @Test
    fun waitingSingleUseDecodeLeavesRoomForReusableAvatar() =
        runTest {
            val gate = AvatarFetchGate(regularPermits = 2, notificationPermits = 2)
            val previousWorkerDied = CompletableDeferred<Unit>()
            val profileStarted = CompletableDeferred<Unit>()
            repeat(2) {
                launch {
                    gate.withPermit(AvatarFetchLane.STORED, MediaTrustDomain.Unique) {
                        previousWorkerDied.await()
                    }
                }
                runCurrent()
            }

            launch {
                gate.withPermit(AvatarFetchLane.STORED, MediaTrustDomain.PublicProfiles("test-account")) {
                    profileStarted.complete(Unit)
                }
            }
            runCurrent()

            assertTrue("one-use worker fence must leave a permit for profiles", profileStarted.isCompleted)
            previousWorkerDied.complete(Unit)
        }

    /** Single-use byte reads overlap an active decode, cap buffered payloads at one, and leave room for profiles. */
    @Test
    fun storedReadOverlapsSingleUseDecodeBoundsBackpressureAndKeepsProfileRoom() =
        runTest {
            val gate = AvatarFetchGate(regularPermits = 2, notificationPermits = 2)
            val firstDecodeStarted = CompletableDeferred<Unit>()
            val finishFirstDecode = CompletableDeferred<Unit>()
            val secondReadStarted = CompletableDeferred<Unit>()
            val thirdReadStarted = CompletableDeferred<Unit>()
            val profileDecoded = CompletableDeferred<Unit>()

            val first =
                launch {
                    gate.runUnique {
                        firstDecodeStarted.complete(Unit)
                        finishFirstDecode.await()
                    }
                }
            runCurrent()
            assertTrue("first decode must hold the single-use slot", firstDecodeStarted.isCompleted)

            val second = launch { gate.runUnique(onRead = { secondReadStarted.complete(Unit) }) }
            val third = launch { gate.runUnique(onRead = { thirdReadStarted.complete(Unit) }) }
            runCurrent()
            assertTrue("second byte read must overlap the first single-use decode", secondReadStarted.isCompleted)
            assertTrue("third single-use read must wait while one payload is buffered", !thirdReadStarted.isCompleted)

            val profile =
                launch {
                    gate.withStoredReadAndDecode(
                        domain = MediaTrustDomain.PublicProfiles("test-account"),
                        skips = { false },
                        read = { byteArrayOf(4) },
                        decode = {
                            profileDecoded.complete(Unit)
                            "profile"
                        },
                        unavailable = "none",
                    )
                }
            runCurrent()
            assertTrue("profile read and decode proceed while single-use is busy", profileDecoded.isCompleted)

            finishFirstDecode.complete(Unit)
            listOf(first, second, third, profile).forEach { it.join() }
            assertTrue("third request proceeds once the buffered slot drains", thirdReadStarted.isCompleted)
        }

    /** A buffered single-use request that is abandoned before acquiring the decode slot skips decoding. */
    @Test
    fun bufferedStoredReadSkipsDecodeWhenAbandonedBeforeDecodeSlot() =
        runTest {
            val gate = AvatarFetchGate(regularPermits = 2, notificationPermits = 2)
            val firstDecodeStarted = CompletableDeferred<Unit>()
            val finishFirstDecode = CompletableDeferred<Unit>()
            val secondReadStarted = CompletableDeferred<Unit>()
            var skipSecond = false
            var secondDecodeRan = false

            val first =
                launch {
                    gate.runUnique {
                        firstDecodeStarted.complete(Unit)
                        finishFirstDecode.await()
                    }
                }
            runCurrent()
            assertTrue(firstDecodeStarted.isCompleted)

            var secondResult: String? = null
            val second =
                launch {
                    secondResult =
                        gate.withStoredReadAndDecode(
                            domain = MediaTrustDomain.Unique,
                            skips = { skipSecond },
                            read = {
                                secondReadStarted.complete(Unit)
                                byteArrayOf(2)
                            },
                            decode = {
                                secondDecodeRan = true
                                "second"
                            },
                            unavailable = "skipped",
                        )
                }
            runCurrent()
            assertTrue(secondReadStarted.isCompleted)

            skipSecond = true
            finishFirstDecode.complete(Unit)
            first.join()
            second.join()
            assertTrue("abandoned request must skip decode after reading bytes", !secondDecodeRan)
            assertEquals("skipped", secondResult)
        }

    private suspend fun AvatarFetchGate.runUnique(
        onRead: () -> Unit = {},
        onDecode: suspend () -> Unit = {},
    ): String =
        withStoredReadAndDecode(
            domain = MediaTrustDomain.Unique,
            skips = { false },
            read = {
                onRead()
                byteArrayOf(1)
            },
            decode = {
                onDecode()
                "ok"
            },
            unavailable = "none",
        )
}
