package dev.ipf.whitenoise.android.media

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import dev.ipf.marmotkit.MediaLocatorFfi
import dev.ipf.whitenoise.android.FileProviderStrategyCacheRule
import dev.ipf.whitenoise.android.audio.VoiceDraftCipher
import dev.ipf.whitenoise.android.audio.VoiceRecorder
import dev.ipf.whitenoise.android.core.ConversationTranscriptExport
import dev.ipf.whitenoise.android.share.QrShareCardSpec
import dev.ipf.whitenoise.android.share.shareProfileCard
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.conversation.media.MessageShareAttachmentSource
import dev.ipf.whitenoise.android.ui.conversation.media.materializeDocumentAttachment
import dev.ipf.whitenoise.android.ui.conversation.media.stageMessageShareStreams
import dev.ipf.whitenoise.android.ui.conversation.media.sweepAgedSharedMedia
import dev.ipf.whitenoise.android.ui.conversation.media.sweepStaleSharedMedia
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.attachmentReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
// Drive recovery explicitly so Application.onCreate cannot consume the journal before the assertion.
@Config(sdk = [36], application = Application::class)
class SharedPlaintextWipeCoverageTest {
    @get:Rule
    val strategyCache = FileProviderStrategyCacheRule()

    @get:Rule
    val cleanup: org.junit.rules.TestRule = ShareCleanupRule()

    private val application: Context = RuntimeEnvironment.getApplication()

    /** Wipe ends account-owned grants, cleans old unscoped files, and keeps another account's shares readable. */
    @Test
    fun removesOnlyOwnedAndLegacyPrivateCopies() =
        runBlocking {
            val context = RecordingRevocations(application)
            val alice = sharedPlaintextPrefix(application, "alice")
            val owned = share(MediaCacheDirs.SHARED, alice + "message_1.pdf")
            val transcript = share(ConversationTranscriptExport.CacheDirName, alice + "export.json")
            val legacy = share(MediaCacheDirs.SHARED, "document_old.pdf")
            val oldScoped = share(MediaCacheDirs.SHARED, legacySharedPlaintextPrefix("alice") + "share_fixture.pdf")
            val other = share(MediaCacheDirs.SHARED, sharedPlaintextPrefix(application, "bob") + "message_2.pdf")
            val scopedProfileCard = share(MediaCacheDirs.SHARED, alice + "profile_card_1.png")
            val legacyProfileCard = share(MediaCacheDirs.SHARED, "profile_card_old.png")
            val otherProfileCard =
                share(MediaCacheDirs.SHARED, sharedPlaintextPrefix(application, "bob") + "profile_card_2.png")
            val appInviteCard = share(MediaCacheDirs.SHARED, APP_INVITE_CARD_PREFIX + "1.png")
            val staleWriter = captureSharedPlaintextWrite("alice")

            wipeSharedPlaintext(context, "alice") { _, error -> throw AssertionError(error) }

            assertEquals(
                setOf(
                    owned.name,
                    transcript.name,
                    legacy.name,
                    oldScoped.name,
                    scopedProfileCard.name,
                    legacyProfileCard.name,
                ),
                context.revoked.toSet(),
            )
            assertTrue(
                listOf(owned, transcript, legacy, oldScoped, scopedProfileCard, legacyProfileCard).none(File::exists),
            )
            assertTrue(listOf(other, otherProfileCard, appInviteCard).all(File::exists))
            val stale = runCatching { withSharedPlaintextWrite<Unit>(staleWriter) { error("stale writer ran") } }
            assertTrue(stale.exceptionOrNull() is CancellationException)
        }

