package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.audio.VoiceDraftRecovery
import dev.ipf.whitenoise.android.audio.VoiceDraftStore
import dev.ipf.whitenoise.android.audio.VoiceNoteKey
import dev.ipf.whitenoise.android.audio.minimalCleanM4aBytes
import dev.ipf.whitenoise.android.notifications.NotificationChannelSpec
import dev.ipf.whitenoise.android.notifications.NotificationChannelWriteGuard
import dev.ipf.whitenoise.android.state.InviteAcceptanceTestData.ACCOUNT
import dev.ipf.whitenoise.android.state.InviteAcceptanceTestData.appState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    @Test
    fun pendingIntermediateDraftDoesNotHoldBackSettingsOrLetAnOlderDraftPass() =
        runBlocking {
            val app = appState()
            val source = VoiceNoteKey(ACCOUNT, "aa11")
            val intermediate = VoiceNoteKey(ACCOUNT, "bb22")
            val destination = VoiceNoteKey(ACCOUNT, "cc33")
            val store = app.voiceDraftEvictions.draftStore
            val oldest = store.seedDraft(source, 1_000L)
            val newer = store.seedDraft(intermediate, 2_000L)
            val latest = store.seedDraft(destination, 3_000L)
            val alerts = app.conversationAlertPreferences
            val folders = app.chatFolderPreferences
            val folder = checkNotNull(folders.createFolder(ACCOUNT, "Original chat")).id
            folders.setChatInFolder(ACCOUNT, folder, source.groupIdHex, true)
            folders.awaitPendingWrites()
            assertTrue(alerts.setEnabled(ACCOUNT, source.groupIdHex, NotificationChannelSpec.REACTIONS, false))
            assertEquals(
                intermediate.groupIdHex,
                alerts.resources.begin(ACCOUNT, source.groupIdHex, intermediate.groupIdHex) { true },
            )
            try {
                val move =
                    ChatUpgradeMove(
                        checkNotNull(app.chatUpgradeOwner(ACCOUNT)),
                        source.groupIdHex,
                        destination.groupIdHex,
                        null,
                        NotificationChannelWriteGuard.captureEpoch(),
                    )
                val firstPost =
                    async(Dispatchers.Default) {
                        move.reconcileNotification(app, { _, _ -> destination.groupIdHex })
                    }
                awaitChatUpgradeMigration("the settings attempt finished with drafts waiting") { firstPost.isCompleted }
                val check = firstPost.await()
                assertEquals(setOf(destination.groupIdHex), folders.membershipFor(ACCOUNT, folder))
                assertEquals(false, alerts.choice(ACCOUNT, destination.groupIdHex, NotificationChannelSpec.REACTIONS))
                assertNull("a pending voice draft must not force a redacted first card", check.postGate)
                assertTrue(oldest.isFile)
                assertTrue(newer.isFile)
                assertTrue(latest.isFile)

                val reopened = ChatUpgradeResources(app.appContext)
                assertEquals(
                    mapOf(
                        source.groupIdHex to intermediate.groupIdHex,
                        intermediate.groupIdHex to destination.groupIdHex,
                    ),
                    reopened.pendingEntries(ACCOUNT),
                )
                assertTrue(store.delete(destination, latest))
                awaitChatUpgradeMigration("the intermediate draft must move before the older draft") {
                    reopened.pendingEntries(ACCOUNT)[source.groupIdHex] == destination.groupIdHex
                }
                val moved = (store.recover(destination) as VoiceDraftRecovery.Ready).draft
                assertEquals(2_000L, moved.durationMs)
                assertTrue(oldest.isFile)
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
