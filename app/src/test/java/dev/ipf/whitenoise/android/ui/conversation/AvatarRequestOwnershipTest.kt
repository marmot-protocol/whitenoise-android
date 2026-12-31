package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.marmotkit.AvatarAcquisitionStateFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.avatarRequestGuard
import dev.ipf.whitenoise.android.state.requestHeldAvatar
import dev.ipf.whitenoise.android.ui.chats.inviterPicture
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Sign-out and wipe start before the active account, runtime and image cache change. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AvatarRequestOwnershipTest {
    @Test
    fun signOutRejectsQueuedTapsAndLateReplies() = checkTeardown { signOutInProgress = it }

    @Test
    fun wipeRejectsQueuedTapsAndLateReplies() = checkTeardown { wipeInProgress = it }

    private fun checkTeardown(setBusy: WhiteNoiseAppState.(Boolean) -> Unit) =
        runBlocking {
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
