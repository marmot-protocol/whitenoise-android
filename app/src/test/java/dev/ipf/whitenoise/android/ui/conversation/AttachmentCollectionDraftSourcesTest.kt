package dev.ipf.whitenoise.android.ui.conversation

import android.net.Uri
import dev.ipf.whitenoise.android.media.AttachmentPlaintextCache
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.state.ATTACHMENT_COLLECTION_JOURNAL_TTL_MS
import dev.ipf.whitenoise.android.state.AttachmentCollectionJournal
import dev.ipf.whitenoise.android.state.AttachmentCollectionOperation
import dev.ipf.whitenoise.android.state.AttachmentCollectionRegistry
import dev.ipf.whitenoise.android.state.CollectionAdmissionResult
import dev.ipf.whitenoise.android.state.CollectionChunkState
import dev.ipf.whitenoise.android.state.CollectionDraftSourceFiles
import dev.ipf.whitenoise.android.state.CollectionItemState
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.ACCOUNT_REF
import dev.ipf.whitenoise.android.state.DraftStoredFile
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.state.StagedSendHandover
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.state.awaitAttachmentCollectionJournal
import dev.ipf.whitenoise.android.state.joinScopesAndResetMain
import dev.ipf.whitenoise.android.state.mediaSendReconciliationAppState
import dev.ipf.whitenoise.android.state.withChunkState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** Exercises the operation's sources at the same seam where the composer hands them off. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AttachmentCollectionDraftSourcesTest {
    /** A process stop during a pending send must not leave a collection the user can Resume. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun withheldHandoverDoesNotJournalAnOperation() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val app = mediaSendReconciliationAppState()
            val context = app.appContext
            val registry = app.attachmentCollections
            val group = "waiting-for-admission"
            val request = CollectionSendRequest(emptyList(), listOf(Uri.parse("content://fixture/file")), null)
            val operation = planCollectionOperation(context, ACCOUNT_REF, group, request, registry.now())
            val admission = registry.admissions.begin(ACCOUNT_REF, group)
            val waiting = CompletableDeferred<Unit>()
            val decision = CompletableDeferred<Boolean>()
            val journal = AttachmentCollectionJournal(context.noBackupFilesDir)
            var claimed = false
            try {
                val send =
                    async {
                        app.admitCollectionOperation(
                            ACCOUNT_REF,
                            app.mediaUploadSessionEpoch(),
                            operation,
                            admission,
                            canQueue = { true },
                            claimHandover = {
                                claimed = true
                                true
                            },
                            awaitHandoverAdmission = {
                                waiting.complete(Unit)
                                decision.await()
                            },
                        )
                    }
                waiting.await()
                assertFalse(claimed)
                assertFalse(registry.operations.value.containsKey(operation.id))
                assertTrue(journal.read(ACCOUNT_REF, group).isEmpty())

                decision.complete(false)
                assertEquals(CollectionAdmissionResult.ROUTE_CHANGED, send.await())
                assertTrue(journal.read(ACCOUNT_REF, group).isEmpty())
                assertFalse(claimed)
            } finally {
                decision.complete(false)
                registry.admissions.release(admission)
                joinScopesAndResetMain(app)
            }
        }

    /** A credential check started during staging can let the original send finish. */
    @Test
    fun lateValidCredentialCheckPublishesTheStagedCollectionOnce() = checkLateHandover(credentialValid = true)

    /** An unclear credential check leaves the shelf with the composer. */
    @Test
    fun lateIndeterminateCredentialCheckLeavesNoResumableCollection() = checkLateHandover(credentialValid = false)

    /** A valid credential check cannot make a changed destination current. */
    @Test
    fun routeChangeDuringLateCredentialCheckLeavesNoResumableCollection() {
        checkLateHandover(credentialValid = true, routeCurrent = false)
    }

    /** Holds the second admission check after IO and reads the journal as recovery would. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun checkLateHandover(
        credentialValid: Boolean,
        routeCurrent: Boolean = true,
    ) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val app = mediaSendReconciliationAppState()
        val context = app.appContext
        val registry = app.attachmentCollections
        val group = "late-credential-check"
        val waiting = CompletableDeferred<Unit>()
        val decision = CompletableDeferred<Boolean>()
        var current = true
        var admissionChecks = 0
        var claims = 0
        val handover =
            StagedSendHandover(
                claimHandover = {
                    claims++
                    decision.isCompleted && credentialValid
                },
                awaitHandoverAdmission = {
                    if (++admissionChecks == 1) {
                        true
                    } else {
                        waiting.complete(Unit)
                        decision.await()
                    }
                },
            )
        val request = translatedCollectionRequest(handover) { current }
        val plan = planCollectionOperation(context, ACCOUNT_REF, group, request, registry.now())
        val operation = plan.copy(sentEarly = true)
        val admission = registry.admissions.begin(ACCOUNT_REF, group)
        val journal = AttachmentCollectionJournal(context.noBackupFilesDir)
        try {
            val epoch = app.mediaUploadSessionEpoch()
            val send = async { app.admitCollectionOperation(request, operation, epoch, admission) }
            val reachedLateCheck =
                select {
                    waiting.onAwait { true }
                    send.onAwait { false }
                }
            assertTrue("journal staging must reach the second admission check", reachedLateCheck)
            assertEquals(0, claims)
            assertHiddenFromRecovery(registry, journal, operation)

            current = routeCurrent
            decision.complete(credentialValid)
            val expected = credentialValid && routeCurrent
            val result = if (expected) CollectionAdmissionResult.ADMITTED else CollectionAdmissionResult.ROUTE_CHANGED
            assertEquals(result, send.await())
            withContext(Dispatchers.IO) { awaitAttachmentCollectionJournal() }
            assertEquals(if (expected) 1 else 0, claims)
            assertEquals(expected, registry.operations.value.containsKey(operation.id))
            val recovered = journal.read(ACCOUNT_REF, group).map { it.id }
            assertEquals(if (expected) listOf(operation.id) else emptyList(), recovered)
        } finally {
            decision.complete(false)
            registry.admissions.release(admission)
            registry.discard(operation.id)
            withContext(Dispatchers.IO) { awaitAttachmentCollectionJournal() }
            joinScopesAndResetMain(app)
        }
    }

    /** Checks in-process restore and a fresh journal reader while the send still has no owner. */
    private suspend fun assertHiddenFromRecovery(
        registry: AttachmentCollectionRegistry,
        journal: AttachmentCollectionJournal,
        operation: AttachmentCollectionOperation,
    ) {
        assertFalse(registry.operations.value.containsKey(operation.id))
        assertTrue(journal.read(operation.accountRef, operation.groupIdHex).isEmpty())
        val restored = withContext(Dispatchers.IO) { registry.journaledFor(operation.accountRef, operation.groupIdHex) }
        assertTrue(restored.isEmpty())
    }

    /** A translated attachment send with a route guard that the test can revoke during the wait. */
    private fun translatedCollectionRequest(
        handover: StagedSendHandover,
        canQueue: () -> Boolean,
    ): CollectionSendRequest =
        CollectionSendRequest(
            emptyList(),
            listOf(Uri.parse("content://fixture/file")),
            "translated",
            sendAdmission = StagedSendAdmission(canQueue = canQueue, handover = handover),
        )

    /** Both stored bodies stay readable from the journal after the composer releases its presentation files. */
    @Test
    fun laterDocumentRemainsReadableAfterComposerLeavesAndJournalReopens() =
        runTest {
            val context = RuntimeEnvironment.getApplication()
            val composer = File(context.cacheDir, "composer_paste/native_drafts")
            assertTrue(composer.mkdirs() || composer.isDirectory)
            val originals = listOf("first.zip", "second.zip").map { File(composer, it) }
            val bodies = listOf(byteArrayOf(1, 2, 3), byteArrayOf(4, 5, 6))
            originals.zip(bodies).forEach { (file, bytes) -> file.writeBytes(bytes) }
            val shelf = originals.map(Uri::fromFile)
            val prepared =
                shelf
                    .mapIndexed { index, uri ->
                        uri to
                            PendingAttachment(
                                byteArrayOf(),
                                "application/zip",
                                originals[index].name,
                                draftFile = DraftStoredFile("document-$index", bodies[index].size.toLong()),
                            )
                    }.toMap()
            val request = CollectionSendRequest(emptyList(), shelf, null, preparedDocuments = prepared)
            val plan = planCollectionOperation(context, "account", "group", request, NOW)
            val sources = CollectionDraftSourceFiles(context.cacheDir)
            val journal = AttachmentCollectionJournal(context.noBackupFilesDir, { NOW }, draftSources = sources)
            val copied = mutableListOf<File>()
            try {
                val owned =
                    ownCollectionDraftSources(context, plan, request) { pending, target ->
                        val index = checkNotNull(pending.draftFile).attachmentId.substringAfterLast('-').toInt()
                        target.writeBytes(bodies[index])
                        copied += target
                        true
                    }
                assertTrue(journal.write(owned))
                assertEquals(2, owned.chunks.size)
                assertTrue(composer.deleteRecursively())
                val shared = File(context.cacheDir, MediaCacheDirs.SHARED)
                val ordinaryShare = File(shared, "ordinary.zip").apply { writeBytes(byteArrayOf(1, 2)) }
                AttachmentPlaintextCache.trimDirectoryToByteCap(shared, maxBytes = 0)
                assertFalse(ordinaryShare.exists())
                assertTrue(copied.all(File::exists))

                val reopened = journal.read("account", "group").single()
                val laterUri = Uri.parse(reopened.items[1].uri)
                val laterBytes = context.contentResolver.openInputStream(laterUri)?.use { it.readBytes() }

                assertArrayEquals(bodies[1], laterBytes)
                journal.delete("account", "group", plan.id)
                assertTrue(copied.none(File::exists))
            } finally {
                journal.delete("account", "group", plan.id)
                composer.deleteRecursively()
            }
        }

    /** A blocked collection keeps its private sources across both expiry entry points until discard. */
    @Test
    fun expiryKeepsBlockedSourcesUntilDiscard() {
        val context = RuntimeEnvironment.getApplication()
        var now = NOW
        val request = CollectionSendRequest(emptyList(), listOf(Uri.parse("content://fixture/file")), null)
        val operation = planCollectionOperation(context, "account", "group", request, now)
        val blocked =
            operation.withChunkState(
                operation.chunks.single().id,
                CollectionChunkState.FAILED,
                CollectionItemState.FAILED,
                now,
            )
        val sources = CollectionDraftSourceFiles(context.cacheDir)
        val journal = AttachmentCollectionJournal(context.noBackupFilesDir, { now }, draftSources = sources)
        val registry = AttachmentCollectionRegistry(journal) { now }
        val file = sources.fileFor(context, blocked, 0, ".bin")
        checkNotNull(file.parentFile).mkdirs()
        file.writeBytes(byteArrayOf(1))
        try {
            assertTrue(registry.start(blocked))
            assertTrue(journal.write(blocked.copy(id = "unclaimed")))
            now += ATTACHMENT_COLLECTION_JOURNAL_TTL_MS + 1
            registry.sweepExpired()
            assertTrue(registry.journaledFor("account", "group").isEmpty())
            assertTrue(registry.journaledFor("account", "other").isEmpty())
            assertTrue(file.exists())
            val records = File(context.noBackupFilesDir, "attachment_collections")
            assertEquals(1, records.walkTopDown().count(File::isFile))
            registry.discard(blocked.id)
            awaitAttachmentCollectionJournal()
            assertFalse(file.exists())
        } finally {
            journal.delete("account", "group", blocked.id)
        }
    }

    /** A custom native MIME survives an image-like display name and uses the ordinary raw-document reader. */
    @Test
    fun restoredStoredDocumentKeepsItsMimeAndBytes() =
        runTest {
            val app = mediaSendReconciliationAppState()
            val context = app.appContext
            val mime = "application/x-whitenoise-fixture"
            val body = byteArrayOf(4, 5, 6)
            val picked = Uri.parse("content://fixture/fake.png")
            val pending =
                PendingAttachment(
                    byteArrayOf(),
                    mime,
                    "fake.png",
                    draftFile = DraftStoredFile("native-id", body.size.toLong()),
                )
            val request =
                CollectionSendRequest(emptyList(), listOf(picked), null, preparedDocuments = mapOf(picked to pending))
            val operation = planCollectionOperation(context, "account", "group", request, NOW)
            val journal =
                AttachmentCollectionJournal(
                    context.noBackupFilesDir,
                    { NOW },
                    draftSources = CollectionDraftSourceFiles(context.cacheDir),
                )
            try {
                val owned =
                    ownCollectionDraftSources(context, operation, request) { _, target ->
                        target.writeBytes(body)
                        true
                    }
                assertTrue(journal.write(owned))
                val restored =
                    journal
                        .read("account", "group")
                        .single()
                        .items
                        .single()
                val uri = Uri.parse(restored.uri)
                val stored = checkNotNull(restored.storedDraft)
                assertEquals("native-id", stored.attachmentId)
                val read =
                    ConversationAttachmentReader(app, context)
                        .readPickedDocuments(listOf(uri), ownedMime = mapOf(uri to stored.mediaType))
                        .attachments
                        .single()
                assertEquals("fake.png", read.fileName)
                assertEquals(mime, read.mediaType)
                assertArrayEquals(body, read.plaintextBytes)
            } finally {
                journal.delete("account", "group", operation.id)
                app.mutationsScope.cancel()
            }
        }

    private companion object {
        const val NOW = 1_765_000_000_000L
    }
}