    /** An inactive removal fences only its owner's writer and keeps the surviving profile's unscoped legacy share. */
    @Test
    fun inactiveWipeLeavesOtherExportsUsable() =
        runBlocking {
            val context = RecordingRevocations(application)
            val removed = captureSharedPlaintextWrite("bob")
            val active = captureSharedPlaintextWrite("alice")
            val legacy = share(MediaCacheDirs.SHARED, "legacy-in-use.pdf")
            val legacyProfileCard = share(MediaCacheDirs.SHARED, "profile_card_legacy.png")
            val owned = share(MediaCacheDirs.SHARED, sharedPlaintextPrefix(context, "bob") + "document.pdf")
            val ownedProfileCard =
                share(MediaCacheDirs.SHARED, sharedPlaintextPrefix(context, "bob") + "profile_card_1.png")
            assertTrue(recordSharedPlaintextWipe(context, "bob", includeUnscoped = false))

            wipeSharedPlaintext(context, "bob", includeUnscoped = false) { _, error ->
                throw AssertionError(error)
            }

            assertTrue(legacy.exists())
            assertTrue(legacyProfileCard.exists())
            assertFalse(owned.exists())
            assertFalse(ownedProfileCard.exists())
            assertTrue(withSharedPlaintextWrite(active) { true })
            val stale = runCatching { withSharedPlaintextWrite<Unit>(removed) { error("retired writer ran") } }
            assertTrue(stale.exceptionOrNull() is CancellationException)
        }

    /** Account wipe removes private staging without touching another account's export or requesting any grants. */
    @Test
    fun accountWipeCleansPrivateTranscriptStaging() =
        runBlocking {
            val context = RecordingRevocations(application)
            val owned = createTranscriptSaveDirectory(context.cacheDir, "removed")
            val other = createTranscriptSaveDirectory(context.cacheDir, "retained")
            val legacy = File(context.cacheDir, "transcript-save-18446744073709551615").apply { mkdir() }
            listOf(owned, other, legacy).forEach { directory ->
                File(directory, "fixture.json").writeText("fixture")
            }

            wipeSharedPlaintext(context, "removed", includeUnscoped = false) { _, error ->
                throw AssertionError(error)
            }

            assertFalse(owned.exists())
            assertFalse(legacy.exists())
            assertEquals("fixture", File(other, "fixture.json").readText())
            assertTrue(context.revoked.isEmpty())
        }

    /** The startup sweeper clears legacy and earlier-process staging while a current save can continue. */
    @Test
    fun startupReapsAbandonedTranscriptStaging() {
        val live = createTranscriptSaveDirectory(application.cacheDir, "retained")
        val previousName = "${legacySharedPlaintextPrefix("retained")}process-old-1"
        val previous = File(live.parentFile, previousName).apply { mkdir() }
        val legacy = File(application.cacheDir, "transcript-save-123").apply { mkdir() }
        val unrelated = File(application.cacheDir, "transcript-save-not-a-temp").apply { mkdir() }
        listOf(live, previous, legacy, unrelated).forEach { directory ->
            File(directory, "fixture.json").writeText("fixture")
        }

        sweepStaleSharedMedia(application, maxAgeMillis = Long.MAX_VALUE)

        assertEquals("fixture", File(live, "fixture.json").readText())
        assertFalse(previous.exists())
        assertFalse(legacy.exists())
        assertTrue(unrelated.isDirectory)
    }

    /** Even if Android refuses a grant revocation, remove the app's bytes and preserve the failure for the report. */
    @Test
    fun revocationFailureStillDeletesPlaintextAndRetriesTheGrant() =
        runBlocking {
            val context = RecordingRevocations(application, fail = true)
            val owned = share(MediaCacheDirs.SHARED, sharedPlaintextPrefix(application, "alice") + "share_1.mp4")
            val failures = mutableListOf<String>()

            wipeSharedPlaintext(context, "alice") { name, _ -> failures += name }

            assertEquals(listOf(MediaCacheDirs.SHARED), failures)
            assertFalse(owned.exists())
            val recovered = RecordingRevocations(application)
            recoverSharedPlaintextWipes(recovered) { _, error -> throw AssertionError(error) }
            assertEquals(listOf(owned.name), recovered.revoked)
            recoverSharedPlaintextWipes(recovered) { _, error -> throw AssertionError(error) }
            assertEquals(listOf(owned.name), recovered.revoked)
        }

