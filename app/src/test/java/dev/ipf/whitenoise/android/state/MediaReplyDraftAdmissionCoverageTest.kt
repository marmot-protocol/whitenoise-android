package dev.ipf.whitenoise.android.state

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.mutableStateOf
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.GroupMemberDetailsFfi
import dev.ipf.marmotkit.GroupRosterFfi
import dev.ipf.marmotkit.LocalSendAcceptanceFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MediaUploadAttachmentResultFfi
import dev.ipf.marmotkit.MediaUploadRequestFfi
import dev.ipf.marmotkit.MediaUploadResultFfi
import dev.ipf.marmotkit.MediaUploadSubmissionFfi
import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.SelectedMessageDraftAttachmentFfi
import dev.ipf.marmotkit.SelectedMessageDraftContentFfi
import dev.ipf.marmotkit.SelectedMessageDraftFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.core.EMPTY_MARKDOWN_DOCUMENT
import dev.ipf.whitenoise.android.core.TimelineProjector
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.media.OutgoingMediaNames
import dev.ipf.whitenoise.android.media.editor.EditorSessionStore
import dev.ipf.whitenoise.android.media.editor.InMemoryMessageDraftGateway
import dev.ipf.whitenoise.android.media.editor.MessageDraftRepository
import dev.ipf.whitenoise.android.media.editor.NoOpEditorStringStore
import dev.ipf.whitenoise.android.media.pdf.PdfMetadataResult
import dev.ipf.whitenoise.android.media.pdf.PdfMetadataScrubber
import dev.ipf.whitenoise.android.media.pdf.pdfFixture
import dev.ipf.whitenoise.android.share.PrivateShareFiles
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.ACCOUNT_ID
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.ACCOUNT_REF
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.mediaReference
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.mediaReplyRevisionStub
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.projectedMediaMessage
import dev.ipf.whitenoise.android.ui.conversation.ConversationMediaDraftState
import dev.ipf.whitenoise.android.ui.conversation.ConversationMediaSender
import dev.ipf.whitenoise.android.ui.conversation.ConversationStagedAttachments
import dev.ipf.whitenoise.android.ui.conversation.ImportedShareComposerShelf
import dev.ipf.whitenoise.android.ui.conversation.PhotoEditorMessages
import dev.ipf.whitenoise.android.ui.conversation.StagedAttachmentOwner
import dev.ipf.whitenoise.android.ui.conversation.StagedAttachmentStates
import dev.ipf.whitenoise.android.ui.conversation.media.ComposerPdfState
import dev.ipf.whitenoise.android.ui.conversation.media.safeDocumentDisplayName
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicReference

