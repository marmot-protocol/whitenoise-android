package dev.ipf.whitenoise.android.state

import android.os.Looper
import dev.ipf.whitenoise.android.audio.VoiceDraftStore
import dev.ipf.whitenoise.android.audio.VoiceNoteKey
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream
import kotlin.concurrent.thread

/**
 * Sign-out and Sign Out & Wipe finish only after the account's voice drafts are deleted. A chat's first-bind recovery
 * can still be renaming files in that directory, so teardown waits for it instead of leaving the delete to a callback
 * that a force-stop would lose.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
internal class VoiceDraftAccountTeardownTest : ExternalSignerSignOutFixture() {
    /** Sign-out does not return while a recovery holds the chat's files, and returns once they are deleted. */
    @Test
    fun signOutWaitsForTheChatsRecoveryAndDeletesItsDrafts() =
        runBlocking {
            assertTeardownWaitsForRecovery { it.signOutActiveAccount() }
        }

    /** Sign Out & Wipe does not return while a recovery holds the chat's files, and returns once they are deleted. */
    @Test
    fun wipeWaitsForTheChatsRecoveryAndDeletesItsDrafts() =
        runBlocking {
            assertTeardownWaitsForRecovery { it.signOutAndWipeActiveAccount() }
        }

    /**
     * Holds the chat's recovery on its index, a named pipe that blocks the read until the test writes to it, runs
     * [teardown], and checks it finishes only after the recovery is released and the account's drafts are gone.
     */
    private suspend fun assertTeardownWaitsForRecovery(teardown: suspend (WhiteNoiseAppState) -> Any?) =
        coroutineScope {
            val chat = VoiceNoteKey(accountRef, "ab".repeat(32))
            val directory = VoiceDraftStore(context.noBackupFilesDir.resolve("voice-drafts")).recordingDirectory(chat)
            val accountDirectory = checkNotNull(directory.parentFile)
            val index = directory.resolve("take.json")
            assertTrue(ProcessBuilder("mkfifo", index.path).start().waitFor() == 0)
            val state = appState()
            state.voiceNotes.bind(chat) { true }

            val finished = async { teardown(state) }
            val finishedWhileHeld = withTimeoutOrNull(HOLD_MILLIS) { awaitOnMainLooper { finished.isCompleted } }
            val draftsKeptWhileHeld = accountDirectory.isDirectory
            release(index)
            withTimeout(RELEASE_TIMEOUT_MILLIS) { awaitOnMainLooper { finished.isCompleted } }
            finished.await()

            assertTrue("teardown finished while the recovery held the chat's files", finishedWhileHeld == null)
            assertTrue(draftsKeptWhileHeld)
            assertFalse("teardown finished before the account's drafts were deleted", accountDirectory.exists())
        }

    /** Idles the main looper, where the voice owner and teardown resume, until [done] holds. */
    private suspend fun awaitOnMainLooper(done: () -> Boolean) {
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idle()
            delay(POLL_MILLIS)
        }
    }

    /** Opens the pipe for writing, which lets the recovery's blocked read finish with an unreadable index. */
    private fun release(index: File) {
        thread { runCatching { FileOutputStream(index).use { it.write("{}".toByteArray()) } } }
            .join(RELEASE_TIMEOUT_MILLIS)
    }

    private companion object {
        const val HOLD_MILLIS = 1_500L
        const val RELEASE_TIMEOUT_MILLIS = 10_000L
        const val POLL_MILLIS = 5L
    }
}