    /** A filename prefix is stable within an install but differs for another install or account. */
    @Test
    fun prefixesCannotBeDerivedFromTheAccountRefAlone() {
        val otherKeyDir = File(application.cacheDir, "different-share-key").apply { mkdirs() }
        val otherInstall =
            object : ContextWrapper(application) {
                override fun getNoBackupFilesDir(): File = otherKeyDir
            }
        val prefix = sharedPlaintextPrefix(application, "alice")

        assertEquals(prefix, sharedPlaintextPrefix(ContextWrapper(application), "alice"))
        assertNotEquals(prefix, sharedPlaintextPrefix(application, "bob"))
        assertNotEquals(prefix, sharedPlaintextPrefix(otherInstall, "alice"))
        assertNotEquals(prefix, legacySharedPlaintextPrefix("alice"))
    }

    /** Live ownership protects the journal until native teardown, and a failed cleanup can be retried. */
    @Test
    fun replaysJournalAfterUnfinishedCleanup() =
        runBlocking {
            val context = RecordingRevocations(application)
            val account = "interrupted"
            val prefix = sharedPlaintextPrefix(application, account)
            val blocked = share(MediaCacheDirs.SHARED, prefix + "document_fixture.pdf")
            assertTrue(blocked.delete())
            assertTrue(blocked.mkdir())
            val child = File(blocked, "child").apply { writeText("test") }
            assertTrue(recordSharedPlaintextWipe(context, account))

            recoverSharedPlaintextWipes(context) { _, error -> throw AssertionError(error) }
            assertTrue(blocked.exists())
            assertTrue(context.revoked.isEmpty())
            val failures = mutableListOf<String>()
            wipeSharedPlaintext(context, account) { area, _ -> failures += area }
            assertTrue(MediaCacheDirs.SHARED in failures)

            assertTrue(child.delete())
            recoverSharedPlaintextWipes(context) { _, error -> throw AssertionError(error) }
            assertFalse(blocked.exists())
            assertEquals(blocked.name, context.revoked.last())
        }

    /** A native rejection leaves the account and its staged shares available after startup recovery. */
    @Test
    fun rejectedWipeDisarmsStartupRecovery() =
        runBlocking {
            val context = RecordingRevocations(application)
            val account = "retained"
            val prefix = sharedPlaintextPrefix(application, account)
            val file = share(MediaCacheDirs.SHARED, prefix + "document_fixture.pdf")
            assertTrue(recordSharedPlaintextWipe(context, account))
            assertTrue(discardSharedPlaintextWipe(context, account))

            recoverSharedPlaintextWipes(context) { _, error -> throw AssertionError(error) }

            assertTrue(file.exists())
            assertTrue(context.revoked.isEmpty())
        }

    /** Disappearing-message expiry and delete-for-everyone revoke grants and delete tracked shared_media copies. */
    @Test
    fun expiryAndDeletionRevokeGrantsAndDeleteTrackedSharedMediaCopies() =
        runBlocking {
            val context = RecordingRevocations(application)
            val expiringDocRef = sharedMediaFixtureRef("expiring.pdf", "application/pdf", "11".repeat(32))
            val deletedShareRef = sharedMediaFixtureRef("deleted.png", "image/png", "22".repeat(32))
            val retainedRef = sharedMediaFixtureRef("retained.pdf", "application/pdf", "33".repeat(32))
            val docFile =
                materializeDocumentAttachment(context, "alice", "msg-doc-expire", 0, expiringDocRef) {
                    "doc plaintext".encodeToByteArray()
                }
            val retainedFile =
                materializeDocumentAttachment(context, "alice", "msg-keep", 0, retainedRef) {
                    "keep plaintext".encodeToByteArray()
                }
            val sharedDir = File(context.cacheDir, MediaCacheDirs.SHARED)
            val beforeShare = sharedDir.listFiles().orEmpty().mapTo(HashSet()) { it.name }
            stageMessageShareStreams(
                context,
                "alice",
                listOf(MessageShareAttachmentSource.Confirmed(0, deletedShareRef, "msg-share-delete")),
            ) { AttachmentPlaintext.Bytes("share plaintext".encodeToByteArray()) }
            val shareFile = sharedDir.listFiles().orEmpty().single { it.name !in beforeShare }

            val expired =
                purgeMessageSharedPlaintext(
                    context = context,
                    messageIdsHex = emptySet(),
                    ciphertextSha256 = setOf(expiringDocRef.ciphertextSha256),
                ) { _, error -> throw AssertionError(error) }
            assertEquals(setOf(docFile.name), expired)
            assertFalse(docFile.exists())
            assertTrue(docFile.name in context.revoked)
            assertTrue(shareFile.exists())
            assertTrue(retainedFile.exists())

            val deleted =
                purgeMessageSharedPlaintext(
                    context = context,
                    messageIdsHex = setOf("msg-share-delete"),
                ) { _, error -> throw AssertionError(error) }
            assertEquals(setOf(shareFile.name), deleted)
            assertFalse(shareFile.exists())
            assertTrue(shareFile.name in context.revoked)
            assertTrue(retainedFile.exists())
        }

