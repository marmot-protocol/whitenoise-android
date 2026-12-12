package dev.ipf.whitenoise.android.media

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import dev.ipf.marmotkit.MediaLocatorFfi
import dev.ipf.whitenoise.android.FileProviderStrategyCacheRule
import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.core.ConversationTranscriptExport
import dev.ipf.whitenoise.android.ui.conversation.media.MessageShareAttachmentSource
import dev.ipf.whitenoise.android.ui.conversation.media.materializeDocumentAttachment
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
}
