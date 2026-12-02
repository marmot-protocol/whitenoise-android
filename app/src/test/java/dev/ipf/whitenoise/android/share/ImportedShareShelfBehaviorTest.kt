package dev.ipf.whitenoise.android.share

import android.net.Uri
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import dev.ipf.whitenoise.android.ui.conversation.RestoredConversationAttachments
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import dev.ipf.whitenoise.android.ui.conversation.mergeRestoredComposerAttachments
import dev.ipf.whitenoise.android.ui.conversation.restoreImportedComposerAttachments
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
                ImportedShareShelf(
                    account = "restore-account",
                    group = "restore-chat",
                    uris = media.value.map { it.uri } + documents.value,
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
                ImportedShareShelf("race-account", "race-chat", visible.value, revision.value) { result ->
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
                ImportedShareShelf("account", "chat", visible.value, 0) { outcomes += it }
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
                ImportedShareShelf("callback-account", "callback-chat", emptyList(), 0) { result ->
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
}
