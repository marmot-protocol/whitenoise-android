package dev.ipf.whitenoise.android.ui.conversation

import android.os.Looper
import dev.ipf.marmotkit.AvatarAcquisitionStateFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.avatarRequestGuard
import dev.ipf.whitenoise.android.state.requestHeldAvatar
import dev.ipf.whitenoise.android.state.runMainLooperTest
import dev.ipf.whitenoise.android.ui.chats.inviterPicture
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/** Sign-out and wipe start before the active account, runtime and image cache change. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AvatarRequestOwnershipTest {
    /** Retained rows are replaced on Main. A queued tap must never observe the gap during replacement. */
    @Test
    fun liveRowChecksStayOnMainAroundTheNativeCall() =
        runMainLooperTest {
            ZeroFetchGuardFixtures.newFixture().use { fixture ->
                val state = fixture.state
                val recorder = AvatarRequestRecorder(state)
                val held = inviterPicture(stored = false).copy(acquisition = AvatarAcquisitionStateFfi.HELD_FOR_POLICY)
                recorder.reply = inviterPicture(stored = true)
                val account = checkNotNull(state.activeAccountRef)
                val owner = checkNotNull(state.captureHostPerformanceRuntimeOwner())
                val main = Looper.getMainLooper().thread
                val events = CopyOnWriteArrayList<Pair<String, Boolean>>()
                val current =
                    state.avatarRequestGuard(account, owner, AvatarImageLoader.currentCacheLifetime()) {
                        events += "row" to (Thread.currentThread() === main)
                        true
                    }
                recorder.beforeReply = { events += "native" to (Thread.currentThread() === main) }
                val result = withContext(Dispatchers.Default) { state.requestHeldAvatar(account, held, owner, current) }
                assertEquals(listOf("row" to true, "native" to false, "row" to true), events.toList())
                assertEquals(recorder.reply, result)
                assertEquals(listOf(account to listOf(held.target)), recorder.taps.toList())
            }
        }

    @Test
    fun signOutRejectsQueuedTapsAndLateReplies() = checkTeardown { signOutInProgress = it }

    @Test
    fun wipeRejectsQueuedTapsAndLateReplies() = checkTeardown { wipeInProgress = it }

    private fun checkTeardown(setBusy: WhiteNoiseAppState.(Boolean) -> Unit) =
        runMainLooperTest {
            ZeroFetchGuardFixtures.newFixture().use { fixture ->
                val state = fixture.state
                val recorder = AvatarRequestRecorder(state)
                val held = inviterPicture(stored = false).copy(acquisition = AvatarAcquisitionStateFfi.HELD_FOR_POLICY)
                recorder.reply = inviterPicture(stored = true)
                val account = checkNotNull(state.activeAccountRef)
                val owner = checkNotNull(state.captureHostPerformanceRuntimeOwner())
                val lifetime = AvatarImageLoader.currentCacheLifetime()
                val current = state.avatarRequestGuard(account, owner, lifetime) { true }
                assertTrue(current())
                state.setBusy(true)
                assertNull(state.requestHeldAvatar(account, held, owner, current))
                state.setBusy(false)
                // Teardown can start between the row check on Main and the native call on IO.
                val expiring =
                    state.avatarRequestGuard(account, owner, lifetime) {
                        state.setBusy(true)
                        true
                    }
                assertNull(state.requestHeldAvatar(account, held, owner, expiring))
                assertTrue(recorder.taps.isEmpty())
                state.setBusy(false)
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                recorder.beforeReply = {
                    entered.complete(Unit)
                    release.await()
                }
                val result = async { state.requestHeldAvatar(account, held, owner, current) }
                try {
                    withTimeout(5_000) { entered.await() }
                    state.setBusy(true)
                } finally {
                    release.complete(Unit)
                }
                assertNull(result.await())
                assertEquals(listOf(account to listOf(held.target)), recorder.taps.toList())
                state.setBusy(false)
                assertTrue(current())
            }
        }
}
