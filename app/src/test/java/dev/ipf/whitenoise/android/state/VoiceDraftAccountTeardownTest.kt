package dev.ipf.whitenoise.android.state

import android.os.Looper
import dev.ipf.whitenoise.android.audio.VoiceDraftStore
import dev.ipf.whitenoise.android.audio.VoiceNoteKey
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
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
    /** Sign-out reaches the voice-draft purge while a recovery holds the chat's files and deletes them only after. */
    @Test
    fun signOutWaitsForTheChatsRecoveryAndDeletesItsDrafts() =
        runBlocking {
            assertTeardownWaitsForRecovery { it.signOutActiveAccount() }
        }

    /** Sign Out & Wipe reaches the voice-draft purge while a recovery holds the chat's files and deletes them after. */
    @Test
    fun wipeWaitsForTheChatsRecoveryAndDeletesItsDrafts() =
        runBlocking {
            assertTeardownWaitsForRecovery { it.signOutAndWipeActiveAccount() }
        }

    /**
     * Holds one chat's recovery on its index, a named pipe the recovery has opened and blocks reading, and runs
     * [teardown]. A second chat of the account holds a lost take, which only the account purge clears, so its clearing
     * shows teardown has reached the purge while the recovery is still held. At that point the drafts must still be on
     * disk and teardown unfinished; once the recovery is released, teardown finishes with the drafts deleted.
     */
    private suspend fun assertTeardownWaitsForRecovery(teardown: suspend (WhiteNoiseAppState) -> Any?) =
        coroutineScope {
            val store = VoiceDraftStore(context.noBackupFilesDir.resolve("voice-drafts"))
            val chat = VoiceNoteKey(accountRef, "ab".repeat(32))
            val purgeWitness = VoiceNoteKey(accountRef, "cd".repeat(32))
            val accountDirectory = checkNotNull(store.recordingDirectory(chat).parentFile)
            store.recordingDirectory(purgeWitness).resolve("voice-cut-off.m4a").writeText("audio")
            val held = HeldIndex(store.recordingDirectory(chat).resolve("take.json"))
            val state = appState()
            try {
                state.voiceNotes.bind(purgeWitness) { true }
                withTimeout(SIGNAL_TIMEOUT_MILLIS) { awaitOnMainLooper { state.voiceNotes.hasLostTake(purgeWitness) } }
                state.voiceNotes.bind(chat) { true }
                withTimeout(SIGNAL_TIMEOUT_MILLIS) { awaitOnMainLooper { held.isOpened } }

                val finished = async { teardown(state) }
                withTimeout(SIGNAL_TIMEOUT_MILLIS) {
                    awaitOnMainLooper { !state.voiceNotes.hasLostTake(purgeWitness) }
                }

                assertFalse("teardown finished while the recovery held the chat's files", finished.isCompleted)
                assertTrue("the purge deleted drafts while the recovery held them", accountDirectory.isDirectory)
                held.release()
                withTimeout(SIGNAL_TIMEOUT_MILLIS) { awaitOnMainLooper { finished.isCompleted } }
                finished.await()
                assertFalse("teardown finished before the account's drafts were deleted", accountDirectory.exists())
            } finally {
                held.release()
            }
        }

    /** Idles the main looper, where the voice owner and teardown resume, until [done] holds. */
    private suspend fun awaitOnMainLooper(done: () -> Boolean) {
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idle()
            delay(POLL_MILLIS)
        }
    }

    /**
     * A chat index made a named pipe. Its writer's open returns only once the recovery has opened the pipe to read,
     * which is the signal that the recovery is held, and the recovery's read then blocks until [release] writes.
     */
    private class HeldIndex(
        private val pipe: File,
    ) {
        private val opened = CountDownLatch(1)
        private val released = CountDownLatch(1)
        private val writer: Thread

        init {
            assertTrue(ProcessBuilder("mkfifo", pipe.path).start().waitFor() == 0)
            writer =
                thread(isDaemon = true) {
                    runCatching {
                        FileOutputStream(pipe).use { out ->
                            opened.countDown()
                            released.await()
                            out.write("{}".toByteArray())
                        }
                    }
                }
        }

        /** Whether the recovery has opened the index and is blocked reading it. */
        val isOpened: Boolean get() = opened.count == 0L

        /**
         * Lets the recovery's read finish with an unreadable index. If no recovery ever opened the pipe, opens its
         * read end on a daemon thread so the writer is not left blocked, and the opener cannot block this one if the
         * writer has already closed. Every wait here is bounded.
         */
        fun release() {
            if (released.count == 0L) return
            released.countDown()
            val reader = thread(isDaemon = true) { if (!isOpened) runCatching { FileInputStream(pipe).close() } }
            writer.join(SIGNAL_TIMEOUT_MILLIS)
            reader.join(SIGNAL_TIMEOUT_MILLIS)
        }
    }

    private companion object {
        const val SIGNAL_TIMEOUT_MILLIS = 10_000L
        const val POLL_MILLIS = 5L
    }
}
