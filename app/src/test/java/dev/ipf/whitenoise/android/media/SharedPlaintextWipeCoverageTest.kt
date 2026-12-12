package dev.ipf.whitenoise.android.media

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import dev.ipf.marmotkit.MediaLocatorFfi
import dev.ipf.whitenoise.android.FileProviderStrategyCacheRule
import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.core.ConversationTranscriptExport
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.ui.conversation.media.MessageShareAttachmentSource
import dev.ipf.whitenoise.android.ui.conversation.media.materializeDocumentAttachment
import dev.ipf.whitenoise.android.ui.conversation.media.shareVideo
import dev.ipf.whitenoise.android.ui.conversation.media.stageMessageShareStreams
import dev.ipf.whitenoise.android.ui.conversation.media.sweepAgedSharedMedia
import dev.ipf.whitenoise.android.ui.conversation.media.sweepStaleSharedMedia
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.attachmentReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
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
import java.io.IOException
import java.lang.reflect.Proxy
import javax.xml.parsers.DocumentBuilderFactory

@RunWith(RobolectricTestRunner::class)
// Drive recovery explicitly so Application.onCreate cannot consume the journal before the assertion.
@Config(sdk = [36], application = Application::class)
class SharedPlaintextWipeCoverageTest {
    @get:Rule
    val strategyCache = FileProviderStrategyCacheRule()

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
            val profileCard = share(MediaCacheDirs.SHARED, "profile_card_1.png")
            val staleWriter = captureSharedPlaintextWrite("alice")

            wipeSharedPlaintext(context, "alice") { _, error -> throw AssertionError(error) }

            assertEquals(setOf(owned.name, transcript.name, legacy.name, oldScoped.name), context.revoked.toSet())
            assertTrue(listOf(owned, transcript, legacy, oldScoped).none(File::exists))
            assertTrue(listOf(other, profileCard).all(File::exists))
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
            val owned = share(MediaCacheDirs.SHARED, sharedPlaintextPrefix(context, "bob") + "document.pdf")
            assertTrue(recordSharedPlaintextWipe(context, "bob", includeUnscoped = false))

            wipeSharedPlaintext(context, "bob", includeUnscoped = false) { _, error ->
                throw AssertionError(error)
            }

            assertTrue(legacy.exists())
            assertFalse(owned.exists())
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

    /** Pending-send shares rebound on confirmation are purged by canonical message ID and ciphertext hash. */
    @Test
    fun pendingSharesRebindToConfirmedIdAndCiphertextHashForPurge() =
        runBlocking {
            val context = RecordingRevocations(application)
            val sharedDir = File(context.cacheDir, MediaCacheDirs.SHARED)
            val before = sharedDir.listFiles().orEmpty().mapTo(HashSet()) { it.name }
            val pending =
                PendingAttachment(
                    plaintextBytes = "pending bytes".encodeToByteArray(),
                    mediaType = "image/png",
                    fileName = "a.png",
                )
            stageMessageShareStreams(
                context,
                "alice",
                listOf(MessageShareAttachmentSource.Retained(0, pending, "temp-msg-1")),
            ) { AttachmentPlaintext.Bytes("pending bytes".encodeToByteArray()) }
            val staged = sharedDir.listFiles().orEmpty().single { it.name !in before }
            val hash = "44".repeat(32)

            rebindSharedMediaMessageId(context, "temp-msg-1", "confirmed-msg-1", listOf(hash))

            val purged =
                purgeMessageSharedPlaintext(context, emptySet(), setOf(hash)) { _, err ->
                    throw AssertionError(err)
                }
            assertEquals(setOf(staged.name), purged)
            assertFalse(staged.exists())
            assertTrue(staged.name in context.revoked)
        }

    /** A video fence captured before materialization refuses to stage or dispatch after message removal. */
    @Test
    fun shareVideoRefusesToStageAfterPreMaterializationFenceIsTripped() =
        runBlocking {
            val context = RecordingRevocations(application)
            val source = File(context.cacheDir, "held-video.mp4").apply { writeText("video plaintext") }
            val fence = AttachmentCachePublication.captureMessageFence()
            val sharedDir = File(context.cacheDir, MediaCacheDirs.SHARED)
            val before = sharedDir.listFiles().orEmpty().mapTo(HashSet()) { it.name }

            purgeMessageSharedPlaintext(context, setOf("vid-msg-1"), setOf("55".repeat(32)))
            val result =
                runCatching {
                    shareVideo(
                        context = context,
                        source = source,
                        fileName = "clip.mp4",
                        mediaType = "video/mp4",
                        chooserTitle = "Share",
                        accountRef = "alice",
                        messageIdHex = "vid-msg-1",
                        ciphertextSha256 = "55".repeat(32),
                        messageFence = fence,
                    )
                }

            assertTrue(result.exceptionOrNull() is CancellationException)
            val after = sharedDir.listFiles().orEmpty().mapTo(HashSet()) { it.name }
            assertEquals(before, after)
        }

