package dev.ipf.whitenoise.android.state

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.mutableStateOf
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.GroupMemberDetailsFfi
import dev.ipf.marmotkit.GroupRosterFfi
import dev.ipf.marmotkit.LocalSendAcceptanceFfi
import dev.ipf.marmotkit.LocalSendStatusFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaUploadAttachmentResultFfi
import dev.ipf.marmotkit.MediaUploadRequestFfi
import dev.ipf.marmotkit.MediaUploadResultFfi
import dev.ipf.marmotkit.MediaUploadSubmissionFfi
import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.marmotkit.MessageDraftAttachmentInputFfi
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.SelectedMessageDraftAttachmentFfi
import dev.ipf.marmotkit.SelectedMessageDraftContentFfi
import dev.ipf.marmotkit.SelectedMessageDraftFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.core.EMPTY_MARKDOWN_DOCUMENT
import dev.ipf.whitenoise.android.core.TimelineProjector
import dev.ipf.whitenoise.android.media.editor.EditorSessionStore
import dev.ipf.whitenoise.android.media.editor.MarmotMessageDraftGateway
import dev.ipf.whitenoise.android.media.editor.MessageDraftRepository
import dev.ipf.whitenoise.android.media.editor.NoOpEditorStringStore
import dev.ipf.whitenoise.android.media.pdf.PdfMetadataResult
import dev.ipf.whitenoise.android.media.pdf.PdfMetadataScrubber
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
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicReference

/** Shared Robolectric fixture for stateful attachment-reply draft admission, rollback, and recovery tests (#5640). */
internal object MediaReplyDraftAdmissionFixture {
    const val SHARED_DOC_ID = "document-shared-pdf-1"
    val GROUP_ID = "b2".repeat(32)
    val AGENT_HEX = "aa".repeat(32)
    val AGENT_B_HEX = "bb".repeat(32)
    val HUMAN_SENDER_HEX = "cc".repeat(32)
    const val AGENT_NPUB = "npub1agentaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
    const val AGENT_B_NPUB = "npub1agentbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"

    /** Creates an app state whose draft repository and runtime share the same stateful [boundary]. */
    fun replyAppState(
        context: Context,
        dispatcher: CoroutineDispatcher,
        boundary: ReplyDraftAdmissionBoundary,
        marmotIoDispatcher: CoroutineDispatcher = MarmotDispatchers.marmotIo,
    ): WhiteNoiseAppState {
        val repo =
            MessageDraftRepository(
                MarmotMessageDraftGateway { boundary.engine },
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
            marmotIoDispatcher = marmotIoDispatcher,
        ).also { state ->
            state.runtimeMirrors.blocks.install(BlockListSnapshotFfi(revision = 1uL, users = emptyList()), ACCOUNT_REF)
            state.profiles.npubs.put(AGENT_HEX, AGENT_NPUB)
            state.profiles.npubs.put(AGENT_B_HEX, AGENT_B_NPUB)
        }
    }