    /** Adjacent shares coalesce, but a newer share cannot postpone cleanup of a previous reader window. */
    @Test
    fun sharedFileExpiryIsIndependentOfMessageDeadlines() =
        runBlocking {
            val manager = WorkManager.getInstance(application)
            val now = System.currentTimeMillis() + 1_000L
            scheduleSharedFileCleanup(application, now)
            scheduleSharedFileCleanup(application, now)
            scheduleSharedFileCleanup(application, now + 60_000L)
            val timers = manager.getWorkInfosByTag(SHARED_CLEANUP_TAG).get()
            assertEquals(2, timers.size)
            assertTrue(timers.all { it.initialDelayMillis > AttachmentPlaintextCache.SHARED_READER_WINDOW_MILLIS })
            assertTrue(timers.all { it.periodicityInfo == null })
        }

    /** Expiry of a previous share must not mark an unpublished stream for deletion at chooser handoff. */
    @Test
    fun cleanupWaitsForAllStreamsBeforeStartingTheReaderWindow() =
        runBlocking {
            val context = RecordingRevocations(application)
            val directory = File(application.cacheDir, MediaCacheDirs.SHARED)
            val first = sharedMediaFixtureRef("first.pdf", "application/pdf", "11".repeat(32))
            val second = sharedMediaFixtureRef("second.pdf", "application/pdf", "22".repeat(32))
            val sources =
                listOf(
                    MessageShareAttachmentSource.Confirmed(0, first, "share-many"),
                    MessageShareAttachmentSource.Confirmed(1, second, "share-many"),
                )
            lateinit var waiting: File
            val staged =
                stageMessageShareStreams(context, "alice", sources) { source ->
                    if (source == sources.last()) {
                        waiting = directory.listFiles().orEmpty().single { it.isFile }
                        assertTrue(waiting.setLastModified(1_000L))
                        assertFalse(cleanSharedFiles(context))
                    }
                    AttachmentPlaintext.Bytes("shared".encodeToByteArray())
                }
            assertEquals(2, staged.streams.size)
            assertTrue(context.revoked.isEmpty())
            assertTrue(cleanSharedFiles(context))
            assertTrue(waiting.isFile)
            staged.deletePlaintext()
        }

    /** A slow download can take longer than the reader window of an earlier share. */
    @Test
    fun documentPublicationAndReuseRearmCleanupAfterAnEarlierWorkerFinishes() =
        runBlocking {
            val manager = WorkManager.getInstance(application)
            val ref = sharedMediaFixtureRef("late.pdf", "application/pdf", "33".repeat(32))
            scheduleSharedFileCleanup(application)
            val file =
                materializeDocumentAttachment(application, "alice", "slow", 0, ref) {
                    runPendingExpiry(manager)
                    "document".encodeToByteArray()
                }
            assertTrue(file.exists())
            assertEquals(1, pendingExpiry(manager).size)
            manager.cancelAllWorkByTag(SHARED_CLEANUP_TAG).result.get()
            val cached = materializeDocumentAttachment(application, "alice", "slow", 0, ref) { error("cache miss") }
            assertEquals(file, cached)
            assertEquals(1, pendingExpiry(manager).size)
        }

