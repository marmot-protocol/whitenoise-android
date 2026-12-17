package dev.ipf.whitenoise.android.audio

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** Deferred moves are process-scoped and cancellable at both account and conversation boundaries. */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatUpgradeRetryTest {
    private val old = VoiceNoteKey("one", "aaaa")
    private val head = VoiceNoteKey("one", "bbbb")

    /** Wait for the recording, then retry a transient publication failure without another native read. */
    @Test
    fun retryAfterRecordingAndTransientFailure() =
        runTest {
            val queue = VoiceDraftUpgrades(this)
            val recording = mutableStateOf(true)
            var attempts = 0
            queue.defer(old, head, { recording.value }, { true }) { ++attempts == 2 }
            advanceUntilIdle()
            assertEquals(0, attempts)
            recording.value = false
            Snapshot.sendApplyNotifications()
            advanceUntilIdle()
            assertEquals(2, attempts)
        }

    /** A second upgrade retargets even a suspended recording and deletion cancels the new target. */
    @Test
    fun replacementRemovalCancelsRetargetedRetry() =
        runTest {
            val queue = VoiceDraftUpgrades(this)
            val latest = head.copy(groupIdHex = "cccc")
            var attempts = 0
            queue.defer(old, head, { it == head }, { true }) {
                attempts++
                true
            }
            advanceUntilIdle()
            queue.retarget(head, latest)
            // Simulate another hop interrupted after the inventory advanced, before the recorder was notified.
            val final = head.copy(groupIdHex = "dddd")
            queue.retarget(old, final)
            queue.cancel(old.accountRef, final.groupIdHex)
            Snapshot.sendApplyNotifications()
            advanceUntilIdle()
            assertEquals(0, attempts)
        }

    /** Delete, sign-out and a replaced runtime all invalidate an outstanding retry. */
    @Test
    fun removalCancelsBothDirections() =
        runTest {
            val queue = VoiceDraftUpgrades(this)
            var attempts = 0
            for (id in listOf(null, head.groupIdHex, old.groupIdHex)) {
                queue.defer(old, head, { false }, { true }) {
                    attempts++
                    true
                }
                queue.cancel(old.accountRef, id)
            }
            queue.defer(old, head, { false }, { false }) {
                attempts++
                true
            }
            advanceUntilIdle()
            assertEquals(0, attempts)
        }
}