/**
 * Invariant gate for #5640: staged attachment replies match their authoritative composer draft when send preparation
 * scrubs PDF metadata, auto-addresses the caption to the chat's chosen agent, or expands repeated picks of one
 * composer document URI, while continuing to reject genuine concurrent draft edits and clamping outgoing filenames
 * within both the 120-char ceiling and MDK V2's 255 UTF-8 byte limit.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@OptIn(ExperimentalCoroutinesApi::class)
class MediaReplyDraftAdmissionCoverageTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun clearPreferences() {
        context
            .getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    /** Scrubbed PDF replies, agent-addressed captions, and duplicate document picks all admit cleanly end-to-end. */
    @Test
    fun scrubbedPdfAgentAddressedAndDuplicateDocumentRepliesAdmitWithoutFalseConflict() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val rawPdf = pdfFixture("ghostscript")
            assertTrue(PdfMetadataScrubber.inspect(rawPdf) is PdfMetadataResult.Removable)
            val pdfFile = File.createTempFile("reply-scrubbed", ".pdf").apply { writeBytes(rawPdf) }
            val pdfUri = Uri.fromFile(pdfFile)
            val target = "e4".repeat(32)
            val boundary = ReplyDraftAdmissionBoundary(expectedTarget = target)
            val state = replyAppState(dispatcher, boundary)
            state.agentMessageTargetPreferences.updateTarget(ACCOUNT_REF, GROUP_ID, AGENT_HEX)
            state.profiles.npubs.put(AGENT_HEX, AGENT_NPUB)
            val controller = replyController(state)
            try {
                controller.retryMembers()
                controller.replyingTo = replyRecord(target)
                val staged =
                    stagedComposer(
                        state = state,
                        controller = controller,
                        scope = backgroundScope,
                        documents = listOf(pdfUri, pdfUri),
                        documentIds = mapOf(pdfUri.toString() to SHARED_DOC_ID),
                    )
                val prepared = checkNotNull(staged.mediaDraftState.preparedDocumentAttachments()[pdfUri])
                assertEquals(SHARED_DOC_ID, prepared.nativeDraftAttachmentId)
                boundary.installDraft(
                    text = "review this",
                    attachments = listOf(SHARED_DOC_ID to prepared),
                )

                val outcome = CompletableDeferred<Boolean>()
                staged.confirmAndSend(ComposerAgentPrompt("review this"), outcome::complete)
                joinMutations(state)

                assertTrue("scrubbed duplicate PDF agent-addressed reply must admit", outcome.await())
                val expectedCaption = "@$AGENT_NPUB review this"
                assertEquals(expectedCaption, boundary.stagedCaption)
                assertEquals(expectedCaption, boundary.admittedCaption)
                assertEquals(target, boundary.admittedReplyTarget)
                assertEquals(2, boundary.uploadedPayloads.size)
                assertEquals(2, boundary.stagedAttachments.size)
                assertEquals(SHARED_DOC_ID, boundary.stagedAttachments[0].id)
                assertTrue(boundary.stagedAttachments[1].id.startsWith(DOCUMENT_ATTACHMENT_ID_PREFIX))
                assertFalse(boundary.stagedAttachments[0].id == boundary.stagedAttachments[1].id)
                boundary.uploadedPayloads.forEach { uploaded ->
                    assertFalse("uploaded PDF must be scrubbed", rawPdf.contentEquals(uploaded))
                    assertEquals(PdfMetadataResult.Clean, PdfMetadataScrubber.inspect(uploaded))
                }
                boundary.stagedAttachments.zip(boundary.uploadedPayloads).forEach { (stagedAttachment, uploaded) ->
                    assertTrue(
                        "staged draft bytes must match uploaded scrubbed bytes for MDK ConsumeIfCurrent",
                        stagedAttachment.plaintext.contentEquals(uploaded),
                    )
                }
            } finally {
                pdfFile.delete()
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** A genuine concurrent edit to the native draft still fails closed with a draft conflict and zero uploads. */
    @Test
    fun concurrentDraftEditStillRejectsAgentAddressedAttachmentReply() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val docFile = File.createTempFile("reply-conflict", ".txt").apply { writeText("payload") }
            val docUri = Uri.fromFile(docFile)
            val target = "e5".repeat(32)
            val boundary = ReplyDraftAdmissionBoundary(expectedTarget = target)
            val state = replyAppState(dispatcher, boundary)
            state.agentMessageTargetPreferences.updateTarget(ACCOUNT_REF, GROUP_ID, AGENT_HEX)
            state.profiles.npubs.put(AGENT_HEX, AGENT_NPUB)
            val controller = replyController(state)
            try {
                controller.retryMembers()
                controller.replyingTo = replyRecord(target)
                val staged =
                    stagedComposer(
                        state = state,
                        controller = controller,
                        scope = backgroundScope,
                        documents = listOf(docUri),
                        documentIds = mapOf(docUri.toString() to SHARED_DOC_ID),
                    )
                val prepared = checkNotNull(staged.mediaDraftState.preparedDocumentAttachments()[docUri])
                boundary.installDraft(
                    text = "edited on another device",
                    attachments = listOf(SHARED_DOC_ID to prepared),
                )

                val outcome = CompletableDeferred<Boolean>()
                staged.confirmAndSend(ComposerAgentPrompt("review this"), outcome::complete)
                joinMutations(state)

                assertFalse("concurrently edited draft must be rejected", outcome.await())
                assertTrue("no upload may start on draft conflict", boundary.uploadedPayloads.isEmpty())
                assertEquals(AppText.Resource(R.string.media_reply_draft_conflict), state.toast?.title)
            } finally {
                docFile.delete()
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** Pins raw-caption threading across the attachment-reply call chain and UTF-8 filename clamping wiring. */
    @Test
    fun attachmentReplyCaptionThreadingAndUtf8FilenameCapStayWired() {
        val stagedSource = appModuleSource("$CONVERSATION/ConversationStagedAttachments.kt")
        val confirmBody = stagedSource.functionBody("confirmAndSend")
        assertTrue("confirmAndSend must pass raw caption alongside addressed", "caption.text" in confirmBody)
        assertTrue(
            "sendWithCaption must forward draftCaption to sendStagedAttachments",
            "draftCaption = draftCaption" in stagedSource.functionBody("sendWithCaption"),
        )
        val senderBody =
            appModuleSource("$CONVERSATION/ConversationMediaSender.kt").functionBody("sendStagedAttachments")
        assertTrue("sendStagedAttachments must forward draftCaption", "draftCaption = draftCaption" in senderBody)
        val seedingBody =
            appModuleSource("$CONVERSATION/ConversationAttachmentSeeding.kt").functionBody("seedPreparedAttachments")
        assertTrue("seedPreparedAttachments must forward draftCaption", "draftCaption = draftCaption" in seedingBody)
        val replyDraft = appModuleSource("$STATE/MediaReplyDraft.kt")
        val stageBody = replyDraft.functionBody("stageMediaReply")
        assertTrue("stageMediaReply must compare pre-address draftCaption", "draftCaption.orEmpty()" in stageBody)
        assertTrue("MediaReplyDraft must match remembered pre-scrub bytes", "attachment.nativeDraftBody" in replyDraft)
        assertTrue(
            "MediaReplyDraft must check composer document prefix for duplicate picks",
            "isComposerDocumentAttachmentId()" in replyDraft,
        )
        val safeNameBody = appModuleSource("$MEDIA/MediaPipeline.kt").functionBody("safeDisplayName")
        assertTrue("safeDisplayName must clamp through clampSafeDisplayName", "clampSafeDisplayName(" in safeNameBody)

        val multiByteInputs =
            listOf(
                "報".repeat(100) + ".pdf",
                "😀".repeat(90) + ".png",
                "a" + "😀".repeat(70),
                "a".repeat(100) + "." + "報".repeat(30),
                "\uD800".repeat(100),
            )
        multiByteInputs.forEach { raw ->
            for (result in listOf(
                MediaPipeline.safeDisplayName(raw, "file"),
                safeDocumentDisplayName(raw),
                OutgoingMediaNames.safeRecompressedJpegFileName(raw),
            )) {
                assertTrue("empty name for $raw", result.isNotEmpty())
                assertFalse("NUL in $result", '\u0000' in result)
                assertTrue("UTF-16 cap exceeded: ${result.length}", result.length <= 120)
                val utf8Bytes = result.encodeToByteArray().size
                assertTrue("MDK V2 255 UTF-8 byte cap exceeded: $utf8Bytes", utf8Bytes <= 255)
                assertTrue(result.toByteArray(Charsets.UTF_8).size <= 255)
            }
        }
    }

    /** Creates an app state wired to [boundary] with an empty block list and active test account. */
    private fun replyAppState(
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        boundary: ReplyDraftAdmissionBoundary,
    ): WhiteNoiseAppState {
        val repo =
            MessageDraftRepository(
                InMemoryMessageDraftGateway(),
                EditorSessionStore(NoOpEditorStringStore),
                dispatcher,
            )
        return WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(NoOpDraftPersistence),
            accountIdHexResolver = { ACCOUNT_ID },
            accounts = listOf(StateRecords.accountSummary(label = ACCOUNT_REF, accountIdHex = ACCOUNT_ID)),
            activeAccountRef = ACCOUNT_REF,
            messageDraftRepository = repo,
            initialMarmotRuntime = AppMarmotRuntime("reply-admission-gate", boundary.engine),
        ).also { state ->
            state.runtimeMirrors.blocks.install(BlockListSnapshotFfi(revision = 1uL, users = emptyList()), ACCOUNT_REF)
        }
    }

    /** Builds a group conversation controller with verified membership containing the viewer and targeted agent. */
    private fun replyController(state: WhiteNoiseAppState): ConversationController {
        val members =
            listOf(
                AppGroupMemberRecordFfi(ACCOUNT_ID, ACCOUNT_REF, true),
                AppGroupMemberRecordFfi(AGENT_HEX, null, false),
            )
        val group =
            StateRecords.groupRecord(
                groupIdHex = GROUP_ID,
                profilePresent = true,
                name = "Agent reply group",
                admins = listOf(ACCOUNT_ID),
                relays = listOf("wss://relay.example"),
                nostrGroupIdHex = "04".repeat(32),
                selfMembership = SelfMembershipFfi.MEMBER,
            )
        val snapshot = GroupMemberSnapshot(members)
        return ConversationController(
            appState = state,
            initialGroup = group,
            initialMemberSnapshot = snapshot,
            groupRosterReader = { _, _ ->
                GroupRosterFfi(
                    groupIdHex = GROUP_ID,
                    members =
                        listOf(
                            GroupMemberDetailsFfi(
                                memberIdHex = ACCOUNT_ID,
                                account = ACCOUNT_REF,
                                local = true,
                                isAdmin = true,
                                isSelf = true,
                                npub = "npub-$ACCOUNT_ID",
                                displayName = null,
                            ),
                            GroupMemberDetailsFfi(
                                memberIdHex = AGENT_HEX,
                                account = null,
                                local = false,
                                isAdmin = false,
                                isSelf = false,
                                npub = AGENT_NPUB,
                                displayName = null,
                            ),
                        ),
                    epoch = 1uL,
                    rosterRevision = 1uL,
                    selfMembership = SelfMembershipFfi.MEMBER,
                    memberCount = 2u,
                    lifecycleState = GroupLifecycleStateFfi.STABLE,
                )
            },
            mediaImetaTagsBuilder = { _, _, _ -> listOf(ConversationMediaSendFixtures.mediaImetaTag()) },
            markdownParser = { EMPTY_MARKDOWN_DOCUMENT },
        ).apply { membersVerified = true }
    }

    /** Prepares a real composer attachment owner with the supplied staged documents and explicit native IDs. */
    private suspend fun TestScope.stagedComposer(
        state: WhiteNoiseAppState,
        controller: ConversationController,
        scope: CoroutineScope,
        documents: List<Uri>,
        documentIds: Map<String, String>,
    ): ConversationStagedAttachments {
        val sender = ConversationMediaSender(state, controller, context) {}
        val mediaDraftState =
            ConversationMediaDraftState(state, controller, context, scope, PhotoEditorMessages("", "", "", ""))
        mediaDraftState.updateInputs(emptyList(), documents, ACCOUNT_REF, documentIds)
        mediaDraftState.restorePersistedAttachments()
        mediaDraftState.prepareMissingAttachments()
        joinMutations(state)
        documents.distinct().forEach { uri ->
            val prepared = mediaDraftState.preparedDocuments[uri]
            val name = prepared?.attachment?.fileName ?: uri.lastPathSegment.orEmpty()
            val bytes = prepared?.attachment?.plaintext
            val metadata = bytes?.let(PdfMetadataScrubber::inspect) ?: PdfMetadataResult.NotPdf
            sender.pdfChoices.record(uri, ComposerPdfState(name, metadata, prepared))
        }
        val mediaSlots =
            mutableStateOf<List<dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot>>(emptyList())
        val documentUris = mutableStateOf(documents)
        val documentDraftIds = mutableStateOf(documentIds)
        val states =
            StagedAttachmentStates(
                mediaSlots = mediaSlots,
                documentUris = documentUris,
                documentDraftIds = documentDraftIds,
                mediaPreviewIndex = mutableStateOf(null),
                stagedDocument = mutableStateOf(null),
                importedShareFiles = PrivateShareFiles(context),
                sendClaim = StagedAttachmentSendClaim(),
                importedShareShelf =
                    ImportedShareComposerShelf(mediaSlots, documentUris, documentDraftIds, ACCOUNT_REF, GROUP_ID),
                importedShareAccount = ACCOUNT_REF,
                activeMediaDraft = AtomicReference(mediaDraftState),
            )
        val row = chatListItemFromProjection(notificationChatListRow().copy(groupIdHex = GROUP_ID))
        return ConversationStagedAttachments(
            owner = StagedAttachmentOwner(state, controller, row, sender, context),
            states = states,
            mediaDraftState = mediaDraftState,
            onAfterSend = {},
        )
    }

    /** Joins every queued mutation job spawned by the composer send pipeline, including nested handoffs. */
    private suspend fun TestScope.joinMutations(state: WhiteNoiseAppState) {
        while (true) {
            testScheduler.advanceUntilIdle()
            val active =
                state.mutationsScope.coroutineContext.job.children
                    .filter { it.isActive }
                    .toList()
            if (active.isEmpty()) break
            active.forEach { it.join() }
        }
    }

    /** Builds a human-authored projected message record usable as a reply target. */
    private fun replyRecord(target: String) =
        TimelineProjector
            .toAppMessageRecord(projectedMediaMessage(1uL, mediaReference()))
            .copy(messageIdHex = target, sender = HUMAN_SENDER_HEX)

    /** Native boundary enforcing revision-bound draft reads, reply staging, upload, and prepared-reply admission. */
    private class ReplyDraftAdmissionBoundary(
        private val expectedTarget: String,
    ) {
        private var currentRevision: MessageDraftRevisionFfi = mediaReplyRevisionStub()
        private var currentDraft: SelectedMessageDraftContentFfi? = null
        private val draftBodies = linkedMapOf<String, ByteArray>()

        var stagedCaption: String? = null
        var stagedAttachments: List<MessageDraftAttachmentFfi> = emptyList()
        var admittedCaption: String? = null
        var admittedReplyTarget: String? = null
        val uploadedPayloads = mutableListOf<ByteArray>()

        /** Populates the native draft with [text] and [attachments] at a fresh revision. */
        fun installDraft(
            text: String,
            attachments: List<Pair<String, PendingAttachment>>,
        ) {
            currentRevision = mediaReplyRevisionStub()
            draftBodies.clear()
            val descriptors =
                attachments.map { (id, pick) ->
                    draftBodies[id] = pick.plaintextBytes
                    SelectedMessageDraftAttachmentFfi(
                        id = id,
                        fileName = pick.fileName,
                        mediaType = pick.mediaType,
                        plaintextSize = pick.plaintextBytes.size.toULong(),
                        dim = pick.dim,
                        thumbhash = pick.thumbhash,
                        durationSeconds = null,
                        waveformSamples = emptyList(),
                    )
                }
            currentDraft = SelectedMessageDraftContentFfi(GROUP_ID, text, null, descriptors, 1L, 1L)
        }

        val engine: MarmotInterface =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { proxy, method, args ->
                val outcome: Any? =
                    when (val name = method.name.substringBefore('-')) {
                        "toString" -> "reply-draft-admission-boundary"
                        "hashCode" -> System.identityHashCode(proxy)
                        "equals" -> proxy === args?.firstOrNull()
                        "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                        "localSendStatus" -> null
                        "groupMembers" ->
                            listOf(
                                AppGroupMemberRecordFfi(ACCOUNT_ID, ACCOUNT_REF, true),
                                AppGroupMemberRecordFfi(AGENT_HEX, null, false),
                            )
                        "timelineMessages" ->
                            dev.ipf.marmotkit.TimelinePageFfi(emptyList(), hasMoreBefore = false, hasMoreAfter = false)
                        "parseMarkdown" -> EMPTY_MARKDOWN_DOCUMENT
                        "npub" -> AGENT_NPUB
                        "selectedMessageDraft" -> SelectedMessageDraftFfi(currentRevision, currentDraft)
                        "messageDraftAttachmentIfRevision" -> {
                            assertEquals(currentRevision, args!![1])
                            draftBodies[args[2] as String]
                        }
                        "saveMessageDraftIfRevision" -> {
                            assertEquals(currentRevision, args!![1])
                            stagedCaption = args[2] as String
                            val replyTo = args[3] as String?
                            @Suppress("UNCHECKED_CAST")
                            stagedAttachments = args[4] as List<MessageDraftAttachmentFfi>
                            currentRevision = mediaReplyRevisionStub()
                            draftBodies.clear()
                            val descriptors =
                                stagedAttachments.map { item ->
                                    draftBodies[item.id] = item.plaintext
                                    SelectedMessageDraftAttachmentFfi(
                                        id = item.id,
                                        fileName = item.fileName,
                                        mediaType = item.mediaType,
                                        plaintextSize = item.plaintext.size.toULong(),
                                        dim = item.dim,
                                        thumbhash = item.thumbhash,
                                        durationSeconds = null,
                                        waveformSamples = emptyList(),
                                    )
                                }
                            currentDraft =
                                SelectedMessageDraftContentFfi(
                                    GROUP_ID,
                                    stagedCaption.orEmpty(),
                                    replyTo,
                                    descriptors,
                                    1L,
                                    2L,
                                )
                            SelectedMessageDraftFfi(currentRevision, currentDraft)
                        }
                        "uploadMediaWithClientToken" -> {
                            val request = args!![2] as MediaUploadRequestFfi
                            val results =
                                request.attachments.map { item ->
                                    uploadedPayloads += item.plaintext
                                    MediaUploadAttachmentResultFfi(
                                        mediaReference().copy(fileName = item.fileName, mediaType = item.mediaType),
                                        item.plaintext.size.toULong(),
                                    )
                                }
                            MediaUploadSubmissionFfi(MediaUploadResultFfi(results, null), null)
                        }
                        "sendPreparedMediaReplyWithClientToken" -> {
                            admittedReplyTarget = args!![2] as String
                            admittedCaption = args[4] as String?
                            assertEquals(expectedTarget, admittedReplyTarget)
                            assertNotNull(args[6])
                            assertEquals(currentRevision, args[6])
                            LocalSendAcceptanceFfi(args[5] as String, "confirmed-reply")
                        }
                        "mediaImetaTags" -> emptyList<Any>()
                        "clearMessageDraft", "deleteMessageDraft" -> Unit
                        else -> error("Unexpected Marmot call: $name")
                    }
                outcome
            } as MarmotInterface
    }

    private companion object {
        const val STATE = "src/main/java/dev/ipf/whitenoise/android/state"
        const val CONVERSATION = "src/main/java/dev/ipf/whitenoise/android/ui/conversation"
        const val MEDIA = "src/main/java/dev/ipf/whitenoise/android/media"
        const val SHARED_DOC_ID = "document-shared-pdf-1"
        val GROUP_ID = "b2".repeat(32)
        val AGENT_HEX = "aa".repeat(32)
        val HUMAN_SENDER_HEX = "cc".repeat(32)
        const val AGENT_NPUB = "npub1agentaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
    }
}