    /** Recording past the index cap revokes and deletes overflow copies instead of silently dropping live entries. */
    @Test
    fun indexOverflowRevokesAndDeletesEvictedCopiesSoNoLiveCopyIsUntracked() =
        runBlocking {
            val context = RecordingRevocations(application)
            val prefix = sharedPlaintextPrefix(context, "alice")
            val created =
                (0 until 514).map { idx ->
                    val file = share(MediaCacheDirs.SHARED, "${prefix}message_$idx.txt")
                    file.setLastModified(1_000L + idx * 10L)
                    recordSharedMediaMessageFile(context, file, messageIdHex = "msg-$idx", ciphertextSha256 = null)
                    file
                }

            assertFalse("oldest overflow file must be deleted when evicted", created[0].exists())
            assertFalse("second overflow file must be deleted when evicted", created[1].exists())
            assertTrue(created[0].name in context.revoked)
            assertTrue(created[1].name in context.revoked)
            assertTrue("newest file remains live and tracked", created.last().exists())
            val purged = purgeMessageSharedPlaintext(context, setOf("msg-513"))
            assertEquals(setOf(created.last().name), purged)
            assertFalse(created.last().exists())
        }

    /** One-time upgrade cleanup retires unindexed legacy attachment copies while keeping drafts and cards. */
    @Test
    fun upgradeMigrationRetiresUnindexedLegacyAttachmentCopiesAndPreservesDraftsAndCards() {
        val context = RecordingRevocations(application)
        val prefix = sharedPlaintextPrefix(context, "alice")
        val legacyDoc = share(MediaCacheDirs.SHARED, "${prefix}document_legacy.pdf")
        val legacyShare = share(MediaCacheDirs.SHARED, "${prefix}share_legacy.mp4")
        val unscopedMessage = share(MediaCacheDirs.SHARED, "message_legacy.png")
        val indexed = share(MediaCacheDirs.SHARED, "${prefix}message_indexed.png")
        recordSharedMediaMessageFile(context, indexed, messageIdHex = "msg-indexed")
        val draft = share(MediaCacheDirs.SHARED, "${prefix}collection-${"b".repeat(32)}-0.jpg")
        val card = share(MediaCacheDirs.SHARED, "profile_card_keep.png")
        val unrelated = share(MediaCacheDirs.SHARED, "unrelated_export.txt")

        sweepStaleSharedMedia(context, maxAgeMillis = Long.MAX_VALUE)

        assertTrue(listOf(legacyDoc, legacyShare, unscopedMessage).none(File::exists))
        assertEquals(setOf(legacyDoc.name, legacyShare.name, unscopedMessage.name), context.revoked.toSet())
        assertTrue(listOf(indexed, draft, card, unrelated).all(File::exists))
    }

    /** Failed durable index persistence deletes the staged file before any URI can be handed off. */
    @Test
    fun failedDurableIndexCommitDeletesStagedFileBeforeHandoff() =
        runBlocking {
            val failingContext = FailingIndexCommitContext(application)
            val sharedDir = File(failingContext.cacheDir, MediaCacheDirs.SHARED)
            val before = sharedDir.listFiles().orEmpty().mapTo(HashSet()) { it.name }
            val ref = sharedMediaFixtureRef("secret.pdf", "application/pdf", "66".repeat(32))

            val docFailure =
                runCatching {
                    materializeDocumentAttachment(failingContext, "alice", "msg-fail-doc", 0, ref) {
                        "secret doc".encodeToByteArray()
                    }
                }.exceptionOrNull()
            val shareFailure =
                runCatching {
                    stageMessageShareStreams(
                        failingContext,
                        "alice",
                        listOf(MessageShareAttachmentSource.Confirmed(0, ref, "msg-fail-share")),
                    ) { AttachmentPlaintext.Bytes("secret share".encodeToByteArray()) }
                }.exceptionOrNull()

            assertTrue("document materialization must fail on index commit failure", docFailure is IOException)
            assertTrue("outbound share staging must fail on index commit failure", shareFailure is IOException)
            assertEquals(before, sharedDir.listFiles().orEmpty().mapTo(HashSet()) { it.name })
        }

