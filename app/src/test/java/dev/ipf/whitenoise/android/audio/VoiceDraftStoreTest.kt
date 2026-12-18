package dev.ipf.whitenoise.android.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** A chat's unsent take survives a restart, never leaks identifiers into paths, and is deleted only on purpose. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VoiceDraftStoreTest {
    @get:Rule val folder = TemporaryFolder()
    private val key = VoiceNoteKey("account-label", "ab".repeat(32))

    /** The encryption binds each take to its account and chat path, even after process death. */
    @Test
    fun upgradeRewrapsTheDraftAndRespectsNewerTakes() {
        val store = VoiceDraftStore(folder.root)
        val next = VoiceNoteKey(key.accountRef, "cd".repeat(32))
        val original = checkNotNull(store.commit(key, recording(store, "voice-one.m4a"), 2500L, null))
        assertFalse(store.moveDraft(key, next.copy(accountRef = "other")))
        assertTrue(store.moveDraft(key, next))
        val restarted = VoiceDraftStore(folder.root)
        val moved = (restarted.recover(next) as VoiceDraftRecovery.Ready).draft
        assertFalse(original.file.exists())
        assertTrue(VoiceDraftStore.isEncryptedDraft(moved.file))
        assertTrue(minimalCleanM4aBytes().contentEquals(VoiceDraftStore.readAudioBytes(moved.file)))
        assertEquals(VoiceDraftRecovery.None, restarted.recover(key))
        val other = checkNotNull(store.commit(key, recording(store, "voice-two.m4a"), 3000L, null))
        assertFalse(store.moveDraft(key, next))
        assertEquals(VoiceDraftRecovery.Ready(moved), restarted.recover(next))
        assertEquals(VoiceDraftRecovery.Ready(other), restarted.recover(key))
        assertTrue(restarted.delete(next, moved.file))
        assertTrue(restarted.moveDraft(key, next))
        assertEquals(3000L, (restarted.recover(next) as VoiceDraftRecovery.Ready).draft.durationMs)
    }

    /** Simulate death just after handoff, before ciphertext cleanup and final publication. */
    @Test
    fun replayNeverBringsBackASentOrDiscardedTake() {
        val next = VoiceNoteKey(key.accountRef, "cd".repeat(32))
        for (send in listOf(true, false)) {
            val store = VoiceDraftStore(folder.root)
            val original = checkNotNull(store.commit(key, recording(store, "voice-one.m4a"), 2500L, null))
            val sourceBytes = original.file.readBytes()
            val blocker = File(store.recordingDirectory(next), "take.json")
            assertTrue(blocker.mkdir())
            assertTrue(store.moveDraft(key, next))
            original.file.writeBytes(sourceBytes)
            store.withStopReason(key, original, VoiceRecordingStopReason.LimitReached)
            assertTrue(blocker.delete())
            val restarted = VoiceDraftStore(folder.root)
            assertEquals(VoiceDraftRecovery.None, restarted.recover(key))
            val moved = (restarted.recover(next) as VoiceDraftRecovery.Ready).draft
            assertTrue(minimalCleanM4aBytes().contentEquals(VoiceDraftStore.readAudioBytes(moved.file)))
            assertTrue(if (send) restarted.consumeAccepted(next, moved.file) else restarted.delete(next, moved.file))
            val retry = VoiceDraftStore(folder.root)
            assertTrue(retry.moveDraft(key, next))
            assertEquals(VoiceDraftRecovery.None, retry.recover(next))
            assertEquals(VoiceDraftRecovery.None, retry.recover(key))
        }
    }

    /** A failed handoff leaves only the original recoverable, even with the staged bytes present. */
    @Test
    fun upgradeRetriesAfterInterruptedPublication() {
        val store = VoiceDraftStore(folder.root)
        val next = VoiceNoteKey(key.accountRef, "cd".repeat(32))
        val original = checkNotNull(store.commit(key, recording(store, "voice-1.m4a"), 2500L, null))
        val blocker = File(store.recordingDirectory(next), "take.pending.json")
        assertTrue(blocker.mkdir())
        assertFalse(store.moveDraft(key, next))
        assertTrue(VoiceDraftCipher.rewrap(original.file, File(store.directory(next), original.file.name)))
        val interrupted = VoiceDraftStore(folder.root)
        assertEquals(VoiceDraftRecovery.None, interrupted.recover(next))
        assertEquals(VoiceDraftRecovery.Ready(original), interrupted.recover(key))
        assertFalse(blocker.exists())
        assertTrue(VoiceDraftStore(folder.root).moveDraft(key, next))
        assertTrue(store.recover(next) is VoiceDraftRecovery.Ready)
        assertEquals(VoiceDraftRecovery.None, store.recover(key))
    }

    @Test
    fun committedTakeIsRenamedAndRecoveredAfterRestart() {
        val store = VoiceDraftStore(folder.root)
        val recorded = recording(store, "voice-1.m4a")
        val draft = checkNotNull(store.commit(key, recorded, 2_500L, VoiceRecordingStopReason.LimitReached))
        assertFalse(recorded.exists())
        assertTrue(draft.file.name.startsWith("take-"))
        val recovered = VoiceDraftStore(folder.root).recover(key)
        assertEquals(VoiceDraftRecovery.Ready(draft), recovered)
        val acknowledged = store.withStopReason(key, draft, null)
        assertEquals(VoiceDraftRecovery.Ready(acknowledged), VoiceDraftStore(folder.root).recover(key))
    }

    /** A take whose index never published is still walked as a draft and recovered after a restart. */
    @Test
    fun finalizedDraftIsRecoverableWhenIndexPublicationFails() {
        val store = VoiceDraftStore(folder.root)
        val dir = store.recordingDirectory(key)
        val index = File(dir, "take.json")
        assertTrue(index.mkdir())
        val draft = checkNotNull(store.commit(key, recording(store, "voice-9.m4a"), 3_000L, null))
        assertTrue(draft.file.isFile)
        assertEquals(setOf(store.chatName(key)), store.draftDirectories())
        assertTrue(index.delete())
        val restarted = VoiceDraftStore(folder.root)
        assertEquals(VoiceDraftRecovery.Ready(draft), restarted.recover(key))
        assertTrue(restarted.delete(key, draft.file))
        assertEquals(VoiceDraftRecovery.None, VoiceDraftStore(folder.root).recover(key))
    }

    /** A consumption marker left by a stopped process hides the take from the walk and from recovery. */
    @Test
    fun interruptedConsumptionHidesAnUnpublishedTake() {
        val store = VoiceDraftStore(folder.root)
        val dir = store.recordingDirectory(key)
        assertTrue(File(dir, "take.json").mkdir())
        val draft = checkNotNull(store.commit(key, recording(store, "voice-10.m4a"), 3_000L, null))
        // Reopen the exact disk state left if the process stopped before cleanup.
        assertTrue(File(dir, "take.consumed").createNewFile())
        val restarted = VoiceDraftStore(folder.root)
        assertTrue(restarted.draftDirectories().isEmpty())
        assertEquals(VoiceDraftRecovery.None, restarted.recover(key))
        assertFalse(draft.file.exists())
        assertEquals(VoiceDraftRecovery.None, VoiceDraftStore(folder.root).recover(key))
    }

    @Test
    fun aTakeCutOffByProcessDeathIsReportedLostOnce() {
        val store = VoiceDraftStore(folder.root)
        val unfinished = recording(store, "voice-2.m4a")
        assertEquals(VoiceDraftRecovery.Lost, store.recover(key))
        assertFalse(unfinished.exists())
        assertEquals(VoiceDraftRecovery.None, store.recover(key))
    }

    @Test
    fun aStaleDeleteCannotRemoveANewerTake() {
        val store = VoiceDraftStore(folder.root)
        val first = checkNotNull(store.commit(key, recording(store, "voice-3.m4a"), 1_000L, null))
        val second = checkNotNull(store.commit(key, recording(store, "voice-4.m4a"), 2_000L, null))
        assertFalse(first.file.exists())
        assertFalse(store.delete(key, first.file))
        assertEquals(VoiceDraftRecovery.Ready(second), store.recover(key))
        assertTrue(store.delete(key, second.file))
        assertEquals(VoiceDraftRecovery.None, store.recover(key))
    }

    @Test
    fun accountAndChatPurgesStayInTheirScope() {
        val store = VoiceDraftStore(folder.root)
        val other = VoiceNoteKey("other-account", key.groupIdHex)
        val sibling = VoiceNoteKey(key.accountRef, "cd".repeat(32))
        store.commit(key, recording(store, "voice-5.m4a"), 1_000L, null)
        val kept = checkNotNull(store.commit(other, recording(store, "voice-6.m4a", other), 1_000L, null))
        store.commit(sibling, recording(store, "voice-7.m4a", sibling), 1_000L, null)
        store.purge(sibling)
        assertEquals(VoiceDraftRecovery.None, store.recover(sibling))
        assertTrue(store.recover(key) is VoiceDraftRecovery.Ready)
        store.purgeAccount(key.accountRef)
        assertEquals(VoiceDraftRecovery.None, store.recover(key))
        assertEquals(VoiceDraftRecovery.Ready(kept), store.recover(other))
    }

    /** Draft paths name no account or chat, and recovery never deletes a draft with unfinished `voice-*` files. */
    @Test
    fun pathsAreHashedAndRecoveryNeverDeletesADraft() {
        val store = VoiceDraftStore(folder.root)
        val draft = checkNotNull(store.commit(key, recording(store, "voice-8.m4a"), 1_000L, null))
        val path = draft.file.relativeTo(folder.root).path
        assertFalse(path.contains(key.accountRef) || path.contains(key.groupIdHex))
        val unfinished = recording(store, "voice-9.m4a")
        assertEquals(VoiceDraftRecovery.Ready(draft), store.recover(key))
        assertFalse(unfinished.exists())
        assertTrue(draft.file.exists())
    }

    private fun recording(
        store: VoiceDraftStore,
        name: String,
        scope: VoiceNoteKey = key,
    ): File = File(store.recordingDirectory(scope), name).apply { writeBytes(minimalCleanM4aBytes()) }
}