    /** No account or message deadline is present when the updated app inherits the prior version's transcript. */
    @Test
    fun startupArmsExpiryForFreshTranscriptFromBeforeUpdate() =
        runBlocking {
            val manager = WorkManager.getInstance(application)
            val transcript = share(ConversationTranscriptExport.CacheDirName, "prior.json")
            assertTrue(pendingExpiry(manager).isEmpty())
            reconcileSharedFileExpiry(application)
            assertTrue(transcript.exists())
            assertEquals(1, pendingExpiry(manager).size)
            val expired = System.currentTimeMillis() - AttachmentPlaintextCache.SHARED_READER_WINDOW_MILLIS - 5_000L
            assertTrue(transcript.setLastModified(expired))
            runPendingExpiry(manager)
            assertFalse(transcript.exists())
        }

    /** Finished requests do not protect a file published later in the same minute. */
    private fun pendingExpiry(manager: WorkManager): List<WorkInfo> {
        val requests = manager.getWorkInfosByTag(SHARED_CLEANUP_TAG).get()
        return requests.filterNot { it.state.isFinished }
    }

    /** Complete a real WorkManager wake while the test controls the reader and publication clocks. */
    private suspend fun runPendingExpiry(manager: WorkManager) {
        val request = pendingExpiry(manager).single()
        checkNotNull(WorkManagerTestInitHelper.getTestDriver(application)).setInitialDelayMet(request.id)
        val state = { checkNotNull(manager.getWorkInfoById(request.id).get()).state }
        withTimeout(5_000L) {
            while (!state().isFinished) delay(10L)
        }
        assertEquals(WorkInfo.State.SUCCEEDED, state())
    }

    /** A missing MDK runtime must not strand old transcripts or cut short a fresh reader's grant. */
    @Test
    fun cleanupRevokesExpiredTranscriptsAndRetriesFailedGrants() =
        runBlocking {
            val stale = share(ConversationTranscriptExport.CacheDirName, "expired.json")
            val fresh = share(ConversationTranscriptExport.CacheDirName, "fresh.json")
            val age = AttachmentPlaintextCache.SHARED_READER_WINDOW_MILLIS
            assertTrue(stale.setLastModified(System.currentTimeMillis() - age - 5_000L))
            assertFalse(cleanSharedFiles(RecordingRevocations(application, fail = true)))
            assertFalse(stale.exists())
            val retry = RecordingRevocations(application)
            assertTrue(cleanSharedFiles(retry))
            assertTrue(fresh.exists())
            assertEquals(listOf(stale.name), retry.revoked)
        }

    /** Age-based shared_media sweep revokes grants and deletes only files older than the threshold. */
    @Test
    fun agedSharedMediaSweepRevokesGrantsAndDeletesExpiredFilesOnly() {
        val context = RecordingRevocations(application)
        val prefix = sharedPlaintextPrefix(context, "alice")
        val stale = share(MediaCacheDirs.SHARED, prefix + "document_stale.pdf")
        val fresh = share(MediaCacheDirs.SHARED, prefix + "document_fresh.pdf")
        val now = System.currentTimeMillis()
        assertTrue(stale.setLastModified(now - 60_000L))
        assertTrue(fresh.setLastModified(now))

        sweepAgedSharedMedia(context, maxAgeMillis = 10_000L)

        assertFalse(stale.exists())
        assertTrue(fresh.exists())
        assertEquals(listOf(stale.name), context.revoked)
    }

    /** Cold-start sweep deletes crash-orphaned draft playbacks and persisted voice files regardless of age. */
    @Test
    fun startupReapsOrphanedVoiceDraftPlaybacksRegardlessOfAge() {
        val voiceDir = File(application.cacheDir, MediaCacheDirs.VOICE).apply { mkdirs() }
        val orphan =
            File(voiceDir, "${VoiceDraftCipher.EPHEMERAL_PLAYBACK_PREFIX}orphan.${VoiceRecorder.FILE_EXTENSION}")
                .apply { writeText("decrypted draft") }
        val received = File(voiceDir, "voice_recent.${VoiceRecorder.FILE_EXTENSION}").apply { writeText("voice") }

        sweepStaleSharedMedia(application, maxAgeMillis = Long.MAX_VALUE)

        assertFalse(orphan.exists())
        assertFalse(received.exists())
    }