    /** Rebind uses the share's own fence generation so unrelated purges do not delete fresh shares. */
    @Test
    fun rebindPreservesFreshPendingShareAfterUnrelatedPurgesRaiseFenceFloor() =
        runBlocking {
            val context = RecordingRevocations(application)
            val sharedDir = File(context.cacheDir, MediaCacheDirs.SHARED)
            AttachmentCachePublication.fenceMessagePublications((0..1030).map { "unrelated-purge-$it" })
            val before = sharedDir.listFiles().orEmpty().mapTo(HashSet()) { it.name }
            val pending =
                PendingAttachment(
                    plaintextBytes = "fresh".encodeToByteArray(),
                    mediaType = "image/png",
                    fileName = "fresh.png",
                )
            stageMessageShareStreams(
                context,
                "alice",
                listOf(MessageShareAttachmentSource.Retained(0, pending, "temp-after-floor")),
            ) { AttachmentPlaintext.Bytes("fresh".encodeToByteArray()) }
            val staged = sharedDir.listFiles().orEmpty().single { it.name !in before }
            val hash = "77".repeat(32)

            rebindSharedMediaMessageId(context, "temp-after-floor", "confirmed-after-floor", listOf(hash))

            assertTrue("fresh share staged after floor advance must survive rebind", staged.exists())
            assertFalse(staged.name in context.revoked)
            val purged = purgeMessageSharedPlaintext(context, setOf("confirmed-after-floor"))
            assertEquals(setOf(staged.name), purged)
            assertFalse(staged.exists())
        }

    /** Failed durable persistence during rebind revokes and deletes affected pending shares. */
    @Test
    fun failedRebindCommitRevokesAndDeletesAffectedPendingShares() =
        runBlocking {
            val recording = RecordingRevocations(application)
            val sharedDir = File(recording.cacheDir, MediaCacheDirs.SHARED)
            val before = sharedDir.listFiles().orEmpty().mapTo(HashSet()) { it.name }
            val pending =
                PendingAttachment(
                    plaintextBytes = "secret".encodeToByteArray(),
                    mediaType = "image/png",
                    fileName = "secret.png",
                )
            stageMessageShareStreams(
                recording,
                "alice",
                listOf(MessageShareAttachmentSource.Retained(0, pending, "temp-fail-rebind")),
            ) { AttachmentPlaintext.Bytes("secret".encodeToByteArray()) }
            val staged = sharedDir.listFiles().orEmpty().single { it.name !in before }
            val failingContext = FailingIndexCommitContext(recording)

            rebindSharedMediaMessageId(
                failingContext,
                "temp-fail-rebind",
                "confirmed-fail-rebind",
                listOf("88".repeat(32)),
            )

            assertFalse("affected copy must be deleted when rebind persistence fails", staged.exists())
            assertTrue("affected grant must be revoked when rebind persistence fails", staged.name in recording.revoked)
        }

    /** Local ACCEPTED_PENDING acceptance persists the canonical rebind before returning to prevent restart orphans. */
    @Test
    fun acceptedPendingPersistsPendingSharedMediaRebindAtAcceptance() {
        val mediaSource =
            appModuleFile("src/main/java/dev/ipf/whitenoise/android/state/ConversationControllerMedia.kt").readText()
        val acceptedBlock =
            mediaSource
                .substringAfter("SendAcceptDispositionFfi.ACCEPTED_PENDING")
                .substringBefore("val imetaTags")
        assertTrue(
            "ACCEPTED_PENDING must persist pending shared media rebind with canonical id and references",
            "rebindPendingSharedMediaNow(tempId, it, references)" in acceptedBlock,
        )
    }

    /** FileProvider XML must not export the unused video_attachments cache directory. */
    @Test
    fun filePathsXmlOmitsVideoAttachments() {
        val document =
            DocumentBuilderFactory
                .newInstance()
                .newDocumentBuilder()
                .parse(appModuleFile("src/main/res/xml/file_paths.xml"))
        val nodes = document.documentElement.childNodes
        for (index in 0 until nodes.length) {
            val attrs = nodes.item(index).attributes ?: continue
            val name = attrs.getNamedItem("name")?.nodeValue.orEmpty()
            val path = attrs.getNamedItem("path")?.nodeValue.orEmpty()
            assertFalse("file_paths.xml must not declare name=video_attachments", name == "video_attachments")
            assertFalse("file_paths.xml must not expose video_attachments", "video_attachments" in path)
        }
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

    private class FailingIndexCommitContext(
        base: Context,
    ) : ContextWrapper(base) {
        override fun getSharedPreferences(
            name: String?,
            mode: Int,
        ): SharedPreferences {
            val delegate = super.getSharedPreferences(name, mode)
            if (name != WIPE_PREFERENCES) return delegate
            return Proxy.newProxyInstance(
                SharedPreferences::class.java.classLoader,
                arrayOf(SharedPreferences::class.java),
            ) { _, method, args ->
                if (method.name == "edit") {
                    val editor = delegate.edit()
                    Proxy.newProxyInstance(
                        SharedPreferences.Editor::class.java.classLoader,
                        arrayOf(SharedPreferences.Editor::class.java),
                    ) { proxy, editorMethod, editorArgs ->
                        when (editorMethod.name) {
                            "commit" -> false
                            else -> {
                                val res = editorMethod.invoke(editor, *(editorArgs ?: emptyArray()))
                                if (res === editor) proxy else res
                            }
                        }
                    }
                } else {
                    method.invoke(delegate, *(args ?: emptyArray()))
                }
            } as SharedPreferences
        }
    }
}