    /** Builds a group conversation controller with verified membership containing the viewer and both test agents. */
    fun replyController(
        state: WhiteNoiseAppState,
        onPrepare: () -> Unit = {},
    ): ConversationController {
        val members =
            listOf(
                AppGroupMemberRecordFfi(ACCOUNT_ID, ACCOUNT_REF, true),
                AppGroupMemberRecordFfi(AGENT_HEX, null, false),
                AppGroupMemberRecordFfi(AGENT_B_HEX, null, false),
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
        return ConversationController(
            appState = state,
            initialGroup = group,
            initialMemberSnapshot = GroupMemberSnapshot(members),
            groupRosterReader = { _, _ -> testRoster() },
            mediaImetaTagsBuilder = { _, _, _ -> listOf(ConversationMediaSendFixtures.mediaImetaTag()) },
            markdownParser = {
                onPrepare()
                EMPTY_MARKDOWN_DOCUMENT
            },
        ).apply { membersVerified = true }
    }

    /** Prepares a real composer attachment owner with the supplied staged documents and explicit native IDs. */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun TestScope.stagedComposer(
        context: Context,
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
        val mediaSlots = mutableStateOf<List<PendingMediaSlot>>(emptyList())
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
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun TestScope.joinMutations(state: WhiteNoiseAppState) {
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
    fun replyRecord(target: String) =
        TimelineProjector
            .toAppMessageRecord(projectedMediaMessage(1uL, mediaReference()))
            .copy(messageIdHex = target, sender = HUMAN_SENDER_HEX)

    /** Builds the verified group roster containing self plus both test agents. */
    private fun testRoster(): GroupRosterFfi =
        GroupRosterFfi(
            groupIdHex = GROUP_ID,
            members =
                listOf(
                    GroupMemberDetailsFfi(ACCOUNT_ID, ACCOUNT_REF, true, true, true, "npub-$ACCOUNT_ID", null),
                    GroupMemberDetailsFfi(AGENT_HEX, null, false, false, false, AGENT_NPUB, null),
                    GroupMemberDetailsFfi(AGENT_B_HEX, null, false, false, false, AGENT_B_NPUB, null),
                ),
            epoch = 1uL,
            rosterRevision = 1uL,
            selfMembership = SelfMembershipFfi.MEMBER,
            memberCount = 3u,
            lifecycleState = GroupLifecycleStateFfi.STABLE,
        )
}

/** Stateful native boundary enforcing revision checks, Inline/Retained/Removed writes, uploads, and reply admission. */
internal class ReplyDraftAdmissionBoundary(
    private val expectedTarget: String,
    var failNextUploads: Int = 0,
    var onSelectedDraftRead: (() -> Unit)? = null,
    var onReplyStaged: (() -> Unit)? = null,
    var onAdmitReply: (() -> Unit)? = null,
    var onUploadStarted: (() -> Unit)? = null,
    var failNextInputsSavesWithConflict: Int = 0,
    var throwAfterAdmitReply: Boolean = false,
    var localSendStatusHandler: (() -> LocalSendStatusFfi?)? = null,
) {
    var currentRevision: MessageDraftRevisionFfi = mediaReplyRevisionStub()
        private set
    var currentDraft: SelectedMessageDraftContentFfi? = null
        private set
    val draftBodies = linkedMapOf<String, ByteArray>()

    var stagedCaption: String? = null
    var stagedAttachments: List<MessageDraftAttachmentFfi> = emptyList()
    var admittedCaption: String? = null
    var admittedReplyTarget: String? = null
    val uploadedPayloads = mutableListOf<ByteArray>()
    val uploadedFileNames = mutableListOf<String>()
    var uploadAttempts = 0

    /** Replaces the native draft with [text] and [attachments] at a fresh revision. */
    fun installDraft(
        text: String,
        attachments: List<Pair<String, PendingAttachment>>,
        replyTo: String? = null,
    ) {
        currentRevision = mediaReplyRevisionStub()
        draftBodies.clear()
        val descriptors =
            attachments.map { (id, pick) ->
                draftBodies[id] = pick.plaintextBytes.copyOf()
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
        currentDraft =
            SelectedMessageDraftContentFfi(
                MediaReplyDraftAdmissionFixture.GROUP_ID,
                text,
                replyTo,
                descriptors,
                1L,
                1L,
            )
    }

    /** Saves a full inline draft list after checking [revision] and updates [currentRevision] and [draftBodies]. */
    private fun applySaveIfRevision(
        revision: MessageDraftRevisionFfi,
        text: String,
        replyTo: String?,
        attachments: List<MessageDraftAttachmentFfi>,
    ): SelectedMessageDraftFfi {
        if (revision !== currentRevision) throw MarmotKitException.MessageDraftRevisionConflict()
        stagedCaption = text
        stagedAttachments = attachments.map { it.copy(plaintext = it.plaintext.copyOf()) }
        currentRevision = mediaReplyRevisionStub()
        draftBodies.clear()
        val descriptors =
            stagedAttachments.map { item ->
                draftBodies[item.id] = item.plaintext.copyOf()
                SelectedMessageDraftAttachmentFfi(
                    item.id,
                    item.fileName,
                    item.mediaType,
                    item.plaintext.size.toULong(),
                    item.dim,
                    item.thumbhash,
                    item.durationSeconds,
                    item.waveformSamples,
                )
            }
        currentDraft =
            SelectedMessageDraftContentFfi(MediaReplyDraftAdmissionFixture.GROUP_ID, text, replyTo, descriptors, 1L, 2L)
        onReplyStaged?.invoke()
        return SelectedMessageDraftFfi(currentRevision, currentDraft)
    }

    /** Applies Inline, Retained, and Removed inputs against [revision], mirroring MDK's revisioned draft store. */
    private fun applyInputsIfRevision(
        revision: MessageDraftRevisionFfi,
        text: String,
        replyTo: String?,
        inputs: List<MessageDraftAttachmentInputFfi>,
    ): SelectedMessageDraftFfi {
        if (failNextInputsSavesWithConflict > 0) {
            failNextInputsSavesWithConflict--
            throw MarmotKitException.MessageDraftRevisionConflict()
        }
        if (revision !== currentRevision) throw MarmotKitException.MessageDraftRevisionConflict()
        val priorDescriptors = currentDraft?.mediaAttachments.orEmpty().associateBy { it.id }
        val priorBodies = HashMap(draftBodies)
        val nextDescriptors = mutableListOf<SelectedMessageDraftAttachmentFfi>()
        val nextBodies = linkedMapOf<String, ByteArray>()
        // The input API retains unnamed rows, including every attachment on a text-only revision advance.
        val changes = inputs.ifEmpty { priorDescriptors.keys.map { MessageDraftAttachmentInputFfi.Retained(it) } }
        changes.forEach { input ->
            when (input) {
                is MessageDraftAttachmentInputFfi.Inline -> {
                    val item = input.attachment
                    nextBodies[item.id] = item.plaintext.copyOf()
                    nextDescriptors +=
                        SelectedMessageDraftAttachmentFfi(
                            item.id,
                            item.fileName,
                            item.mediaType,
                            item.plaintext.size.toULong(),
                            item.dim,
                            item.thumbhash,
                            item.durationSeconds,
                            item.waveformSamples,
                        )
                }
                is MessageDraftAttachmentInputFfi.Retained -> {
                    val desc = requireNotNull(priorDescriptors[input.id]) { "Missing retained descriptor ${input.id}" }
                    nextBodies[input.id] = requireNotNull(priorBodies[input.id]).copyOf()
                    nextDescriptors += desc
                }
                is MessageDraftAttachmentInputFfi.Removed -> Unit
            }
        }
        currentRevision = mediaReplyRevisionStub()
        draftBodies.clear()
        draftBodies.putAll(nextBodies)
        currentDraft =
            SelectedMessageDraftContentFfi(
                currentDraft?.groupIdHex ?: MediaReplyDraftAdmissionFixture.GROUP_ID,
                text,
                replyTo,
                nextDescriptors,
                1L,
                (currentDraft?.updatedAtMs ?: 2L) + 1L,
            )
        return SelectedMessageDraftFfi(currentRevision, currentDraft)
    }

    /** MDK moves the draft and its stored rows to the joined successor under a new revision. */
    fun moveDraftTo(group: String) {
        currentRevision = mediaReplyRevisionStub()
        currentDraft = currentDraft?.copy(groupIdHex = group)
    }

    /** Simulates a concurrent draft text (and optional reply/attachment) save advancing [currentRevision]. */
    fun saveConcurrentEdit(
        content: String,
        replyTo: String? = currentDraft?.replyToMessageIdHex,
        replaceBodies: Map<String, ByteArray> = emptyMap(),
        appendAttachments: List<MessageDraftAttachmentFfi> = emptyList(),
    ) {
        val current = currentDraft
        val updatedDescriptors =
            current?.mediaAttachments.orEmpty().map { desc ->
                val replacement = replaceBodies[desc.id]
                if (replacement != null) {
                    draftBodies[desc.id] = replacement.copyOf()
                    desc.copy(plaintextSize = replacement.size.toULong())
                } else {
                    desc
                }
            } +
                appendAttachments.map { item ->
                    draftBodies[item.id] = item.plaintext.copyOf()
                    SelectedMessageDraftAttachmentFfi(
                        item.id,
                        item.fileName,
                        item.mediaType,
                        item.plaintext.size.toULong(),
                        item.dim,
                        item.thumbhash,
                        item.durationSeconds,
                        item.waveformSamples,
                    )
                }
        currentRevision = mediaReplyRevisionStub()
        currentDraft =
            SelectedMessageDraftContentFfi(
                current?.groupIdHex ?: MediaReplyDraftAdmissionFixture.GROUP_ID,
                content,
                replyTo,
                updatedDescriptors,
                1L,
                (current?.updatedAtMs ?: 1L) + 1L,
            )
    }

    /** Handles media uploads with optional controlled failures and MDK's 255 UTF-8 byte filename validation. */
    private fun handleUpload(request: MediaUploadRequestFfi): MediaUploadSubmissionFfi {
        uploadAttempts++
        onUploadStarted?.invoke()
        request.attachments.forEach { item ->
            val utf8 = item.fileName.encodeToByteArray(throwOnInvalidSequence = true)
            require(utf8.isNotEmpty() && utf8.size <= 255 && '\u0000' !in item.fileName) {
                "MDK V2 filename check failed: ${utf8.size} bytes"
            }
        }
        if (failNextUploads > 0) {
            failNextUploads--
            error("controlled upload failure")
        }
        val results =
            request.attachments.map { item ->
                uploadedPayloads += item.plaintext.copyOf()
                uploadedFileNames += item.fileName
                MediaUploadAttachmentResultFfi(
                    mediaReference().copy(fileName = item.fileName, mediaType = item.mediaType),
                    item.plaintext.size.toULong(),
                )
            }
        return MediaUploadSubmissionFfi(MediaUploadResultFfi(results, null), null)
    }

    private val proxyEngine: MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, args ->
            when (val name = method.name.substringBefore('-')) {
                "toString" -> "reply-draft-admission-boundary"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                "localSendStatus" -> localSendStatusHandler?.invoke()
                "groupMembers" ->
                    listOf(
                        AppGroupMemberRecordFfi(ACCOUNT_ID, ACCOUNT_REF, true),
                        AppGroupMemberRecordFfi(MediaReplyDraftAdmissionFixture.AGENT_HEX, null, false),
                        AppGroupMemberRecordFfi(MediaReplyDraftAdmissionFixture.AGENT_B_HEX, null, false),
                    )
                "timelineMessages" ->
                    dev.ipf.marmotkit.TimelinePageFfi(emptyList(), hasMoreBefore = false, hasMoreAfter = false)
                "parseMarkdown" -> EMPTY_MARKDOWN_DOCUMENT
                "npub" ->
                    if (args?.firstOrNull() == MediaReplyDraftAdmissionFixture.AGENT_B_HEX) {
                        MediaReplyDraftAdmissionFixture.AGENT_B_NPUB
                    } else {
                        MediaReplyDraftAdmissionFixture.AGENT_NPUB
                    }
                "uploadMediaWithClientToken" -> handleUpload(args!![2] as MediaUploadRequestFfi)
                "mediaImetaTags" -> emptyList<Any>()
                "clearMessageDraft", "deleteMessageDraft" -> {
                    currentRevision = mediaReplyRevisionStub()
                    currentDraft = null
                    draftBodies.clear()
                }
                else -> error("Unexpected Marmot call: $name")
            }
        } as MarmotInterface

    val engine: MarmotInterface =
        object : MarmotInterface by proxyEngine {
            // A Java proxy would wrap checked MarmotKit exceptions and hide the typed refusal from admission.
            override suspend fun sendPreparedMediaReplyWithClientToken(
                accountRef: String,
                groupIdHex: String,
                targetMessageId: String,
                attachments: List<MediaAttachmentReferenceFfi>,
                caption: String?,
                clientToken: String,
                consumingDraft: MessageDraftRevisionFfi?,
            ): LocalSendAcceptanceFfi {
                onAdmitReply?.invoke()
                admittedReplyTarget = targetMessageId
                admittedCaption = caption
                if (expectedTarget.isNotEmpty()) {
                    require(admittedReplyTarget == expectedTarget) {
                        "Unexpected reply target $admittedReplyTarget"
                    }
                }
                if (consumingDraft === currentRevision) {
                    currentRevision = mediaReplyRevisionStub()
                    currentDraft = null
                    draftBodies.clear()
                }
                if (throwAfterAdmitReply) {
                    throwAfterAdmitReply = false
                    error("interrupted after native admission")
                }
                return LocalSendAcceptanceFfi(clientToken, "confirmed-reply")
            }

            override fun selectedMessageDraft(
                accountRef: String,
                groupIdHex: String,
            ): SelectedMessageDraftFfi {
                onSelectedDraftRead?.invoke()
                return SelectedMessageDraftFfi(currentRevision, currentDraft)
            }

            override fun messageDraftAttachmentIfRevision(
                accountRef: String,
                revision: MessageDraftRevisionFfi,
                attachmentId: String,
            ): ByteArray? {
                if (revision !== currentRevision) throw MarmotKitException.MessageDraftRevisionConflict()
                return draftBodies[attachmentId]?.copyOf()
            }

            override fun saveMessageDraftIfRevision(
                accountRef: String,
                revision: MessageDraftRevisionFfi,
                content: String,
                replyToMessageIdHex: String?,
                mediaAttachments: List<MessageDraftAttachmentFfi>,
            ): SelectedMessageDraftFfi = applySaveIfRevision(revision, content, replyToMessageIdHex, mediaAttachments)

            override fun saveMessageDraftInputsIfRevision(
                accountRef: String,
                revision: MessageDraftRevisionFfi,
                content: String,
                replyToMessageIdHex: String?,
                mediaAttachments: List<MessageDraftAttachmentInputFfi>,
            ): SelectedMessageDraftFfi = applyInputsIfRevision(revision, content, replyToMessageIdHex, mediaAttachments)

            override fun clearMessageDraftIfRevision(
                accountRef: String,
                revision: MessageDraftRevisionFfi,
            ): SelectedMessageDraftFfi {
                if (revision !== currentRevision) throw MarmotKitException.MessageDraftRevisionConflict()
                currentRevision = mediaReplyRevisionStub()
                currentDraft = null
                draftBodies.clear()
                return SelectedMessageDraftFfi(currentRevision, null)
            }
        }
}
