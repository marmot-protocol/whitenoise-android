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
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.ui.conversation.media.MessageShareAttachmentSource
import dev.ipf.whitenoise.android.ui.conversation.media.materializeDocumentAttachment
import dev.ipf.whitenoise.android.ui.conversation.media.shareVideo
import dev.ipf.whitenoise.android.ui.conversation.media.stageMessageShareStreams
import dev.ipf.whitenoise.android.ui.conversation.media.sweepStaleSharedMedia
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.attachmentReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

/** Covers shared_media message indexing, rebind, eviction, fencing, and FileProvider export boundaries (#5134). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class SharedMediaPurgeTest {
    @get:Rule
    val strategyCache = FileProviderStrategyCacheRule()

    @get:Rule
    val cleanup: org.junit.rules.TestRule = ShareCleanupRule()

    private val application: Context = RuntimeEnvironment.getApplication()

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

    /** Until the index is rewritten for a confirmed send, removing its message still finds the copy shared before. */
    @Test
    fun copySharedWhileSendingIsPurgedBeforeItsIndexIsRewritten() =
        runBlocking {
            val prefix = sharedPlaintextPrefix(application, "alice")
            val copies =
                listOf("deleted", "expired", "kept").associateWith { name ->
                    share(MediaCacheDirs.SHARED, "${prefix}message_$name.txt").also {
                        recordSharedMediaMessageFile(application, it, messageIdHex = "temp-$name")
                    }
                }
            val hash = "66".repeat(32)
            recordPendingSharedMediaRebind("temp-deleted", "confirmed-deleted")
            recordPendingSharedMediaRebind("temp-expired", "confirmed-expired", listOf("67".repeat(32), hash))
            recordPendingSharedMediaRebind("temp-kept", "confirmed-kept", listOf("68".repeat(32)))

            val purged = purgeMessageSharedPlaintext(application, setOf("confirmed-deleted"), setOf(hash))
            assertEquals(setOf("deleted", "expired").mapTo(HashSet()) { copies.getValue(it).name }, purged)
            assertEquals(listOf("kept"), copies.filterValues(File::exists).keys.toList())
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
    ) : ContextWrapper(base) {
        val revoked = mutableListOf<String>()

        override fun revokeUriPermission(
            uri: Uri,
            modeFlags: Int,
        ) {
            assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION, modeFlags)
            revoked += requireNotNull(uri.lastPathSegment)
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
