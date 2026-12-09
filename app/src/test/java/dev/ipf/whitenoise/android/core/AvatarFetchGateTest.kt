package dev.ipf.whitenoise.android.core

import dev.ipf.whitenoise.android.media.MediaTrustDomain
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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
}
