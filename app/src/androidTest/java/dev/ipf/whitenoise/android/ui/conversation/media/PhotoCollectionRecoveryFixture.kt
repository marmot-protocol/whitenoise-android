package dev.ipf.whitenoise.android.ui.conversation.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Build
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.AttachmentAcquisitionModeFfi
import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.MarmotOptions
import dev.ipf.marmotkit.RelayPolicyFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.marmotDeploymentWhiteNoise
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.MessageAttachments
import dev.ipf.whitenoise.android.media.FixturePeers
import dev.ipf.whitenoise.android.media.FixtureSession
import dev.ipf.whitenoise.android.media.HeldAttachmentCancellationProbe
import dev.ipf.whitenoise.android.media.SenderHarness
import dev.ipf.whitenoise.android.media.openSenderHarness
import dev.ipf.whitenoise.android.media.pdf.PdfMetadataRefusal
import dev.ipf.whitenoise.android.media.pdf.PdfMetadataResult
import dev.ipf.whitenoise.android.media.pdf.PdfMetadataScrubber
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.AttachmentCollectionOperation
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.CollectionChunkState
import dev.ipf.whitenoise.android.state.CollectionItem
import dev.ipf.whitenoise.android.state.CollectionItemKind
import dev.ipf.whitenoise.android.state.CollectionItemState
import dev.ipf.whitenoise.android.state.CollectionOperationPhase
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.PlannedCollectionItem
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.state.page
import dev.ipf.whitenoise.android.state.planAttachmentChunks
import dev.ipf.whitenoise.android.state.withChunkState
import dev.ipf.whitenoise.android.ui.conversation.CONVERSATION_BOTTOM_BAR_TAG
import dev.ipf.whitenoise.android.ui.conversation.ConversationMediaSender
import dev.ipf.whitenoise.android.ui.conversation.ConversationScreen
import dev.ipf.whitenoise.android.ui.conversation.liveCollectionTimeline
import dev.ipf.whitenoise.android.ui.conversation.messages.messageBubbleRowTestTag
import dev.ipf.whitenoise.android.ui.testing.PerformanceTestTags
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import java.io.File