    /** Profile QR share cleans up its staged file immediately when screen ownership is lost (#5132). */
    @Test
    fun shareProfileCardDeletesStagedFileWhenOwnershipLost() =
        runBlocking {
            val sharedDir =
                File(application.cacheDir, MediaCacheDirs.SHARED).apply {
                    deleteRecursively()
                    mkdirs()
                }
            val appState =
                WhiteNoiseAppState(
                    context = application,
                    draftStore = DraftStore.forContext(application),
                    accountIdHexResolver = { null },
                    accounts = emptyList(),
                    activeAccountRef = "alice",
                )
            appState.shareProfileCard(
                context = application,
                accountRef = "alice",
                spec =
                    QrShareCardSpec(
                        headline = "On White Noise? Message me here.",
                        qrPayload = "marmot://profile/npub1${"q".repeat(58)}?from=qr",
                        displayName = "Ada",
                    ),
                fallbackText = "https://example.test/profile",
                title = "Share profile",
                isCurrent = { false },
            )
            assertEquals(emptyList<String>(), sharedDir.listFiles()?.map(File::getName).orEmpty())
        }

    /** A backward wall-clock step during the same wake bucket retries instead of dropping cleanup via KEEP. */
    @Test
    fun sharedFileCleanupWorkerRetriesOnSameWakeBucketAfterBackwardClockStep() =
        runBlocking {
            WorkManagerTestInitHelper.initializeTestWorkManager(application)
            val transcript = share(ConversationTranscriptExport.CacheDirName, "recent_transcript.txt")
            val wake = sharedFileCleanupWakeBucket(transcript.lastModified())
            val worker =
                TestListenableWorkerBuilder<SharedFileCleanupWorker>(application)
                    .setInputData(workDataOf(KEY_SHARED_CLEANUP_WAKE_MS to wake))
                    .build()

            assertEquals(ListenableWorker.Result.retry(), worker.doWork())
            assertTrue(transcript.exists())
        }

    /** Legacy workers queued before wake_ms input existed retry when a sweep retains a share. */
    @Test
    fun sharedFileCleanupWorkerRetriesLegacyEmptyInputWhenShareRetained() =
        runBlocking {
            WorkManagerTestInitHelper.initializeTestWorkManager(application)
            val transcript = share(ConversationTranscriptExport.CacheDirName, "legacy_recent_transcript.txt")
            val worker = TestListenableWorkerBuilder<SharedFileCleanupWorker>(application).build()

            assertEquals(ListenableWorker.Result.retry(), worker.doWork())
            assertTrue(transcript.exists())
        }

    private fun sharedMediaFixtureRef(
        fileName: String,
        mediaType: String,
        ciphertextSha256: String,
    ) = attachmentReference(
        locators = listOf(MediaLocatorFfi("blossom-v1", "https://media.example/$fileName")),
        ciphertextSha256 = ciphertextSha256,
        plaintextSha256 = "bb".repeat(32),
        nonceHex = "cc".repeat(12),
        fileName = fileName,
        mediaType = mediaType,
    )

    private fun share(
        directory: String,
        name: String,
    ): File =
        File(File(application.cacheDir, directory).apply { mkdirs() }, name)
            .apply { writeText("test share") }

    private class RecordingRevocations(
        base: Context,
        private val fail: Boolean = false,
    ) : ContextWrapper(base) {
        val revoked = mutableListOf<String>()

        override fun revokeUriPermission(
            uri: Uri,
            modeFlags: Int,
        ) {
            assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION, modeFlags)
            revoked += requireNotNull(uri.lastPathSegment)
            if (fail) throw SecurityException("test revocation failure")
        }
    }
}
