package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.audio.VoiceDraftRecovery
import dev.ipf.whitenoise.android.audio.VoiceDraftStore
import dev.ipf.whitenoise.android.audio.VoiceNoteKey
import dev.ipf.whitenoise.android.audio.minimalCleanM4aBytes
import dev.ipf.whitenoise.android.state.InviteAcceptanceTestData.ACCOUNT
import dev.ipf.whitenoise.android.state.InviteAcceptanceTestData.appState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatUpgradeVoiceDraftTest {
    @Test
    fun draftMovesAfterTheInitialUpgradeReturns() =
        runBlocking {
            val app = appState()
            val owner = checkNotNull(app.chatUpgradeOwner(ACCOUNT))
            val source = VoiceNoteKey(ACCOUNT, "aa11")
            val destination = VoiceNoteKey(ACCOUNT, "bb22")
            val store = app.voiceDraftEvictions.draftStore
            val original = store.seedDraft(source, 2_000L)
            val newer = store.seedDraft(destination, 3_000L)
            val resources = app.conversationAlertPreferences.resources
            try {
                val initial =
                    async(Dispatchers.Default) {
                        app.moveChatPreferences(owner, source.groupIdHex, destination.groupIdHex)
                    }
                awaitChatUpgradeMigration("the initial settings move should return with a draft waiting") {
                    initial.isCompleted
                }
                assertTrue(initial.await())
                assertTrue(original.isFile)
                assertTrue(newer.isFile)
                assertEquals(setOf(source.groupIdHex), resources.pending(ACCOUNT))

                assertTrue(store.delete(destination, newer))
                awaitChatUpgradeMigration("the queued move should finish without another upgrade read") {
                    resources.pending(ACCOUNT).isEmpty()
                }
                val moved = (store.recover(destination) as VoiceDraftRecovery.Ready).draft
                assertEquals(2_000L, moved.durationMs)
                assertArrayEquals(minimalCleanM4aBytes(), VoiceDraftStore.readAudioBytes(moved.file))
                assertEquals(VoiceDraftRecovery.None, store.recover(source))
            } finally {
                app.ownedScopeJobs().forEach { it.cancel() }
            }
        }

    private fun VoiceDraftStore.seedDraft(
        key: VoiceNoteKey,
        durationMs: Long,
    ): File {
        val recording = recordingDirectory(key).resolve("voice-upgrade-fixture.m4a")
        recording.writeBytes(minimalCleanM4aBytes())
        return checkNotNull(commit(key, recording, durationMs, stopReason = null)).file
    }
}
