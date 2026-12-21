package dev.ipf.whitenoise.android.media

import android.app.Application
import dev.ipf.whitenoise.android.audio.VoiceDurationCache
import dev.ipf.whitenoise.android.ui.conversation.media.AudioTranscriptPhase
import dev.ipf.whitenoise.android.ui.conversation.media.AudioTranscriptUi
import dev.ipf.whitenoise.android.ui.conversation.media.ReceivedVoiceTranscripts
import dev.ipf.whitenoise.android.ui.conversation.media.VoiceTranscriptionScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.UUID

/** Behavioral checks for playback unlink, duration cache invalidation, and voice transcript eviction. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AttachmentPlaybackAndTranscriptRemovalTest {
    @get:Rule val temporary = TemporaryFolder()

    private val fixtureAccounts = mutableListOf<String>()

    /** Retires and deletes any remaining process playback records created by this fixture. */
    @After
    fun cleanup() {
        fixtureAccounts.forEach { account ->
            EphemeralPlaybackStore.retireAttachments(account).forEach { file ->
                file.deleteRecursively()
                EphemeralPlaybackStore.onFileDeleted(file)
            }
        }
    }

    /** Held playback files unlink immediately while open descriptors read; other accounts and drafts stay intact. */
    @Test
    fun heldPlaybackFileUnlinksImmediatelyWhilePreservingOtherAccountsAndDrafts() =
        runBlocking {
            val cacheRoot = temporary.newFolder("cache")
            val accountA = "acct-a-${UUID.randomUUID()}".also(fixtureAccounts::add)
            val accountB = "acct-b-${UUID.randomUUID()}".also(fixtureAccounts::add)
            val ownerA = PlaybackAttachmentOwner(accountA, "grp", "disp-a", "src-a", 2)
            val ownerB = PlaybackAttachmentOwner(accountB, "grp", "disp-a", "src-a", 2)
            val fileA = publishCopy(cacheRoot, ownerA, "voice-a")
            val fileB = publishCopy(cacheRoot, ownerB, "voice-b")
            val draftFile =
                File(File(cacheRoot, MediaCacheDirs.VOICE), "voice_draft_independent.m4a").apply {
                    parentFile?.mkdirs()
                    writeText("draft")
                }
            var stoppedA = 0
            var stoppedB = 0
            val detachA = EphemeralPlaybackStore.onAttachmentRemoved(fileA) { stoppedA++ }
            val detachB = EphemeralPlaybackStore.onAttachmentRemoved(fileB) { stoppedB++ }
            holdCacheFileInUse(fileA)
            try {
                fileA.inputStream().use { fd ->
                    val removed = EphemeralPlaybackStore.retireAttachments(accountA, "grp", setOf("src-a"), 2)
                    assertEquals(setOf(fileA), removed)
                    EphemeralPlaybackStore.stopRemovedPlayback(removed)
                    removed.forEach(::unlinkRemovedPlaybackFile)
                    assertEquals(1, stoppedA)
                    assertEquals(0, stoppedB)
                    assertFalse(fileA.exists())
                    assertEquals("voice-a", fd.readBytes().decodeToString())
                    assertTrue(fileB.exists())
                    assertTrue(draftFile.exists())
                    assertNull(EphemeralPlaybackStore.attachmentOwner(fileA))
                    assertEquals(ownerB, EphemeralPlaybackStore.attachmentOwner(fileB))
                }
            } finally {
                detachA()
                detachB()
                releaseCacheFileInUse(fileA)
            }
        }

    /** A failed playback unlink throws IOException and keeps provenance retired for the next journal retry. */
    @Test
    fun failedPlaybackUnlinkKeepsRetryProvenance() {
        val cacheRoot = temporary.newFolder("cache-retry")
        val account = "acct-retry-${UUID.randomUUID()}".also(fixtureAccounts::add)
        val owner = PlaybackAttachmentOwner(account, "grp", "disp", "src", 0)
        val file = publishCopy(cacheRoot, owner, "audio")
        assertTrue(file.delete())
        assertTrue(file.mkdir())
        val obstruction = File(file, "busy").apply { writeText("lock") }
        val first = EphemeralPlaybackStore.retireAttachments(account, "grp", setOf("src"), 0)
        assertEquals(setOf(file), first)
        assertTrue(runCatching { unlinkRemovedPlaybackFile(file) }.exceptionOrNull() is IOException)
        assertEquals(owner, EphemeralPlaybackStore.attachmentOwner(file))
        assertTrue(obstruction.delete())
        val retry = EphemeralPlaybackStore.retireAttachments(account, "grp", setOf("src"), 0)
        assertEquals(setOf(file), retry)
        unlinkRemovedPlaybackFile(file)
        assertFalse(file.exists())
        assertNull(EphemeralPlaybackStore.attachmentOwner(file))
    }

    /** Duration eviction drops only removed paths and advances generation so in-flight probes cannot refill. */
    @Test
    fun durationCacheForgetsRemovedPathsAndFencesStaleProbes() {
        val cache = VoiceDurationCache()
        val removed = File("/tmp/removed-${UUID.randomUUID()}.m4a")
        val sibling = File("/tmp/sibling-${UUID.randomUUID()}.m4a")
        val staleGen = cache.captureGeneration()
        cache.putIfCurrent(removed.absolutePath, 1_500, staleGen)
        cache.putIfCurrent(sibling.absolutePath, 2_500, staleGen)
        cache.forgetPaths(setOf(removed.absolutePath))
        assertNull(cache.cachedForTest(removed))
        assertEquals(2_500, cache.cachedForTest(sibling))
        cache.putIfCurrent(removed.absolutePath, 1_500, staleGen)
        assertNull(cache.cachedForTest(removed))
        val freshGen = cache.captureGeneration()
        cache.putIfCurrent(removed.absolutePath, 1_600, freshGen)
        assertEquals(1_600, cache.cachedForTest(removed))
    }

    /** Transcript eviction cancels active ASR, removes only matching slots, and fences late publications. */
    @Test
    fun transcriptEvictionCancelsActiveRecognitionAndFencesLateResult() {
        val account = "acct-tr-${UUID.randomUUID()}"
        val otherAccount = "acct-other-${UUID.randomUUID()}"
        val transcripts = ReceivedVoiceTranscripts()
        val scopeA = VoiceTranscriptionScope(transcripts, account, automatic = false, group = "grp")
        val scopeB = VoiceTranscriptionScope(transcripts, otherAccount, automatic = false, group = "grp")
        val keyRemoved = "disp#2#1"
        val keySibling = "disp#3#1"
        scopeA.registerAttachment(keyRemoved, PlaybackAttachmentOwner(account, "grp", "disp", "src-alias", 2))
        scopeA.registerAttachment(keySibling, PlaybackAttachmentOwner(account, "grp", "disp", "src-alias", 3))
        scopeB.registerAttachment(keyRemoved, PlaybackAttachmentOwner(otherAccount, "grp", "disp", "src-alias", 2))
        val complete = AudioTranscriptUi(AudioTranscriptPhase.COMPLETE, text = "hello")
        scopeA.storeResult(keyRemoved, complete)
        scopeA.storeResult(keySibling, complete)
        scopeB.storeResult(keyRemoved, complete)
        val staleToken = checkNotNull(scopeA.captureBodyToken())
        val activeJob = Job()
        val siblingJob = Job()
        scopeA.beginRecognition(keyRemoved, activeJob)
        scopeA.beginRecognition(keySibling, siblingJob)

        AttachmentBodyFence.advance(account)
        transcripts.forgetAttachment(account, "grp", setOf("src-alias"), 2)

        assertTrue(activeJob.isCancelled)
        assertFalse(siblingJob.isCancelled)
        assertNull(scopeA.result(keyRemoved))
        assertNotNull(scopeA.result(keySibling))
        assertNotNull(scopeB.result(keyRemoved))
        assertFalse(scopeA.publishBody(staleToken) { scopeA.storeResult(keyRemoved, complete) })
        assertNull(scopeA.result(keyRemoved))
        siblingJob.cancel(CancellationException("test cleanup"))
    }

    /** Fence-rejected commitPublication removes pending tracking and deletes the uncommitted file. */
    @Test
    fun commitPublicationCleansUpPendingEntryAndFileWhenBodyTokenRetires() {
        val cacheRoot = temporary.newFolder("cache-commit-reject")
        val account = "acct-commit-${UUID.randomUUID()}".also(fixtureAccounts::add)
        val owner = PlaybackAttachmentOwner(account, "grp", "disp", "src", 0)
        val token = checkNotNull(AttachmentBodyFence.capture(account))
        val slot =
            EphemeralPlaybackSlot(
                cacheRoot,
                MediaCacheDirs.VOICE,
                "disp",
                0,
                1uL,
                owner = owner,
                bodyToken = token,
            )
        val entry = EphemeralPlaybackStore.beginPublication(slot, allowWhileBackgrounded = true)
        entry.file.parentFile?.mkdirs()
        entry.file.writeText("pending-audio")
        assertTrue(EphemeralPlaybackStore.isTrackedFile(entry.file))

        AttachmentBodyFence.advance(account)
        assertFalse(EphemeralPlaybackStore.commitPublication(entry))
        assertFalse(EphemeralPlaybackStore.isTrackedFile(entry.file))
        assertFalse(entry.file.exists())
    }

    /** A throwing decoder stop callback cannot prevent subsequent decoders from stopping. */
    @Test
    fun stopRemovedPlaybackIsolatesThrowingCallbacks() {
        val cacheRoot = temporary.newFolder("cache-stop-isolate")
        val account = "acct-stop-${UUID.randomUUID()}".also(fixtureAccounts::add)
        val owner = PlaybackAttachmentOwner(account, "grp", "disp", "src", 1)
        val file = publishCopy(cacheRoot, owner, "audio")
        var secondStopped = 0
        val detachFirst = EphemeralPlaybackStore.onAttachmentRemoved(file) { error("already released") }
        val detachSecond = EphemeralPlaybackStore.onAttachmentRemoved(file) { secondStopped++ }
        try {
            val retired = EphemeralPlaybackStore.retireAttachments(account, "grp", setOf("src"), 1)
            EphemeralPlaybackStore.stopRemovedPlayback(retired)
            assertEquals(1, secondStopped)
        } finally {
            detachFirst()
            detachSecond()
            unlinkRemovedPlaybackFile(file)
        }
    }

    /** Cancelling an active recognition effect resets pending state instead of stranding WORKING. */
    @Test
    fun cancelledTranscriptRecognitionClearsWorkingState() =
        runBlocking {
            val account = "acct-cancel-${UUID.randomUUID()}"
            val transcripts = ReceivedVoiceTranscripts()
            val scope = VoiceTranscriptionScope(transcripts, account, automatic = false, group = "grp")
            val observed = mutableListOf<AudioTranscriptUi?>()
            val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
            val job =
                kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch {
                    dev.ipf.whitenoise.android.ui.conversation.media.runRecognizedTranscriptEffect(
                        file = null,
                        attachmentKey = "disp#2#1",
                        scope = scope,
                        onPending = { observed += it },
                        load = {
                            entered.complete(Unit)
                            kotlinx.coroutines.awaitCancellation()
                        },
                    )
                }
            entered.await()
            transcripts.forgetAttachment(account, "grp", setOf("disp"), 2)
            job.join()
            assertEquals(AudioTranscriptPhase.WORKING, observed.first()?.phase)
            assertNull(observed.last())
        }

    /** Owned playback materialization fails closed with IOException when bodyToken is null. */
    @Test
    fun ownedPlaybackMaterializationRejectsNullBodyToken() =
        runBlocking {
            val context = org.robolectric.RuntimeEnvironment.getApplication()
            val account = "acct-null-token-${UUID.randomUUID()}".also(fixtureAccounts::add)
            val owner = PlaybackAttachmentOwner(account, "grp", "disp", "src", 0)
            val ref =
                dev.ipf.marmotkit.MediaAttachmentReferenceFfi(
                    locators = emptyList(),
                    ciphertextSha256 = "a".repeat(64),
                    plaintextSha256 = "b".repeat(64),
                    nonceHex = "c".repeat(24),
                    fileName = "voice.ogg",
                    mediaType = "audio/ogg",
                    version = dev.ipf.marmotkit.EncryptedMediaVersionFfi.V1,
                    sourceEpoch = 1uL,
                    dim = null,
                    thumbhash = null,
                )
            val voiceFailure =
                runCatching {
                    dev.ipf.whitenoise.android.ui.conversation.media.materializeVoiceAttachmentSource(
                        context = context,
                        messageIdHex = "disp",
                        attachmentIndex = 0,
                        reference = ref,
                        owner = owner,
                        bodyToken = null,
                    ) { AttachmentPlaintext.Bytes(byteArrayOf(1, 2, 3)) }
                }.exceptionOrNull()
            val videoFailure =
                runCatching {
                    dev.ipf.whitenoise.android.ui.conversation.media.materializeVideoAttachmentSource(
                        context = context,
                        messageIdHex = "disp",
                        attachmentIndex = 0,
                        reference = ref.copy(mediaType = "video/mp4", fileName = "clip.mp4"),
                        owner = owner,
                        bodyToken = null,
                    ) { AttachmentPlaintext.Bytes(byteArrayOf(1, 2, 3)) }
                }.exceptionOrNull()
            assertTrue(voiceFailure is IOException)
            assertTrue(videoFailure is IOException)
        }

    /** A rejected pending playback file that fails unlink stays tracked in retired purge identities for retry. */
    @Test
    fun rejectedPendingPlaybackKeepsRetiredPurgeIdentityUntilUnlinkCompletes() {
        val cacheRoot = temporary.newFolder("cache-reject-retain")
        val account = "acct-reject-retain-${UUID.randomUUID()}".also(fixtureAccounts::add)
        val owner = PlaybackAttachmentOwner(account, "grp", "disp", "src", 0)
        val token = checkNotNull(AttachmentBodyFence.capture(account))
        val slot =
            EphemeralPlaybackSlot(
                cacheRoot,
                MediaCacheDirs.VOICE,
                "disp",
                0,
                1uL,
                owner = owner,
                bodyToken = token,
            )
        val entry = EphemeralPlaybackStore.beginPublication(slot, allowWhileBackgrounded = true)
        assertTrue(entry.file.parentFile?.mkdirs() == true || entry.file.parentFile?.isDirectory == true)
        assertTrue(entry.file.mkdir())
        val blocker = File(entry.file, "busy").apply { writeText("lock") }
        try {
            AttachmentBodyFence.advance(account)
            assertFalse(EphemeralPlaybackStore.commitPublication(entry))
            assertTrue(entry.file.exists())
            assertEquals(owner, EphemeralPlaybackStore.attachmentOwner(entry.file))
            assertEquals(setOf(entry.file), EphemeralPlaybackStore.retireAttachments(account, "grp", setOf("src"), 0))
            assertTrue(runCatching { unlinkRemovedPlaybackFile(entry.file) }.exceptionOrNull() is IOException)
            assertTrue(blocker.delete())
            unlinkRemovedPlaybackFile(entry.file)
            assertFalse(entry.file.exists())
            assertNull(EphemeralPlaybackStore.attachmentOwner(entry.file))
        } finally {
            blocker.delete()
            entry.file.delete()
        }
    }

    /** Fenced transcript recognition aborts before WORKING or load() when the account fence is active or retired. */
    @Test
    fun fencedTranscriptRecognitionAbortsBeforeWorkingWhenFencedOrRetired() =
        runBlocking {
            val account = "acct-fence-tr-${UUID.randomUUID()}"
            val transcripts = ReceivedVoiceTranscripts()
            val scope = VoiceTranscriptionScope(transcripts, account, automatic = false, group = "grp")
            val staleToken = checkNotNull(scope.captureBodyToken())
            AttachmentBodyFence.advance(account)
            val job = Job()
            assertFalse(scope.beginFencedRecognition("disp#0#1", null, job, staleToken))
            job.cancel()

            var pendingCalls = 0
            var loadCalls = 0
            assertTrue(AttachmentBodyFence.beginReconciliation(account))
            try {
                val result =
                    dev.ipf.whitenoise.android.ui.conversation.media.runRecognizedTranscriptEffect(
                        file = null,
                        attachmentKey = "disp#0#1",
                        scope = scope,
                        onPending = { pendingCalls++ },
                        load = {
                            loadCalls++
                            AudioTranscriptUi(AudioTranscriptPhase.COMPLETE, text = "never")
                        },
                    )
                assertNull(result)
                assertEquals(0, pendingCalls)
                assertEquals(0, loadCalls)
            } finally {
                AttachmentBodyFence.endReconciliation(account)
            }
        }

    /** Revoking a scope via forgetGroup, forgetAccount, or clear rejects registration and leaks no owners. */
    @Test
    fun fencedTranscriptRecognitionRejectsRevokedScopesWithoutLeakingOwners() {
        val account = "acct-revoked-tr-${UUID.randomUUID()}"
        val transcripts = ReceivedVoiceTranscripts()
        val groupScope = VoiceTranscriptionScope(transcripts, account, automatic = false, group = "grp-a")
        val tokenA = checkNotNull(groupScope.captureBodyToken())
        transcripts.forgetGroup(account, "grp-a")
        val jobA = Job()
        assertFalse(groupScope.beginFencedRecognition("dispA#0#1", null, jobA, tokenA))
        assertFalse(transcripts.hasOwner("$account|grp-a|a|dispA#0#1"))
        assertFalse(transcripts.hasOwner("$account|grp-a|m|dispA"))
        jobA.cancel()

        val accountScope = VoiceTranscriptionScope(transcripts, account, automatic = false, group = "grp-b")
        val tokenB = checkNotNull(accountScope.captureBodyToken())
        transcripts.forgetAccount(account)
        val jobB = Job()
        assertFalse(accountScope.beginFencedRecognition("dispB#0#1", null, jobB, tokenB))
        assertFalse(transcripts.hasOwner("$account|grp-b|a|dispB#0#1"))
        jobB.cancel()

        val clearedScope = VoiceTranscriptionScope(transcripts, account, automatic = false, group = "grp-c")
        val tokenC = checkNotNull(clearedScope.captureBodyToken())
        transcripts.clear()
        val jobC = Job()
        assertFalse(clearedScope.beginFencedRecognition("dispC#0#1", null, jobC, tokenC))
        assertFalse(transcripts.hasOwner("$account|grp-c|a|dispC#0#1"))
        jobC.cancel()
    }

    /** Allocates and commits one owned ephemeral voice playback copy. */
    private fun publishCopy(
        cacheRoot: File,
        owner: PlaybackAttachmentOwner,
        payload: String,
    ): File {
        val token = checkNotNull(AttachmentBodyFence.capture(owner.account))
        val slot =
            EphemeralPlaybackSlot(
                cacheRoot = cacheRoot,
                directoryName = MediaCacheDirs.VOICE,
                messageIdHex = owner.messageIdHex,
                attachmentIndex = owner.attachmentIndex,
                sourceEpoch = 1uL,
                owner = owner,
                bodyToken = token,
            )
        val entry = EphemeralPlaybackStore.beginPublication(slot, allowWhileBackgrounded = true)
        entry.file.parentFile?.mkdirs()
        entry.file.writeText(payload)
        assertTrue(EphemeralPlaybackStore.commitPublication(entry))
        return entry.file
    }
}
