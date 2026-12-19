package dev.ipf.whitenoise.android.state

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.LocalSendStatusFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.core.MessageAttachments
import dev.ipf.whitenoise.android.ui.conversation.media.StagedUploadSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import kotlin.random.Random

/**
 * An attachment uploading from account A when the user switches to B is sent exactly once from A (#5666).
 * Drives the production [WhiteNoiseAppState] with the packaged MarmotKit, the bootstrap relays
 * and the default Blossom server, so it runs only in a disposable install that starts with no accounts.
 */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class MediaUploadAccountSwitchDeviceTest {
    /** Switches from A to B during A's upload, as the account switcher does, then reads A's native send outcome. */
    @Test
    fun anUploadStartedInOneAccountIsSentAfterSwitchingToAnother() =
        runBlocking {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val app = (context.applicationContext as WhiteNoiseApplication).appState
            var fresh = false
            var controller: ConversationController? = null
            var send: Job? = null
            var source: StagedUploadSource? = null
            try {
                withTimeout(TEST_TIMEOUT_MS) {
                    withContext(Dispatchers.Main) {
                        app.bootstrap()
                        check(app.phase == AppPhase.Onboarding && app.accountListLoaded && app.accounts.isEmpty()) {
                            "Run on a disposable install with no accounts"
                        }
                        fresh = true
                        val accountA = createAccount(app)
                        val accountB = createAccount(app)
                        assertTrue("A must become active", app.setActiveAccount(accountA))
                        val chat = createConversation(app, accountA).also { controller = it }
                        val groupId = chat.group.groupIdHex
                        app.attachConversationController(chat)
                        chat.retryMembers()
                        assertTrue("A must be able to send in its own chat", chat.canSendMessages)

                        val fileName = "upload-switch-${UUID.randomUUID()}.bin"
                        val staged = stageAttachment(context.cacheDir).also { source = it }
                        val attachment =
                            PendingAttachment(byteArrayOf(), "application/octet-stream", fileName, sourceFile = staged)
                        val queued = CompletableDeferred<ConversationController.QueuedAttachmentSend?>()
                        // The composer's send: seed the pending row, then upload on the app's mutation scope.
                        val upload =
                            app.mutationsScope.launch {
                                val seeded = chat.queueAttachments(listOf(attachment), caption = null)
                                queued.complete(seeded)
                                if (seeded != null) chat.uploadQueued(seeded)
                            }
                        send = upload
                        val seeded = checkNotNull(queued.await()) { "The composer refused the attachment" }
                        val conversation = RetainedConversationStates.key(accountA, groupId)
                        switchDuringUpload(chat, seeded, accountB, conversation)
                        // The shell drops A's conversation with the switch.
                        app.detachConversationController(chat)
                        chat.onCleared()
                        controller = null

                        withTimeout(UPLOAD_TIMEOUT_MS) { upload.join() }
                        assertFalse("The switch must not cancel A's upload", upload.isCancelled)
                        assertFalse(app.inFlightMediaUploads.hasUploads(conversation))
                        assertAttachmentSentOnce(app, accountA, groupId, seeded.tempId, fileName)
                        assertEquals(accountB, app.activeAccountRef)
                    }
                }
            } finally {
                withContext(NonCancellable + Dispatchers.Main) {
                    send?.cancel()
                    controller?.let {
                        app.detachConversationController(it)
                        it.onCleared()
                    }
                    if (fresh) wipeAccounts(app)
                }
                withContext(NonCancellable + Dispatchers.IO) { source?.close() }
            }
        }

    /** Creates an identity through the app's own creation path and returns it once it is the active account. */
    private suspend fun createAccount(app: WhiteNoiseAppState): String {
        val before = app.accounts.map { it.label }.toSet()
        app.createIdentity()
        return checkNotNull(app.activeAccountRef?.takeIf { it !in before }) { "Identity creation failed" }
    }

    /** Creates a group and its controller for the active fixture account. */
    private suspend fun createConversation(
        app: WhiteNoiseAppState,
        account: String,
    ): ConversationController {
        val groupId = app.marmotIo { createGroup(account, "Upload switch", emptyList(), null).requireCreatedGroupId() }
        val group = app.marmotIo { groupDetails(account, groupId).group }
        return ConversationController(app, group)
    }

    /** Writes a synthetic file large enough to observe its real transfer progress on the test device. */
    private suspend fun stageAttachment(cacheDir: File): StagedUploadSource =
        withContext(Dispatchers.IO) {
            val file = File.createTempFile("upload-switch-", ".bin", cacheDir)
            file.outputStream().use { output -> repeat(ATTACHMENT_MIB) { output.write(Random.nextBytes(MIB)) } }
            StagedUploadSource(file, file.length())
        }

    /** Switches only after the send starts transferring and checks that it is still running when B activates. */
    private suspend fun switchDuringUpload(
        chat: ConversationController,
        seeded: ConversationController.QueuedAttachmentSend,
        accountB: String,
        conversation: String,
    ) {
        val app = chat.appState
        val progress = checkNotNull(chat.pendingUploadProgress(seeded.tempId))
        withTimeout(UPLOAD_TIMEOUT_MS) {
            progress.filterNotNull().first { it.isStillUploading() }
        }
        val activated =
            app.setActiveAccount(
                accountB,
                preloadPolicy = AccountSwitchPreloadPolicy.INTERACTIVE_LOCAL_ROWS,
                onActivated = {
                    assertTrue(
                        "A must still be uploading when B becomes active",
                        progress.value?.isStillUploading() == true,
                    )
                    assertTrue(
                        "The switch must keep A's upload tracked",
                        app.inFlightMediaUploads.tracks(conversation, seeded.key),
                    )
                },
            )
        assertTrue("B must become active", activated)
        assertEquals(accountB, app.activeAccountRef)
    }

    /** True after the first network bytes and before the transfer hands off to message admission. */
    private fun FileUploadProgress.isStillUploading(): Boolean =
        phase == FileUploadPhase.UPLOADING &&
            phaseBytes in 1L until totalBytes

    /** Checks the completed native send and the one matching row in the sending account's chat. */
    private suspend fun assertAttachmentSentOnce(
        app: WhiteNoiseAppState,
        account: String,
        groupId: String,
        token: String,
        fileName: String,
    ) {
        val sent = awaitCompletedSend(app, account, groupId, token)
        val query = TimelineMessageQueryFfi.page(groupId, null, null, null, null, null, 50u)
        val page = app.marmotIo { timelineMessages(account, query) }
        val rows =
            page.messages.filter { row ->
                MessageAttachments.acceptedReferences(row.media).any { it.fileName == fileName }
            }
        assertEquals("A's chat holds the attachment exactly once", 1, rows.size)
        assertTrue(rows.single().messageIdHex in sent.summary.messageIds)
    }

    /** Polls MDK's local send record for [token] until the send completes, failing at once on a refusal. */
    private suspend fun awaitCompletedSend(
        app: WhiteNoiseAppState,
        account: String,
        groupId: String,
        token: String,
    ): LocalSendStatusFfi.Completed =
        withTimeout(PUBLISH_TIMEOUT_MS) {
            var status = app.marmotIo { localSendStatus(account, groupId, token) }
            while (status !is LocalSendStatusFfi.Completed) {
                check(status !is LocalSendStatusFfi.Rejected && status !is LocalSendStatusFfi.RefusedNewMembers) {
                    "A's send was refused: $status"
                }
                delay(POLL_MS)
                status = app.marmotIo { localSendStatus(account, groupId, token) }
            }
            status
        }

    /** Wipes every account of this disposable install through the app's own wipe, each bounded. */
    private suspend fun wipeAccounts(app: WhiteNoiseAppState) {
        app.accounts.map { it.label }.forEach { label ->
            runCatching {
                withTimeout(CLEANUP_TIMEOUT_MS) {
                    if (app.activeAccountRef == label || app.setActiveAccount(label)) app.signOutAndWipeActiveAccount()
                }
            }
        }
    }

    private companion object {
        const val MIB = 1024 * 1024
        const val ATTACHMENT_MIB = 50
        const val TEST_TIMEOUT_MS = 600_000L
        const val UPLOAD_TIMEOUT_MS = 300_000L
        const val PUBLISH_TIMEOUT_MS = 180_000L
        const val CLEANUP_TIMEOUT_MS = 60_000L
        const val POLL_MS = 250L
    }
}