/** Exercises retry on the real conversation and checks the generated receiver's native history. */
internal class PhotoCollectionRecoveryFixture(
    private val rule: ComposeContentTestRule,
) {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val args = InstrumentationRegistry.getArguments()

    /** Runs one photo recovery journey against the controlled loopback relay and blob server. */
    fun verify(
        acceptedBeforeFailure: Int,
        removeSource: Boolean = false,
    ) = withRecoveryRun { run -> verifyRecovery(run, acceptedBeforeFailure, removeSource) }

    /** Opens the real consent dialog after Resume closes the inline Details card. */
    fun verifyPausedPdfConsent() =
        withRecoveryRun { run ->
            mountConversation(run)
            val registry = run.harness.state.attachmentCollections
            val operation = pausedPdfOperation(run)
            assertTrue(withContext(Dispatchers.IO) { registry.start(operation) })

            val details = rule.onNodeWithTag("conversation.attachment.collection.details")
            rule.waitUntil(30_000) { details.isDisplayed() }
            details.performClick()
            rule.onNodeWithText(context.getString(R.string.attachment_collection_resume)).performClick()
            rule.waitUntil(30_000) {
                rule.onAllNodesWithTag(COMPOSER_PDF_METADATA_DIALOG_TAG).fetchSemanticsNodes().isNotEmpty()
            }
            rule.onNodeWithTag(COMPOSER_PDF_METADATA_DIALOG_TAG).assertIsDisplayed()
            rule.onNodeWithTag("conversation.attachment.collection.panel").assertDoesNotExist()
            rule.onNodeWithText(context.getString(R.string.cancel)).performClick()
            rule.onNodeWithTag(COMPOSER_PDF_METADATA_DIALOG_TAG).assertDoesNotExist()
            assertEquals(operation, registry.operations.value[operation.id])
        }

    /** Provides the isolated emulator conversation used by each collection recovery case. */
    private fun withRecoveryRun(verify: suspend (RecoveryRun) -> Unit) =
        runBlocking {
            assumeTrue(args.getString("photoCollectionRecovery") == "true")
            check(Build.PRODUCT.startsWith("sdk_") && context.packageName.endsWith(".medialatency"))
            val blobPort = requireNotNull(args.getString("fixtureBlobPort")).toInt()
            val relayPort = requireNotNull(args.getString("fixtureRelayPort")).toInt()
            val root = File(context.cacheDir, "photo-recovery-" + System.nanoTime()).apply { mkdirs() }
            val relays = listOf("ws://127.0.0.1:$relayPort")
            MarmotAndroid.initialize(context)
            val marmot =
                Marmot.newWithConfiguration(
                    root.absolutePath,
                    relays,
                    MarmotOptions(
                        deployment = marmotDeploymentWhiteNoise(),
                        relayPolicy = RelayPolicyFfi.ALLOW_LOOPBACK_RELAYS_AND_BLOBS,
                        attachmentAcquisitionMode = AttachmentAcquisitionModeFfi.HOST_MANAGED,
                    ),
                )
            val session = FixtureSession(context, root, marmot, relays, blobPort)
            try {
                marmot.start()
                val peers = session.createPeers()
                val harness = openSenderHarness(context, root, marmot, peers.sender, peers.group, blobPort, false)
                try {
                    verify(RecoveryRun(session, peers, harness))
                } finally {
                    harness.close()
                }
            } finally {
                session.close(preserve = false)
            }
        }

    /** One generated sender's UI and recipient in the loopback fixture. */
    private class RecoveryRun(
        val session: FixtureSession,
        val peers: FixturePeers,
        val harness: SenderHarness,
    )

    /** Blocks at the selected chunk, returns to the chat, and taps the failed row's accessible Retry. */
    private suspend fun verifyRecovery(
        run: RecoveryRun,
        acceptedBeforeFailure: Int,
        removeSource: Boolean,
    ) {
        val (state, controller) = run.harness.let { it.state to it.controller }
        val mounted = mountConversation(run)
        val photos =
            listOf(photo(run.session.root, "red.jpg", Color.RED), photo(run.session.root, "blue.jpg", Color.BLUE))
        val composer = rule.onNodeWithTag(CONVERSATION_BOTTOM_BAR_TAG)
        val normalComposerHeight = composer.getUnclippedBoundsInRoot().let { it.bottom - it.top }
        val transportGate =
            if (acceptedBeforeFailure == 0) "/__hold-uploads" else "/__fail-uploads-after/$acceptedBeforeFailure"
        HeldAttachmentCancellationProbe.control(run.session.blobPort, transportGate)
        rule.runOnIdle {
            ConversationMediaSender(state, controller, context, onRevealSent = {}).sendStagedAttachments(
                imageSlots = photos.map { PendingMediaSlot(it.name, Uri.fromFile(it)) },
                documentUris = emptyList(),
                caption = CAPTION,
            )
        }
        val operation = {
            state.attachmentCollections.operations.value.values
                .singleOrNull { it.groupIdHex == run.peers.group }
        }
        if (acceptedBeforeFailure == 0) {
            assertPendingBeforeAnyUploadSettles(operation)
            assertEquals(normalComposerHeight, composer.getUnclippedBoundsInRoot().let { it.bottom - it.top })
            HeldAttachmentCancellationProbe.control(run.session.blobPort, "/__fail-uploads-after/0")
        }
        rule.waitUntil(45_000) { operation()?.phase == CollectionOperationPhase.BLOCKED }
        val blocked = requireNotNull(operation())
        assertEquals(2, blocked.chunks.size)
        assertEquals(acceptedBeforeFailure, blocked.published)
        val token = requireNotNull(blocked.nextChunk?.clientToken)
        val details = rule.onNodeWithTag("conversation.attachment.collection.details")
        details.assertIsDisplayed()
        rule.onNodeWithTag("conversation.attachment.collection.panel").assertDoesNotExist()
        rule.onNodeWithTag("conversation.attachment.collection.progress").assertDoesNotExist()
        rule.onNode(hasSetTextAction()).performTextInput("reply still editable")
        rule.onNodeWithText("reply still editable").assertIsDisplayed()
        rule.onNodeWithContentDescription(context.getString(R.string.back)).performClick()
        rule.waitUntil(30_000) { mounted.value == null }
        details.assertDoesNotExist()
        if (acceptedBeforeFailure == 0) {
            rule.runOnIdle { dropRetainedUpload(controller, token) }
        }
        if (removeSource) assertTrue(photos.first().delete())
        HeldAttachmentCancellationProbe.control(run.session.blobPort, "/__allow-uploads")
        reopenFromChatList(run, mounted)
        awaitRecoveryDetails(controller, blocked.id, token)
        val restored = requireNotNull(operation())
        assertTrue("the same collection remains blocked", blocked.id == restored.id)
        assertEquals(CollectionOperationPhase.BLOCKED, restored.phase)
        assertEquals(acceptedBeforeFailure, restored.published)
        assertTrue("the same chunk waits for retry", token == restored.nextChunk?.clientToken)
        retryFailedRow(token)
        if (removeSource) {
            rule.waitUntil(45_000) { state.toast?.detail == AppText.Resource(R.string.attachment_collection_reselect) }
        }
        rule.waitUntil(45_000) { operation() == null }
        details.assertDoesNotExist()
        assertReceived(run, photos.size - if (removeSource) 1 else 0)
    }

    /** Re-enters with the native chat-list row and its unread boundary. */
    private suspend fun reopenFromChatList(
        run: RecoveryRun,
        mounted: MutableState<ChatListItem?>,
    ) {
        val chat = run.harness.state.loadNotificationChatListItem(run.peers.sender.label, run.peers.group)
        checkNotNull(chat.projection) { "chat-list re-entry requires an authoritative row" }
        rule.runOnIdle { mounted.value = chat }
    }

    /** Reports only local state and visibility flags if the remounted Details control fails to appear. */
    private fun awaitRecoveryDetails(
        controller: ConversationController,
        operationId: String,
        token: String,
    ) {
        val details = rule.onNodeWithTag("conversation.attachment.collection.details")
        try {
            rule.waitUntil(30_000) { details.isDisplayed() }
        } catch (timeout: ComposeTimeoutException) {
            val state =
                rule.runOnIdle {
                    val blocked = controller.appState.attachmentCollections.operations.value[operationId]
                    val timeline = controller.liveCollectionTimeline()
                    val failed =
                        controller.timeline.any {
                            it.record.messageIdHex == token && it.status == MessageStatus.Failed
                        }
                    "phase=${blocked?.phase} sameToken=${blocked?.nextChunk?.clientToken == token} failedRow=$failed " +
                        "controls=${timeline.controlsByRow.size} pendingRows=${timeline.pendingRows.size}"
                }
            val revealed = rule.onNodeWithTag(PerformanceTestTags.CONVERSATION_TRANSCRIPT_VISIBLE).isDisplayed()
            val failedRowVisible = rule.onNodeWithTag(messageBubbleRowTestTag(token)).isDisplayed()
            throw AssertionError(
                "Recovery Details did not appear: $state revealed=$revealed rowVisible=$failedRowVisible",
                timeout,
            )
        }
    }

    /** Mounts the conversation and waits for it to be ready to send. */
    private suspend fun mountConversation(run: RecoveryRun): MutableState<ChatListItem?> {
        val (state, controller) = run.harness.let { it.state to it.controller }
        val mounted = mutableStateOf<ChatListItem?>(state.loadCreatedChatListItem(run.peers.group))
        withContext(Dispatchers.Main.immediate) {
            controller.retryMembers()
            controller.start()
        }
        rule.setContent {
            mounted.value?.let { chat ->
                WhiteNoiseTheme {
                    ConversationScreen(state, chat, controller, onBack = { mounted.value = null })
                }
            }
        }
        rule.waitUntil(30_000) { controller.hasPublishedAuthoritativeTimeline && controller.canSendMessages }
        return mounted
    }

    /** Creates the journal state after one item was accepted and a PDF with an encryption marker remains paused. */
    private fun pausedPdfOperation(run: RecoveryRun): AttachmentCollectionOperation {
        val id = "paused-pdf-consent"
        val pdf =
            File(run.session.root, "metadata-consent.pdf").apply {
                writeText(
                    "%PDF-1.7\n1 0 obj << /Type /Catalog >> endobj\n" +
                        "trailer << /Root 1 0 R /Encrypt 9 0 R >>\n%%EOF\n",
                )
            }
        assertEquals(PdfMetadataResult.Refused(PdfMetadataRefusal.Encrypted), PdfMetadataScrubber.inspect(pdf))
        val items =
            listOf(
                CollectionItem("sent-photo", "", CollectionItemKind.MEDIA),
                CollectionItem("paused-pdf", Uri.fromFile(pdf).toString(), CollectionItemKind.DOCUMENT),
            )
        val chunks = planAttachmentChunks(id, items.map { PlannedCollectionItem(it.id, it.kind, null) })
        val now = System.currentTimeMillis()
        return AttachmentCollectionOperation(
            id = id,
            accountRef = run.peers.sender.label,
            groupIdHex = run.peers.group,
            items = items,
            chunks = chunks,
            createdAtMs = now,
            updatedAtMs = now,
            paused = true,
        ).withChunkState(chunks.first().id, CollectionChunkState.ACCEPTED, CollectionItemState.PUBLISHED, now)
    }

    /** Asserts every selected chunk is still shown as a local row before the first upload settles. */
    private fun assertPendingBeforeAnyUploadSettles(operation: () -> AttachmentCollectionOperation?) {
        rule.waitUntil(30_000) { operation()?.nextChunk?.clientToken != null }
        val running = requireNotNull(operation())
        val token = requireNotNull(running.nextChunk?.clientToken)
        assertEquals(0, running.published)
        val first = rule.onNodeWithTag(messageBubbleRowTestTag(token)).assertIsDisplayed()
        val later = rule.onNodeWithTag("conversation.attachment.collection.pending").assertIsDisplayed()
        assertTrue(first.getUnclippedBoundsInRoot().top < later.getUnclippedBoundsInRoot().top)
    }

    /** Leaves the failed row intact so Retry has to use the journaled collection source. */
    private fun dropRetainedUpload(
        controller: ConversationController,
        token: String,
    ) {
        assertTrue(controller.pendingAttachmentsList(token).isNotEmpty())
        controller.retainedMediaUploads.remove("msg:$token")
        assertTrue(controller.pendingAttachmentsList(token).isEmpty())
    }

    /** Generates an image with a file URI, so its provider size is unknown and it is planned as a separate chunk. */
    private fun photo(
        root: File,
        name: String,
        color: Int,
    ): File {
        val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        return try {
            bitmap.eraseColor(color)
            File(root, name).also { file ->
                file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
            }
        } finally {
            bitmap.recycle()
        }
    }

    /** Uses the same custom action exposed on a failed outgoing message for screen-reader users. */
    private fun retryFailedRow(token: String) {
        val row = rule.onNodeWithTag(messageBubbleRowTestTag(token))
        row.assertIsDisplayed()
        val label = context.getString(R.string.retry)
        val retry = row.fetchSemanticsNode().config[SemanticsActions.CustomActions].single { it.label == label }
        rule.runOnIdle { assertTrue(retry.action()) }
    }

    /** Checks actual relay receipt and distinct uploaded content, with the caption delivered once. */
    private suspend fun assertReceived(
        run: RecoveryRun,
        count: Int,
    ) = withContext(Dispatchers.IO) {
        withTimeout(30_000) {
            val query = TimelineMessageQueryFfi.page(run.peers.group, null, null, null, null, null, 30u)
            while (true) {
                val rows =
                    run.session.marmot
                        .timelineMessages(run.peers.receiver.label, query)
                        .messages
                val photos = rows.flatMap { MessageAttachments.acceptedReferences(it.media) }
                if (photos.size >= count) {
                    assertEquals(count, photos.size)
                    assertEquals(1, rows.count { it.plaintext == CAPTION })
                    val colors =
                        photos.map { reference ->
                            val photo =
                                run.session.marmot.downloadMedia(run.peers.receiver.label, run.peers.group, reference)
                            BitmapFactory.decodeByteArray(photo.plaintext, 0, photo.plaintext.size).let {
                                try {
                                    val pixel = it.getPixel(30, 30)
                                    if (Color.red(pixel) > Color.blue(pixel)) Color.RED else Color.BLUE
                                } finally {
                                    it.recycle()
                                }
                            }
                        }
                    val expected = if (count == 2) setOf(Color.RED, Color.BLUE) else setOf(Color.BLUE)
                    assertEquals(expected, colors.toSet())
                    break
                }
                delay(100)
            }
        }
    }

    private companion object {
        const val CAPTION = "Disposable two-photo recovery"
    }
}
