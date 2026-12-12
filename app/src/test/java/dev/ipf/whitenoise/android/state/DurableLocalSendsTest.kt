package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.LocalSendAcceptanceFfi
import dev.ipf.marmotkit.LocalSendStatusFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MediaFileTransferControlFfi
import dev.ipf.marmotkit.MediaFileUploadAttachmentRequestFfi
import dev.ipf.marmotkit.MediaFileUploadRequestFfi
import dev.ipf.marmotkit.MediaUploadRequestFfi
import dev.ipf.marmotkit.MediaUploadResultFfi
import dev.ipf.marmotkit.MediaUploadSubmissionFfi
import dev.ipf.marmotkit.NoPointer
import dev.ipf.marmotkit.SelectedMessageDraftAttachmentFfi
import dev.ipf.marmotkit.SelectedMessageDraftContentFfi
import dev.ipf.marmotkit.SelectedMessageDraftFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DurableLocalSendsTest {
    @Test
    fun pendingEditAdmissionUsesNativeOriginalTokenAndRecoversWithoutResendingOriginal() =
        runTest {
            val calls = mutableListOf<String>()
            var admitted = false
            val statusEngine =
                nativeBoundary { method, _ ->
                    calls += method
                    check(method == "localSendStatus")
                    if (admitted) LocalSendStatusFfi.Queued("11".repeat(32)) else null
                }
            val engine =
                object : MarmotInterface by statusEngine {
                    override suspend fun editLocalMessageWithClientToken(
                        accountRef: String,
                        groupIdHex: String,
                        originalClientToken: String,
                        content: String,
                        editClientToken: String,
                    ): LocalSendAcceptanceFfi {
                        calls += "editLocalMessageWithClientToken"
                        assertEquals("original-token", originalClientToken)
                        assertEquals("revised text", content)
                        assertEquals("edit-token", editClientToken)
                        admitted = true
                        throw MarmotKitException.Runtime("transport closed after durable edit admission")
                    }
                }
            val intent = DurablePendingEditIntent("original-token", "edit-token")
            assertEquals(
                SendAcceptDispositionFfi.ACCEPTED_PENDING,
                engine.admitPendingMessageEdit("account", "group", intent, "revised text").acceptDisposition,
            )
            assertEquals(
                SendAcceptDispositionFfi.ACCEPTED_PENDING,
                engine.admitPendingMessageEdit("account", "group", intent, "revised text").acceptDisposition,
            )
            assertEquals(1, calls.count { it == "editLocalMessageWithClientToken" })
        }

    @Test
    fun textAndReplyUseStableTokenWithoutClaimingDelivery() =
        runTest {
            for (reply in listOf(null, "parent")) {
                val calls = mutableListOf<String>()
                val engine =
                    nativeBoundary { method, args ->
                        calls += method
                        when (method) {
                            "sendTextWithClientToken", "replyToMessageWithClientToken" -> {
                                assertEquals("logical-token", args[args.size - 2])
                                LocalSendAcceptanceFfi("logical-token", "11".repeat(32))
                            }
                            else -> error(method)
                        }
                    }
                val result =
                    engine.sendComposerTextWithToken("account", "group", reply, "hello", "logical-token", false)
                assertEquals(SendAcceptDispositionFfi.ACCEPTED_PENDING, result.acceptDisposition)
                assertEquals(0u, result.published)
                assertEquals(listOf("11".repeat(32)), result.messageIds)
                assertEquals(
                    listOf(if (reply == null) "sendTextWithClientToken" else "replyToMessageWithClientToken"),
                    calls,
                )
            }
        }

    @Test
    fun recoveredOwnershipDoesNotReadmit() =
        runTest {
            val messageId = "11".repeat(32)
            for (status in listOf(LocalSendStatusFfi.Queued(messageId), LocalSendStatusFfi.EngineOwned(messageId))) {
                val engine = nativeBoundary { method, _ -> check(method == "localSendStatus").let { status } }
                val result = engine.sendComposerTextWithToken("account", "group", null, "hello", "same-token")
                assertEquals(SendAcceptDispositionFfi.ACCEPTED_PENDING, result.acceptDisposition)
                assertEquals(listOf(messageId), result.messageIds)
            }
        }

    @Test
    fun rejectedTokenRequiresDeliberateNewSubmission() =
        runTest {
            for (status in listOf(LocalSendStatusFfi.Rejected, LocalSendStatusFfi.RefusedNewMembers)) {
                val calls = mutableListOf<String>()
                val engine =
                    nativeBoundary { method, _ ->
                        calls += method
                        status
                    }
                val failure =
                    runCatching { engine.sendComposerTextWithToken("account", "group", null, "hello", "rejected") }
                        .exceptionOrNull()
                assertTrue(failure is IllegalStateException)
                assertEquals(listOf("localSendStatus"), calls)
            }
        }

    @Test
    fun recoveryProbeCannotMaskAdmissionFailure() =
        runTest {
            val admissionFailure = MarmotKitException.Publish("primary admission failure")
            val recoveryFailure = MarmotKitException.Runtime("secondary status failure")
            var statusReads = 0
            val engine =
                nativeBoundary { method, _ ->
                    check(method == "localSendStatus")
                    if (++statusReads == 1) null else throw recoveryFailure
                }
            val thrown =
                runCatching { engine.admitLocalSend("account", "group", "token") { throw admissionFailure } }
                    .exceptionOrNull()
            assertTrue(thrown === admissionFailure)
            val diagnostic = admissionFailure.suppressed.single()
            assertTrue(diagnostic === recoveryFailure || diagnostic.cause === recoveryFailure)
        }

    @Test
    fun transportClosureRecoversOwnershipWithoutReadmission() =
        runTest {
            var statusReads = 0
            var admissions = 0
            val engine =
                nativeBoundary { method, _ ->
                    check(method == "localSendStatus")
                    statusReads += 1
                    LocalSendStatusFfi.EngineOwned("11".repeat(32))
                }
            val result =
                engine.admitLocalSend("account", "group", "same-token", probeExistingAdmission = false) {
                    admissions += 1
                    throw MarmotKitException.TransportClosed()
                }
            assertEquals(SendAcceptDispositionFfi.ACCEPTED_PENDING, result.acceptDisposition)
            assertEquals(1, admissions)
            assertEquals(1, statusReads)
        }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun transportClosureWithoutOwnershipRetriesTheSameToken() =
        runTest {
            val admittedTokens = mutableListOf<String>()
            val engine = nativeBoundary { method, _ -> check(method == "localSendStatus").let { null } }
            val send =
                async {
                    retryPendingConversationSend(
                        retryableFailure = { isTransientRelaySendError(it) || isTransientRuntimeWorkerError(it) },
                    ) {
                        engine.admitLocalSend("account", "group", "same-token") {
                            admittedTokens += "same-token"
                            if (admittedTokens.size == 1) throw MarmotKitException.TransportClosed()
                            LocalSendAcceptanceFfi("same-token", "22".repeat(32))
                        }
                    }
                }
            runCurrent()
            assertEquals(listOf("same-token"), admittedTokens)
            advanceTimeBy(SEND_RETRY_BACKOFF_MS)
            runCurrent()
            assertEquals(SendAcceptDispositionFfi.ACCEPTED_PENDING, send.await().acceptDisposition)
            assertEquals(listOf("same-token", "same-token"), admittedTokens)
        }

    /** #4900: composer uploads never admit; non-reply file uploads note draft match, prepared sends never read it. */
    @Test
    fun composerUploadsNeverAdmitAndNoteADraftThatDescribesThem() =
        runTest {
            val control = MediaFileTransferControlFfi(NoPointer)
            for ((draftBacked, prepared) in listOf(false to false, true to false, true to true)) {
                val methods = mutableListOf<String>()
                val engine =
                    nativeBoundary { method, args ->
                        methods += method
                        when (method) {
                            "selectedMessageDraft" -> selectedDraft(withLargeDocument = draftBacked)
                            "uploadMediaWithClientToken", "uploadMediaFilesWithClientToken" -> {
                                val fileUpload = args[2] is MediaFileUploadRequestFfi
                                val send =
                                    when (val request = args[2]) {
                                        is MediaFileUploadRequestFfi -> request.send
                                        else -> (request as MediaUploadRequestFfi).send
                                    }
                                assertEquals("composer uploads never ask the upload to admit", false, send)
                                assertEquals("logical-token", args[if (fileUpload) 4 else 3])
                                if (fileUpload) assertTrue("the caller's control reaches the call", args[3] === control)
                                MediaUploadSubmissionFfi(MediaUploadResultFfi(emptyList(), null), null)
                            }
                            else -> error(method)
                        }
                    }
                val files =
                    engine.uploadComposerMediaFilesWithToken(
                        "account",
                        "group",
                        largeDocumentRequest(),
                        control,
                        "logical-token",
                        preparedAdmission = prepared,
                    )
                assertNull(files.acceptance)
                assertEquals(!draftBacked && !prepared, files.admitsWithoutDraft)
                assertEquals(!prepared, "selectedMessageDraft" in methods)
                if (prepared) {
                    val body = MediaUploadRequestFfi(emptyList(), "original", send = false, blossomServer = null)
                    val inMemory =
                        engine.uploadComposerMediaWithToken("account", "group", body, "logical-token", true)
                    assertNull(inMemory.acceptance)
                    assertEquals(listOf("uploadMediaFilesWithClientToken", "uploadMediaWithClientToken"), methods)
                }
            }
        }

    @Test
    fun collectionPublicationDoesNotReadOrConsumeMatchingDraft() =
        runTest {
            val accepted = mutableListOf<Pair<String?, String>>()
            val engine =
                nativeBoundary { method, args ->
                    when (method) {
                        "localSendStatus" -> null
                        "sendPreparedMediaWithClientToken" -> {
                            val token = args[4] as String
                            assertEquals(null, args[5])
                            accepted += (args[3] as String?) to token
                            LocalSendAcceptanceFfi(token, "33".repeat(32))
                        }
                        else -> error(method)
                    }
                }
            for ((caption, token) in listOf("original caption" to "first", null to "later")) {
                val retained =
                    RetainedMediaUpload(emptyList(), caption).apply {
                        draftHandling = RetainedDraftHandling.COLLECTION_CHUNK
                    }
                engine.publishRetainedMedia("account", "group", emptyList(), retained, DraftFilesAdmission(null, token))
            }
            assertEquals(listOf("original caption" to "first", null to "later"), accepted)
        }

    private fun largeDocumentRequest() =
        MediaFileUploadRequestFfi(
            listOf(
                MediaFileUploadAttachmentRequestFfi(
                    "/private/upload-source",
                    40uL * 1024uL * 1024uL,
                    "large.pdf",
                    "application/pdf",
                    null,
                    null,
                ),
            ),
            caption = null,
            send = false,
            blossomServer = null,
        )

    private fun selectedDraft(withLargeDocument: Boolean): SelectedMessageDraftFfi {
        val attachments =
            if (withLargeDocument) {
                listOf(
                    SelectedMessageDraftAttachmentFfi(
                        "large.pdf",
                        "large.pdf",
                        "application/pdf",
                        1uL,
                        null,
                        null,
                        null,
                        emptyList(),
                    ),
                )
            } else {
                emptyList()
            }
        return SelectedMessageDraftFfi(
            miscDraftRevisionStub(),
            SelectedMessageDraftContentFfi("group", "", null, attachments, 1L, 1L),
        )
    }
}
