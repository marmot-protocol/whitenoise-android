package dev.ipf.whitenoise.android.share

import android.net.Uri
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.whitenoise.android.ui.conversation.ImportedShareComposerShelf
import dev.ipf.whitenoise.android.ui.conversation.ImportedShareIdentity
import dev.ipf.whitenoise.android.ui.conversation.RestoredConversationAttachments
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import dev.ipf.whitenoise.android.ui.conversation.mergeReconciledComposerAttachments
import dev.ipf.whitenoise.android.ui.conversation.mergeRestoredComposerAttachments
import dev.ipf.whitenoise.android.ui.conversation.reconcilePersistedDraftAttachments
import dev.ipf.whitenoise.android.ui.conversation.restoreImportedComposerAttachments
import dev.ipf.whitenoise.android.ui.conversation.stagedDocumentAttachmentId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ImportedShareShelfBehaviorTest {
    @get:Rule val composeRule = createComposeRule()

    /** Restores native attachments after the private shelf to exercise the late hydration order. */
    @Test
    fun lateOrdinaryDraftRestoreKeepsPrivateShelfFiles() {
        assertBothRestoresKeepPrivateFiles(draftFirst = false)
    }

    /** Hydrates native attachments first to verify the private shelf adds rather than replaces them. */
    @Test
    fun ordinaryDraftRestoreBeforeShareRestoreKeepsPrivateShelfFiles() {
        assertBothRestoresKeepPrivateFiles(draftFirst = true)
    }

    /** Restores eleven accepted sources with native hydration first; no limit handling may delete originals. */
    @Test
    fun nativeFirstOverflowDoesNotDeleteAcceptedPrivateOriginals() {
        assertBothRestoresKeepPrivateFiles(draftFirst = true, ordinaryCount = 8, importedCount = 3)
    }

    /** Reverses the overflowing restore order to verify the same retention contract. */
    @Test
    fun shelfFirstOverflowDoesNotDeleteAcceptedPrivateOriginals() {
        assertBothRestoresKeepPrivateFiles(draftFirst = false, ordinaryCount = 8, importedCount = 3)
    }

    /** Mounts the real shelf effect and checks both visible items and durable files for a chosen restore order. */
    private fun assertBothRestoresKeepPrivateFiles(
        draftFirst: Boolean,
        ordinaryCount: Int = 1,
        importedCount: Int = 1,
    ) {
        val files = PrivateShareFiles(RuntimeEnvironment.getApplication())
        val imported =
            List(importedCount) { index ->
                val (uri, file) = files.newFile()
                file.writeBytes(byteArrayOf(1))
                files.finish(uri, "shared-$index.png", "image/png", 1)
                uri
            }
        files.leases.saveShelf("restore-account", "restore-chat", imported)
        val media = mutableStateOf<List<PendingMediaSlot>>(emptyList())
        val documents = mutableStateOf<List<Uri>>(emptyList())
        val ordinary =
            RestoredConversationAttachments(
                List(ordinaryCount) { PendingMediaSlot("native-$it", Uri.parse("content://native/photo-$it")) },
                if (ordinaryCount == 1) listOf(Uri.parse("content://native/document")) else emptyList(),
            )
        val restoreOrdinary = {
            val merged = mergeRestoredComposerAttachments(media.value, documents.value, ordinary, files::owns)
            media.value = merged.mediaSlots
            documents.value = merged.documentUris
        }
        var restored = false
        try {
            if (draftFirst) restoreOrdinary()
            composeRule.setContent {
                val projection =
                    ImportedShareShelfProjection(media.value.map { it.uri } + documents.value, documents.value)
                ImportedShareShelf(
                    account = "restore-account",
                    group = "restore-chat",
                    projection = projection,
                    revision = 0,
                ) {
                    val staging = it.getOrThrow()
                    val recovered =
                        restoreImportedComposerAttachments(media.value, documents.value, staging, files::owns)
                    media.value = recovered.mediaSlots
                    documents.value = recovered.documentUris
                    restored = true
                }
                Text("Items: ${media.value.size + documents.value.size}")
            }
            composeRule.waitUntil(10_000) { restored }
            composeRule.waitForIdle()
            if (!draftFirst) composeRule.runOnIdle { restoreOrdinary() }
            val expectedCount = importedCount + ordinaryCount + ordinary.documentUris.size
            composeRule.onNodeWithText("Items: $expectedCount").assertExists()
            imported.forEach { uri ->
                assertNotNull(
                    "Restored private source must retain its original and metadata: $uri",
                    files.metadata(uri),
                )
            }
            assertEquals(imported, files.leases.loadShelf("restore-account", "restore-chat"))
        } finally {
            files.leases.saveShelf("restore-account", "restore-chat", emptyList())
        }
    }

    /** Blocks the storage lock while the composer removes a source, then rejects stale restoration on release. */
    @Test
    fun revisionRestoreCannotResurrectRemovalWhileStorageIsBlocked() {
        val context = RuntimeEnvironment.getApplication()
        val files = PrivateShareFiles(context)
        val (uri, file) = files.newFile()
        file.writeBytes(byteArrayOf(1))
        files.finish(uri, "file.bin", "application/octet-stream", 1)
        files.leases.saveShelf("race-account", "race-chat", listOf(uri))
        val visible = mutableStateOf(listOf(uri))
        val revision = mutableStateOf(0)
        val outcomes = java.util.concurrent.CopyOnWriteArrayList<ShareStreamStaging>()
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        var blocker: Thread? = null
        try {
            composeRule.setContent {
                val projection = ImportedShareShelfProjection(visible.value, visible.value)
                ImportedShareShelf("race-account", "race-chat", projection, revision.value) { result ->
                    result.onSuccess { staging ->
                        outcomes += staging
                        visible.value = staging.documentUris
                    }
                }
                Text("Items: ${visible.value.size}")
            }
            composeRule.waitUntil(10_000) { outcomes.isNotEmpty() }
            composeRule.waitForIdle()
            blocker =
                Thread {
                    synchronized(privateShareLock) {
                        entered.countDown()
                        check(release.await(10, java.util.concurrent.TimeUnit.SECONDS))
                    }
                }.apply { start() }
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            composeRule.runOnIdle {
                visible.value = emptyList()
                revision.value = 1
            }
            composeRule.onNodeWithText("Items: 0").assertExists()
            release.countDown()
            composeRule.waitUntil(10_000) { outcomes.size >= 2 }
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Items: 0").assertExists()
            assertTrue(outcomes.last().documentUris.isEmpty())
            composeRule.waitUntil(10_000) { files.leases.loadShelf("race-account", "race-chat").isEmpty() }
        } finally {
            release.countDown()
            blocker?.join(5_000)
            files.leases.saveShelf("race-account", "race-chat", emptyList())
        }
    }

    /** Obstructs the next shelf write after restoration and verifies the recoverable error preserves owned files. */
    @Test
    fun failedComposerPersistenceReportsRecoveryWithoutCrashingOrDeletingSources() {
        val context = RuntimeEnvironment.getApplication()
        val files = PrivateShareFiles(context)
        val root = File(context.noBackupFilesDir, PRIVATE_SHARE_DIRECTORY)
        val sources =
            List(2) {
                val (uri, file) = files.newFile()
                file.writeBytes(byteArrayOf(1, 2, 3))
                files.finish(uri, "file-$it.bin", "application/octet-stream", 3)
                uri
            }
        files.leases.holdRequest("storage-failure", sources)
        files.leases.saveShelf("account", "chat", sources.take(1))
        val shelf = root.listFiles()!!.single { it.name.startsWith("shelf-") }
        val blockedWrite = File("${shelf.path}.new")
        val visible = mutableStateOf<List<Uri>>(sources.take(1))
        val outcomes = mutableListOf<Result<ShareStreamStaging>>()
        try {
            composeRule.setContent {
                val projection = ImportedShareShelfProjection(visible.value, visible.value)
                ImportedShareShelf("account", "chat", projection, 0) { outcomes += it }
                Text("Items: ${visible.value.size}")
            }
            composeRule.waitUntil(10_000) { outcomes.any { it.isSuccess } }
            composeRule.waitForIdle()
            assertEquals(sources.take(1), outcomes.first().getOrThrow().documentUris)
            synchronized(privateShareLock) {
                assertTrue(blockedWrite.mkdir())
                File(blockedWrite, "blocked").writeText("storage fixture")
                assertThrows(java.io.IOException::class.java) {
                    files.leases.saveShelf("account", "chat", sources)
                }
            }
            composeRule.runOnIdle { visible.value = sources }
            composeRule.onNodeWithText("Items: 2").assertExists()
            try {
                composeRule.waitUntil(10_000) { outcomes.any { it.isFailure } }
            } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
                throw AssertionError(
                    "Recovery outcomes=${outcomes.map { it.isSuccess }}; " +
                        "blocked=${blockedWrite.isDirectory}; " +
                        "durableCount=${files.leases.loadShelf("account", "chat").size}",
                    failure,
                )
            }
            assertEquals(sources.take(1), files.leases.loadShelf("account", "chat"))
            sources.forEach { assertNotNull(files.metadata(it)) }
        } finally {
            blockedWrite.deleteRecursively()
            files.leases.saveShelf("account", "chat", emptyList())
            files.leases.releaseRequest("storage-failure")
        }
    }

    /** Recomposition while disk I/O is blocked must deliver the restored shelf to the latest callback. */
    @Test
    fun delayedShelfRestoreInvokesLatestRecomposedCallback() {
        val context = RuntimeEnvironment.getApplication()
        val files = PrivateShareFiles(context)
        val (uri, file) = files.newFile()
        file.writeBytes(byteArrayOf(1))
        files.finish(uri, "doc.pdf", "application/pdf", 1)
        files.leases.saveShelf("callback-account", "callback-chat", listOf(uri))
        val callbackGeneration = mutableStateOf(0)
        val observed = java.util.concurrent.CopyOnWriteArrayList<Int>()
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        var blocker: Thread? = null
        try {
            blocker =
                Thread {
                    synchronized(privateShareLock) {
                        entered.countDown()
                        check(release.await(10, java.util.concurrent.TimeUnit.SECONDS))
                    }
                }.apply { start() }
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            composeRule.setContent {
                val capturedGeneration = callbackGeneration.value
                val projection = ImportedShareShelfProjection(emptyList())
                ImportedShareShelf("callback-account", "callback-chat", projection, 0) { result ->
                    if (result.isSuccess) observed += capturedGeneration
                }
                Text("Gen: $capturedGeneration")
            }
            composeRule.onNodeWithText("Gen: 0").assertExists()
            composeRule.runOnIdle { callbackGeneration.value = 1 }
            composeRule.onNodeWithText("Gen: 1").assertExists()
            release.countDown()
            composeRule.waitUntil(10_000) { observed.isNotEmpty() }
            assertEquals(listOf(1), observed.toList())
        } finally {
            release.countDown()
            blocker?.join(5_000)
            files.leases.saveShelf("callback-account", "callback-chat", emptyList())
        }
    }

    /** Removing the PDF from a mixed share preserves document classification when native restore finishes first. */
    @Test
    fun mixedShareRemovingPdfPreservesDocumentClassificationWhenNativeRestoresFirst() {
        assertMixedShareAfterPdfRemovalPreservesDocumentShelf(nativeFirst = true)
    }

    /** Removing the PDF from a mixed share preserves document classification when shelf restore finishes first. */
    @Test
    fun mixedShareRemovingPdfPreservesDocumentClassificationWhenShelfRestoresFirst() {
        assertMixedShareAfterPdfRemovalPreservesDocumentShelf(nativeFirst = false)
    }

    /** Sharing an image and later sharing a PDF into the same chat keeps each item on its original shelf on reload. */
    @Test
    fun sequentialImageThenPdfSharePreservesSeparateShelvesOnColdStart() {
        val context = RuntimeEnvironment.getApplication()
        val files = PrivateShareFiles(context)
        val imageUri = stageFile(files, "photo.jpg", "image/jpeg", byteArrayOf(1, 2))
        val pdfUri = stageFile(files, "doc.pdf", "application/pdf", byteArrayOf(3, 4))
        try {
            runBlocking {
                assertTrue(
                    retainShareAtDestination(
                        context,
                        "seq-account",
                        listOf("seq-chat"),
                        SharePayload(null, listOf(imageUri), "image/jpeg", importReady = true),
                    ) { true },
                )
                assertTrue(
                    retainShareAtDestination(
                        context,
                        "seq-account",
                        listOf("seq-chat"),
                        SharePayload(null, listOf(pdfUri), "application/pdf", importReady = true),
                    ) { true },
                )
            }
            val restored = files.leases.loadShelfSnapshot("seq-account", "seq-chat").toStaging { "" }
            assertEquals(listOf(imageUri), restored.mediaUris)
            assertEquals(listOf(pdfUri), restored.documentUris)
        } finally {
            files.leases.saveShelf("seq-account", "seq-chat", emptyList())
        }
    }

    private fun assertMixedShareAfterPdfRemovalPreservesDocumentShelf(nativeFirst: Boolean) {
        val context = RuntimeEnvironment.getApplication()
        val files = PrivateShareFiles(context)
        val imageUri = stageFile(files, "photo.jpg", "image/jpeg", byteArrayOf(1, 2, 3))
        val pdfUri = stageFile(files, "doc.pdf", "application/pdf", byteArrayOf(4, 5, 6))
        val account = "mixed-account"
        val group = "mixed-chat-$nativeFirst"
        val docId = stagedDocumentAttachmentId("account", group, imageUri.toString())
        val media = mutableStateOf<List<PendingMediaSlot>>(emptyList())
        val documents = mutableStateOf<List<Uri>>(emptyList())
        val docIds = mutableStateOf<Map<String, String>>(emptyMap())
        val shelf = ImportedShareComposerShelf(media, documents, docIds, "account", group)
        var shelfRestored = false
        try {
            runBlocking {
                val payload = SharePayload(null, listOf(imageUri, pdfUri), "*/*", importReady = true)
                assertTrue(retainShareAtDestination(context, account, listOf(group), payload) { true })
            }
            files.leases.changeShelf(account, group, listOf(imageUri, pdfUri), listOf(imageUri), setOf(imageUri))
            if (nativeFirst) {
                val nativeDocUri = Uri.parse("content://native/$docId")
                documents.value = listOf(nativeDocUri)
                docIds.value = mapOf(nativeDocUri.toString() to docId)
            }
            composeRule.setContent {
                val allUris = media.value.map { it.uri } + documents.value
                val projection = ImportedShareShelfProjection(allUris, documents.value)
                ImportedShareShelf(account, group, projection, 0) { result ->
                    shelf.restore(result.getOrThrow(), files)
                    shelfRestored = true
                }
                Text("Media:${media.value.size} Docs:${documents.value.size}")
            }
            composeRule.waitUntil(10_000) { shelfRestored }
            composeRule.waitForIdle()
            if (!nativeFirst) {
                composeRule.runOnIdle { assertShelfFirstReconcilesNativeDocument(shelf, files, docId) }
            }
            composeRule.onNodeWithText("Media:0 Docs:1").assertExists()
            assertTrue(media.value.isEmpty())
            assertEquals(listOf(imageUri), documents.value)
        } finally {
            files.leases.saveShelf(account, group, emptyList())
        }
    }

    private fun assertShelfFirstReconcilesNativeDocument(
        shelf: ImportedShareComposerShelf,
        files: PrivateShareFiles,
        docId: String,
    ) {
        val identity = ImportedShareIdentity("account", shelf.groupIdHex, shelf.documentDraftIds.value)
        val idsByUri =
            shelf.documentUris.value.associate { uri ->
                uri.toString() to requireNotNull(identity.documentAttachmentId(uri))
            }
        val nativeAttachment =
            MessageDraftAttachmentFfi(
                docId,
                "photo.jpg",
                "image/jpeg",
                byteArrayOf(1, 2, 3),
                null,
                null,
                null,
                emptyList(),
            )
        val reconciliation =
            reconcilePersistedDraftAttachments(
                "account",
                shelf.groupIdHex,
                shelf.mediaSlots.value.map(PendingMediaSlot::id),
                idsByUri,
                listOf(nativeAttachment),
            )
        assertTrue(reconciliation.unmatched.isEmpty())
        val merged =
            mergeReconciledComposerAttachments(
                shelf.mediaSlots.value,
                shelf.documentUris.value,
                RestoredConversationAttachments(emptyList(), shelf.documentUris.value),
                files::owns,
            )
        shelf.mediaSlots.value = merged.mediaSlots
        shelf.documentUris.value = merged.documentUris
    }

    private fun stageFile(
        files: PrivateShareFiles,
        name: String,
        mime: String,
        bytes: ByteArray,
    ): Uri {
        val (uri, file) = files.newFile()
        file.writeBytes(bytes)
        files.finish(uri, name, mime, bytes.size.toLong())
        return uri
    }
}
