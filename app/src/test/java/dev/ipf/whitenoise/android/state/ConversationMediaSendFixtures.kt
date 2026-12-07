package dev.ipf.whitenoise.android.state

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppBlobEndpointFfi
import dev.ipf.marmotkit.AppGroupEncryptedMediaComponentFfi
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AppProtocolProfileFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListMessageDeliveryStateFfi
import dev.ipf.marmotkit.ChatListMessagePreviewFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.DeletionSourceFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.GroupMemberDetailsFfi
import dev.ipf.marmotkit.GroupRosterFfi
import dev.ipf.marmotkit.LocalSendAcceptanceFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaFileUploadRequestFfi
import dev.ipf.marmotkit.MediaLocatorFfi
import dev.ipf.marmotkit.MediaUploadAttachmentResultFfi
import dev.ipf.marmotkit.MediaUploadRequestFfi
import dev.ipf.marmotkit.MediaUploadResultFfi
import dev.ipf.marmotkit.MediaUploadSubmissionFfi
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.SelectedMessageDraftFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.marmotkit.SendMaintenanceDispositionFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.marmotkit.TimelineMessageChangeFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelineReactionSummaryFfi
import dev.ipf.marmotkit.TimelineUpdateTriggerFfi
import dev.ipf.whitenoise.android.core.MessageAttachments
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.media.sandbox.ImageInspection
import dev.ipf.whitenoise.android.media.sandbox.MediaDecodeTransport
import dev.ipf.whitenoise.android.media.sandbox.MediaTrustScope
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.ACCOUNT_ID
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.ACCOUNT_REF
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.CONFIRMED_MESSAGE_ID
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.ChunkUploads
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.DELETE_POLL_ATTEMPTS
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.DELETE_POLL_INTERVAL_MS
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.FILE_BATCH_CIPHERTEXT_BYTES
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.GROUP_ID
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.IN_MEMORY_DOCUMENT_BYTES
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.SCRIPTED_DECLARED_BYTES
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.SCRIPTED_DOCUMENT_BYTES
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.SENDER_PICKS_AUTHORITY
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.STAGED_VIDEO_BYTES
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.TestDraftPersistence
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.VIDEO_BYTES
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.VIDEO_MEDIA_TYPE
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.acceptedPendingSummary
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.applyProjection
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.assertDraftlessMediaUsesTokenBoundNativeAdmission
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.attachedChatsController
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.authoritativeRoster
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.awaitDeleted
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.awaitPhotoQueuedOrSettled
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.chatListRow
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.composerSender
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.emptyMarkdownDocument
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.encryptedMediaComponent
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.fileBackedController
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.fixtureScopes
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.group
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.inMemoryDocument
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.mediaAdmissionBoundary
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.mediaImetaTag
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.mediaReference
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.mediaReplyRevisionStub
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.memberSnapshot
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.oneAttachmentUpload
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.pendingVideo
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.projectedMediaMessage
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.recordingUploadController
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.scriptedDocument
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.senderLimits
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.stagedVideo
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.twoAttachmentUpload
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.uploadResult
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.videoReference
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.voiceRetryController
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.voiceRetryReview
import dev.ipf.whitenoise.android.ui.conversation.ConversationMediaSender
import dev.ipf.whitenoise.android.ui.conversation.ScriptedPick
import dev.ipf.whitenoise.android.ui.conversation.ScriptedPickProvider
import dev.ipf.whitenoise.android.ui.conversation.composer.VoiceRecordingReview
import dev.ipf.whitenoise.android.ui.conversation.media.FILE_BACKED_ATTACHMENT_MAX_BYTES
import dev.ipf.whitenoise.android.ui.conversation.media.FileBackedSendLimits
import dev.ipf.whitenoise.android.ui.conversation.media.uploadSourcesDirectory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Joins every fixture-owned IO handoff before resetting Main, including after timeout.
 */
internal suspend fun finishMediaFixture(
    controller: ConversationController,
    state: WhiteNoiseAppState,
) = withContext(NonCancellable) {
    val chats = state.chatsController
    val scopes = fixtureScopes(controller) + fixtureScopes(state) + (chats?.let(::fixtureScopes) ?: emptyList())
    controller.onCleared()
    chats?.onCleared()
    val jobs = scopes.map { it.coroutineContext.job }.distinct()
    jobs.forEach { it.cancel() }
    jobs.forEach { it.join() }
}

/** Builds a single account owner with process-local drafts and no real relay connection. */
internal fun mediaSendReconciliationAppState() =
    WhiteNoiseAppState(
        context = ApplicationProvider.getApplicationContext(),
        draftStore = DraftStore(TestDraftPersistence()),
        accountIdHexResolver = { ACCOUNT_ID },
        accounts =
            listOf(
                AccountSummaryFfi(
                    label = ACCOUNT_REF,
                    accountIdHex = ACCOUNT_ID,
                    localSigning = true,
                    externalSigning = false,
                    signedOut = false,
                    running = true,
                    unlinked = false,
                ),
            ),
        activeAccountRef = ACCOUNT_REF,
    )

/**
 * A controller whose native uploads go to [inMemory] or [fromFiles], so a test in another package can inspect the
 * exact bytes and files a send hands to MDK. Each upload result is accepted and publication succeeds as in
 * [fileBackedController].
 */
internal fun uploadCapturingController(
    state: WhiteNoiseAppState,
    inMemory: suspend (MediaUploadRequestFfi) -> MediaUploadResultFfi,
    fromFiles: suspend (MediaFileUploadRequestFfi) -> MediaUploadResultFfi,
) = ConversationController(
    appState = state,
    initialGroup = group(),
    initialMemberSnapshot = memberSnapshot(),
    groupRosterReader = { _, _ -> authoritativeRoster() },
    mediaUploader = { _, _, request -> inMemory(request) },
    mediaFileUploader = { _, _, request, _ -> fromFiles(request) },
    fileBatchCiphertextBytes = { FILE_BATCH_CIPHERTEXT_BYTES },
    mediaImetaTagsBuilder = { _, _, _ -> listOf(mediaImetaTag()) },
    mediaPublisher = { _, _, _, _ -> requireNotNull(uploadResult(mediaReference()).sent) },
    markdownParser = { emptyMarkdownDocument() },
)

/** An accepted, not yet published upload result for [count] attachments. */
internal fun acceptedUploadResult(count: Int) =
    MediaUploadResultFfi(
        attachments = List(count) { MediaUploadAttachmentResultFfi(mediaReference(), 4uL) },
        sent = null,
    )

/**
 * A controller for collection-operation tests: each in-memory upload runs [upload] and returns one reference
 * per attachment, and each publish runs [publish] with its caption and is accepted pending under its own
 * canonical id, so several chunks never share a bridge. [disappearingSecs] sets the group's timer.
 */
internal fun collectionLifecycleController(
    state: WhiteNoiseAppState,
    disappearingSecs: ULong = 0uL,
    upload: suspend (MediaUploadRequestFfi) -> Unit = {},
    publish: suspend (String?) -> Unit = {},
): ConversationController {
    var published = 0
    return ConversationController(
        appState = state,
        initialGroup = group().copy(disappearingMessageSecs = disappearingSecs),
        initialMemberSnapshot = memberSnapshot(),
        groupRosterReader = { _, _ -> authoritativeRoster() },
        mediaUploader = { _, _, request ->
            upload(request)
            acceptedUploadResult(request.attachments.size)
        },
        mediaImetaTagsBuilder = { _, _, _ -> listOf(mediaImetaTag()) },
        mediaPublisher = { _, _, _, caption ->
            publish(caption)
            published += 1
            acceptedPendingSummary().copy(messageIds = listOf("%064x".format(published)))
        },
        markdownParser = { emptyMarkdownDocument() },
    )
}

/** Fixtures shared by the media send reconciliation test classes. */
internal object ConversationMediaSendFixtures {
    /** One queued video whose retained bytes stand in for a real clip's poster source. */
    fun pendingVideo() =
        PendingAttachment(
            plaintextBytes = VIDEO_BYTES,
            mediaType = VIDEO_MEDIA_TYPE,
            fileName = "clip.mp4",
            dim = "1280x720",
        )

    /** The fixture owns these standalone scopes; production disposal deliberately remains synchronous. */
    fun fixtureScopes(owner: Any): List<CoroutineScope> =
        owner.javaClass.declaredFields
            .filter { CoroutineScope::class.java.isAssignableFrom(it.type) }
            .mapNotNull { field -> field.apply { isAccessible = true }.get(owner) as CoroutineScope? }

    /** Mounts the existing chat-list bridge so accepted media preview replacement remains observable. */
    fun attachedChatsController(appState: WhiteNoiseAppState): ChatsController =
        ChatsController(
            appState = appState,
            initialAccountRef = ACCOUNT_REF,
            memberSnapshotLoader = { _, _ -> emptyList() },
        ).also { chatsController ->
            appState.attachChatsController(chatsController)
            chatsController.setChatListVisible(false)
            chatsController.applyChatListRow(chatListRow())
        }

    /** Delivers a canonical native timeline upsert through the production live-change path. */
    fun applyProjection(
        controller: ConversationController,
        message: TimelineMessageRecordFfi,
    ) {
        controller.testApplyLiveTimelineChanges(
            listOf(
                TimelineMessageChangeFfi.Upsert(
                    trigger = TimelineUpdateTriggerFfi.NEW_MESSAGE,
                    message = message,
                ),
            ),
        )
    }

    /** Returns a native upload result referencing one validated synthetic attachment. */
    fun uploadResult(reference: MediaAttachmentReferenceFfi) =
        MediaUploadResultFfi(
            attachments =
                listOf(
                    MediaUploadAttachmentResultFfi(
                        reference = reference,
                        encryptedSizeBytes = 4uL,
                    ),
                ),
            sent =
                SendSummaryFfi(
                    published = 1u,
                    messageIds = listOf(CONFIRMED_MESSAGE_ID),
                    acceptDisposition = SendAcceptDispositionFfi.PUBLISHED,
                    maintenanceDisposition = SendMaintenanceDispositionFfi.READY,
                ),
        )

    /** Represents durable acceptance without waiting for relay publication. */
    fun acceptedPendingSummary() =
        SendSummaryFfi(
            published = 0u,
            messageIds = listOf(CONFIRMED_MESSAGE_ID),
            acceptDisposition = SendAcceptDispositionFfi.ACCEPTED_PENDING,
            maintenanceDisposition = SendMaintenanceDispositionFfi.READY,
        )

    /** Pins one immutable encrypted-media identity independent of its optimistic message ID. */
    fun mediaReference() =
        MediaAttachmentReferenceFfi(
            locators =
                listOf(
                    MediaLocatorFfi(
                        kind = "blossom-v1",
                        value = "https://blossom.example/photo.jpg",
                    ),
                ),
            ciphertextSha256 = "a".repeat(64),
            plaintextSha256 = "b".repeat(64),
            nonceHex = "c".repeat(24),
            fileName = "photo.jpg",
            mediaType = "image/jpeg",
            version = EncryptedMediaVersionFfi.V1,
            sourceEpoch = 1uL,
            dim = null,
            thumbhash = null,
        )

    /** Supplies the legacy media hint used by existing native-boundary fixtures. */
    fun mediaImetaTag() = MessageTagFfi(listOf("imeta", "m image/jpeg"))

    /** Creates the authoritative media projection used to reconcile one optimistic send token. */
    fun projectedMediaMessage(
        recordedAt: ULong,
        reference: MediaAttachmentReferenceFfi,
    ) = TimelineMessageRecordFfi(
        agentItem = null,
        agentItemFirstEventMissing = false,
        clientToken = null,
        messageIdHex = CONFIRMED_MESSAGE_ID,
        sourceMessageIdHex = "d4".repeat(32),
        direction = "sent",
        groupIdHex = GROUP_ID,
        sender = ACCOUNT_ID,
        plaintext = "hello",
        contentTokens = emptyMarkdownDocument(),
        kind = 9uL,
        tags = listOf(mediaImetaTag()),
        timelineAt = recordedAt,
        receivedAt = recordedAt,
        replyToMessageIdHex = null,
        replyPreview = null,
        mediaJson = null,
        media = MessageAttachments.acceptedOutcomes(listOf(reference)),
        thread = null,
        poll = null,
        groupSystem = null,
        hasReports = false,
        edit = null,
        reactions = TimelineReactionSummaryFfi(byEmoji = emptyList(), userReactions = emptyList()),
        deleted = false,
        deletionSource = DeletionSourceFfi.UNKNOWN,
        deletedByMessageIdHex = null,
        invalidationStatus = null,
        sourceEpoch = null,
        retentionSeconds = null,
        retentionExpiresAt = null,
        sticker = null,
        importedFrom = null,
        recipientConfirmed = false,
        historyImportProvenance = null,
    )

    /** Provides authoritative self-membership for send-admission guards. */
    fun memberSnapshot() =
        GroupMemberSnapshot(
            listOf(
                AppGroupMemberRecordFfi(
                    memberIdHex = ACCOUNT_ID,
                    account = ACCOUNT_REF,
                    local = true,
                ),
            ),
        )

    /** Returns the native roster used to admit this account to media mutations. */
    fun authoritativeRoster() =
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
                ),
            epoch = 1uL,
            rosterRevision = 1uL,
            selfMembership = SelfMembershipFfi.MEMBER,
            memberCount = 1u,
            lifecycleState = GroupLifecycleStateFfi.STABLE,
        )

    /** Provides a stable group generation for accepted sends and canonical replacement. */
    fun group() =
        AppGroupRecordFfi(
            groupIdHex = GROUP_ID,
            protocolProfile = AppProtocolProfileFfi.LEGACY,
            endpoint = "wss://relay.example",
            profilePresent = true,
            name = "Retry group",
            description = "",
            admins = listOf(ACCOUNT_ID),
            relays = listOf("wss://relay.example"),
            nostrGroupIdHex = "04".repeat(32),
            avatarUrl = null,
            avatarDim = null,
            avatarThumbhash = null,
            imageHashHex = null,
            encryptedMedia = encryptedMediaComponent(),
            disappearingMessageSecs = 0uL,
            archived = false,
            pendingConfirmation = false,
            unrecoverable = false,
            selfMembership = SelfMembershipFfi.MEMBER,
            leaveRequestPending = false,
            leaveRequestedAtMs = null,
            leaveBlocked = false,
            disbanding = false,
            disbandRequest = null,
            disbanded = false,
            welcomerAccountIdHex = null,
            viaWelcomeMessageIdHex = null,
        )

    /** Matches the existing encrypted-media capability expected by the upload path. */
    fun encryptedMediaComponent() =
        AppGroupEncryptedMediaComponentFfi(
            componentId = 0x8008u,
            component = "marmot.group.encrypted-media.v1",
            required = true,
            version = EncryptedMediaVersionFfi.V1,
            mediaFormat = "encrypted-media-v1",
            allowedLocatorKinds = listOf("blossom-v1"),
            defaultBlobEndpoints =
                listOf(
                    AppBlobEndpointFfi(
                        locatorKind = "blossom-v1",
                        baseUrl = "https://blossom.example",
                    ),
                ),
        )

    /** Supplies the pre-send authoritative row for optimistic chat-list reconciliation. */
    fun chatListRow() =
        ChatListRowFfi(
            selfMembership = SelfMembershipFfi.MEMBER,
            unreadMentionCount = 0uL,
            unreadMention = false,
            groupIdHex = GROUP_ID,
            archived = false,
            pendingConfirmation = false,
            title = "Retry group",
            groupName = "Retry group",
            avatarUrl = null,
            avatar = null,
            lastMessage =
                ChatListMessagePreviewFfi(
                    retentionSeconds = null,
                    retentionExpiresAt = null,
                    messageIdHex = "d4".repeat(32),
                    sender = ACCOUNT_ID,
                    senderDisplayName = null,
                    plaintext = "before send",
                    contentTokens = emptyMarkdownDocument(),
                    kind = 9uL,
                    timelineAt = 10uL,
                    deleted = false,
                    deletionSource = DeletionSourceFfi.UNKNOWN,
                    attachmentKind = null,
                    attachmentCount = 0u,
                    groupSystem = null,
                    deliveryState = ChatListMessageDeliveryStateFfi.NOT_APPLICABLE,
                    sticker = null,
                ),
            unreadCount = 0uL,
            hasUnread = false,
            firstUnreadMessageIdHex = null,
            lastReadMessageIdHex = null,
            lastReadTimelineAt = null,
            conversationCreatedAt = 0uL,
            activitySortAt = 10uL,
            updatedAt = 10uL,
            leaveRequestPending = false,
            leaveRequestedAtMs = null,
            leaveBlocked = false,
            manuallyMarkedUnread = false,
            conversationKind = ChatConversationKindFfi.UNKNOWN,
            muted = false,
            mutedUntilMs = null,
            pinned = false,
            pinnedPosition = null,
            lifecycleState = GroupLifecycleStateFfi.STABLE,
            disbanding = false,
            disbandRequest = null,
        )

    /** Keeps media fixtures independent of asynchronous Markdown hydration. */
    fun emptyMarkdownDocument() =
        MarkdownDocumentFfi(
            truncated = false,
            blocks = emptyList(),
            blankLinesBefore = ByteArray(0),
        )

    class TestDraftPersistence : DraftPersistence {
        override fun read(): Map<String, String> = emptyMap()

        override fun write(
            key: String,
            value: String?,
        ) = Unit
    }

    const val ACCOUNT_REF = "alice"
    val ACCOUNT_ID = "a1".repeat(32)
    val GROUP_ID = "b2".repeat(32)
    val CONFIRMED_MESSAGE_ID = "c3".repeat(32)
    val POLL_MESSAGE_ID = "d1".repeat(32)
    const val VIDEO_MEDIA_TYPE = "video/mp4"
    val VIDEO_BYTES = byteArrayOf(0, 0, 0, 24, 102, 116, 121, 112, 105, 115, 111, 109)
    const val PHOTO_PICK = "slot-photo"
    val PHOTO_BYTES = byteArrayOf(1, 2, 3, 4)

    /** Decodes nothing and records the domain of every still decode and every retirement, in order. */
    class PosterDomainRecorder : MediaDecodeTransport {
        val decoded = CopyOnWriteArrayList<MediaTrustDomain>()
        val retired = CopyOnWriteArrayList<MediaTrustDomain>()

        /** Records the domain the decode declares and returns no pixels. */
        override fun decode(
            bytes: ByteArray,
            edge: Int,
            oriented: Boolean,
            operation: Int,
        ): android.graphics.Bitmap? {
            decoded += MediaTrustScope.current()
            return null
        }

        /** No inspection: the poster path only decodes. */
        override fun inspect(bytes: ByteArray): ImageInspection? = null

        /** Records [domain] in call order. */
        override fun retireDomain(domain: MediaTrustDomain) {
            retired += domain
        }
    }

    /** Allocates a test-only opaque native draft token without loading the device ABI. */
    fun mediaReplyRevisionStub(): MessageDraftRevisionFfi {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        return unsafeClass
            .getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, MessageDraftRevisionFfi::class.java)
            as MessageDraftRevisionFfi
    }

    /** Exercises the default production path: no injected uploader or publisher test seam. */
    @Suppress("LongMethod") // The native proxy and both cancellation/admission outcomes share one fixture.
    fun assertDraftlessMediaUsesTokenBoundNativeAdmission(
        mediaType: String,
        fileName: String,
        cancelBeforeUpload: Boolean = false,
        replyTarget: String? = null,
    ) = runTest {
        val calls = mutableListOf<String>()
        var uploadedRequest: MediaUploadRequestFfi? = null
        lateinit var controller: ConversationController
        val reference = mediaReference().copy(fileName = fileName, mediaType = mediaType)
        val marmot =
            mediaAdmissionBoundary(replyTarget, reference, calls) { request ->
                uploadedRequest = request
                if (replyTarget != null) {
                    controller.replyingTo =
                        controller.timeline
                            .single()
                            .record
                            .copy(messageIdHex = "newer-poll")
                }
            }
        val appState =
            mediaSendReconciliationAppState().also { state ->
                WhiteNoiseAppState::class.java
                    .getDeclaredField("marmotRuntime")
                    .apply { isAccessible = true }
                    .set(state, AppMarmotRuntime("test", marmot))
            }
        controller =
            ConversationController(
                appState = appState,
                initialGroup = group(),
                initialMemberSnapshot = memberSnapshot(),
                groupRosterReader = { _, _ -> authoritativeRoster() },
                mediaImetaTagsBuilder = { _, _, _ -> listOf(mediaImetaTag()) },
                markdownParser = { emptyMarkdownDocument() },
            )

        controller.retryMembers()
        assertEquals(true, controller.canSendMessages)
        val seeded =
            requireNotNull(
                controller.queueAttachments(
                    listOf(PendingAttachment(byteArrayOf(1, 2, 3, 4), mediaType, fileName)),
                    caption = null,
                    replyTarget = replyTarget,
                ),
            )
        val pending = controller.timeline.single().record
        assertEquals(replyTarget, MessageProjector.replyTargetMessageId(pending))

        if (cancelBeforeUpload) {
            assertTrue(controller.deleteMessage(pending, presentFailure = false))
            controller.uploadQueued(seeded)
            assertEquals(0, calls.count { it == "uploadMediaWithClientToken" })
            assertEquals(emptyList<TimelineMessage>(), controller.timeline)
            return@runTest
        }

        controller.uploadQueued(seeded)

        assertEquals(1, calls.count { it == "uploadMediaWithClientToken" })
        assertFalse(calls.contains("sendMediaAttachments"))
        assertEquals(replyTarget != null, calls.contains("sendMessageDraftWithClientToken"))
        assertEquals(replyTarget == null, uploadedRequest?.send)
        assertEquals(replyTarget, MessageProjector.replyTargetMessageId(controller.timeline.single().record))
        if (replyTarget != null) assertEquals("newer-poll", controller.replyingTo?.messageIdHex)
        assertEquals(mediaType, uploadedRequest?.attachments?.single()?.mediaType)
        assertEquals(MessageStatus.Pending, controller.timeline.single().status)
        assertFalse(controller.deleteMessage(pending, presentFailure = false))
    }

    /** Scripts native draft staging and token admission separately from the controller assertions. */
    fun mediaAdmissionBoundary(
        replyTarget: String?,
        reference: MediaAttachmentReferenceFfi,
        calls: MutableList<String>,
        onUpload: (MediaUploadRequestFfi) -> Unit,
    ): MarmotInterface {
        var stagedTarget: String? = null
        val draftRevision = mediaReplyRevisionStub()
        return Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, args ->
            val name = method.name.substringBefore('-')
            calls += name
            when (name) {
                "toString" -> "draftless-media-boundary"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                "localSendStatus" -> null
                "selectedMessageDraft" ->
                    if (replyTarget == null) null else SelectedMessageDraftFfi(draftRevision, null)
                "saveMessageDraftIfRevision" -> {
                    stagedTarget = args!![3] as String
                    SelectedMessageDraftFfi(draftRevision, null)
                }
                "sendMessageDraftWithClientToken" -> {
                    assertTrue(args!![1] === draftRevision)
                    assertEquals(replyTarget, stagedTarget)
                    LocalSendAcceptanceFfi(args[3] as String, CONFIRMED_MESSAGE_ID)
                }
                "uploadMediaWithClientToken" -> {
                    val request = args!![2] as MediaUploadRequestFfi
                    val token = args[3] as String
                    onUpload(request)
                    MediaUploadSubmissionFfi(
                        upload = MediaUploadResultFfi(listOf(MediaUploadAttachmentResultFfi(reference, 4uL)), null),
                        acceptance =
                            if (replyTarget == null) LocalSendAcceptanceFfi(token, CONFIRMED_MESSAGE_ID) else null,
                    )
                }
                else -> error("Unexpected Marmot call: $name")
            }
        } as MarmotInterface
    }

    /** Supplies authoritative send permission and a non-blocking Markdown fixture for the real voice sender. */
    fun voiceRetryController(state: WhiteNoiseAppState) =
        ConversationController(
            appState = state,
            initialGroup = group(),
            initialMemberSnapshot = memberSnapshot(),
            groupRosterReader = { _, _ -> authoritativeRoster() },
            mediaImetaTagsBuilder = { _, _, _ -> listOf(mediaImetaTag()) },
            markdownParser = { emptyMarkdownDocument() },
        )

    /** Reports the sender's hand-off only after the real review owner has settled it. */
    fun voiceRetryReview(
        scope: CoroutineScope,
        sender: ConversationMediaSender,
        handedOff: CompletableDeferred<Boolean>,
    ) = VoiceRecordingReview(
        scope = scope,
        ownerIsCurrent = { true },
        send = { file, duration, guard, complete ->
            sender.sendVoiceAttachment(file, duration, guard) { accepted ->
                complete(accepted)
                handedOff.complete(accepted)
            }
        },
    )

    /** A 20 MiB in-memory document; two of them overflow the 32 MiB retained heap. */
    fun inMemoryDocument(name: String): PendingAttachment {
        val bytes = ByteArray(IN_MEMORY_DOCUMENT_BYTES)
        return PendingAttachment(bytes, "application/pdf", name)
    }

    /** A controller whose in-memory and file uploads both record the names they send, completing [done] at two. */
    fun recordingUploadController(
        state: WhiteNoiseAppState,
        sent: MutableList<String>,
        done: CompletableDeferred<Unit>,
    ): ConversationController {
        val record = { names: List<String> ->
            sent += names
            if (sent.size >= 2) done.complete(Unit)
        }
        return ConversationController(
            appState = state,
            initialGroup = group(),
            initialMemberSnapshot = memberSnapshot(),
            groupRosterReader = { _, _ -> authoritativeRoster() },
            mediaUploader = { _, _, request ->
                record(request.attachments.map { it.fileName })
                uploadResult(mediaReference())
            },
            mediaFileUploader = { _, _, request, _ ->
                record(request.attachments.map { it.fileName })
                oneAttachmentUpload()
            },
            fileBatchCiphertextBytes = { FILE_BATCH_CIPHERTEXT_BYTES },
            mediaImetaTagsBuilder = { _, _, _ -> listOf(mediaImetaTag()) },
            mediaPublisher = { _, _, _, _ -> acceptedPendingSummary() },
            markdownParser = { emptyMarkdownDocument() },
        )
    }

    /** The composer's media sender with native limits supplied, so no MarmotKit library is loaded. */
    fun composerSender(
        state: WhiteNoiseAppState,
        controller: ConversationController,
    ) = ConversationMediaSender(state, controller, state.appContext, fileBackedLimits = ::senderLimits) {}

    /** Native limits for the composer's reader, without loading MarmotKit. */
    fun senderLimits() = FileBackedSendLimits(FILE_BACKED_ATTACHMENT_MAX_BYTES, FILE_BATCH_CIPHERTEXT_BYTES)

    /** Publishes a 4 KiB document whose provider declares 40 MiB, larger than the in-memory cap. */
    fun scriptedDocument(state: WhiteNoiseAppState): android.net.Uri {
        Robolectric.setupContentProvider(ScriptedPickProvider::class.java, SENDER_PICKS_AUTHORITY)
        val file =
            java.io.File(state.appContext.cacheDir, "sender-pick-${System.nanoTime()}.pdf").apply {
                writeBytes(ByteArray(SCRIPTED_DOCUMENT_BYTES) { 3 })
            }
        ScriptedPickProvider.picks["report.pdf"] = ScriptedPick(file, "application/pdf", SCRIPTED_DECLARED_BYTES)
        return android.net.Uri.parse("content://$SENDER_PICKS_AUTHORITY/report.pdf")
    }

    /**
     * A controller whose file uploads run [upload] with the cancel registration the native control would
     * receive. The in-memory uploader runs [inMemoryUpload], which by default must never be reached, and every
     * publish reports relay acceptance.
     */
    fun fileBackedController(
        state: WhiteNoiseAppState,
        publish: () -> Unit = {},
        publishSummary: () -> SendSummaryFfi = { requireNotNull(uploadResult(mediaReference()).sent) },
        inMemoryUpload: (MediaUploadRequestFfi) -> MediaUploadResultFfi = {
            error("the in-memory upload path must not run")
        },
        upload: suspend (MediaFileUploadRequestFfi, ((() -> Unit)?) -> Unit) -> MediaUploadResultFfi,
    ) = ConversationController(
        appState = state,
        initialGroup = group(),
        initialMemberSnapshot = memberSnapshot(),
        groupRosterReader = { _, _ -> authoritativeRoster() },
        mediaUploader = { _, _, request -> inMemoryUpload(request) },
        mediaFileUploader = { _, _, request, register -> upload(request, register) },
        fileBatchCiphertextBytes = { FILE_BATCH_CIPHERTEXT_BYTES },
        mediaImetaTagsBuilder = { _, _, _ -> listOf(mediaImetaTag()) },
        mediaPublisher = { _, _, _, _ ->
            publish()
            publishSummary()
        },
        markdownParser = { emptyMarkdownDocument() },
    )

    /** A video pick already staged to a private snapshot under the app's upload directory. */
    fun stagedVideo(state: WhiteNoiseAppState): PendingAttachment {
        val directory = uploadSourcesDirectory(state.appContext.cacheDir)
        val read =
            dev.ipf.whitenoise.android.ui.conversation.media.readStagedDocument(directory, STAGED_VIDEO_BYTES) {
                java.io.ByteArrayInputStream(ByteArray(STAGED_VIDEO_BYTES.toInt()))
            }
        val source = (read as dev.ipf.whitenoise.android.ui.conversation.media.StagedDocumentRead.Success).source
        return PendingAttachment(ByteArray(0), VIDEO_MEDIA_TYPE, "clip.mp4", "1280x720", sourceFile = source)
    }

    /** One accepted upload result per attachment of a two-item album. */
    fun twoAttachmentUpload() =
        MediaUploadResultFfi(
            attachments =
                listOf(
                    MediaUploadAttachmentResultFfi(mediaReference(), 4uL),
                    MediaUploadAttachmentResultFfi(videoReference(), 4uL),
                ),
            sent = null,
        )

    /** The accepted reference of the staged video. */
    fun videoReference() = mediaReference().copy(fileName = "clip.mp4", mediaType = VIDEO_MEDIA_TYPE)

    /** One accepted upload result for a single file-backed item. */
    fun oneAttachmentUpload() =
        MediaUploadResultFfi(
            attachments = listOf(MediaUploadAttachmentResultFfi(mediaReference().copy(fileName = "clip.mp4"), 4uL)),
            sent = null,
        )

    /** Waits for the off-Main deletion that follows a retained upload's release, running [drive] between checks. */
    fun awaitDeleted(
        file: java.io.File,
        drive: () -> Unit = {},
    ) {
        repeat(DELETE_POLL_ATTEMPTS) {
            drive()
            shadowOf(Looper.getMainLooper()).idle()
            if (!file.exists()) return
            Thread.sleep(DELETE_POLL_INTERVAL_MS)
        }
        throw AssertionError("the private snapshot was not deleted")
    }

    const val STAGED_VIDEO_BYTES = 2L * 1024L * 1024L
    const val IN_MEMORY_DOCUMENT_BYTES = 20 * 1024 * 1024
    const val SCRIPTED_DOCUMENT_BYTES = 4096
    const val SCRIPTED_DECLARED_BYTES = 40L * 1024L * 1024L
    const val SENDER_PICKS_AUTHORITY = "dev.ipf.whitenoise.test.senderpicks"
    const val ALBUM_VIDEO_BYTES = 33L * 1024L * 1024L
    const val ALBUM_TAG_AND_SLACK_BYTES = 116L
    const val DRAFT_PHOTO_BYTES = 200

    // A sparse video whose upload writes more than a 40 MiB document's.
    const val LARGER_VIDEO_BYTES = 48L * 1024L * 1024L

    // The free space every file-backed staging check leaves to the rest of the app.
    const val SEND_RESERVE_BYTES = 64L * 1024L * 1024L
    const val FILE_BATCH_CIPHERTEXT_BYTES = 900L * 1024L * 1024L
    const val DELETE_POLL_ATTEMPTS = 200
    const val DELETE_POLL_INTERVAL_MS = 10L

    /** The attachment names of the first two uploads, in order; later uploads are ignored. */
    class ChunkUploads {
        val first = CompletableDeferred<List<String>>()
        val second = CompletableDeferred<List<String>>()

        /** Completes [first], then [second], with one upload's attachment names. */
        fun record(names: List<String>) {
            if (!first.complete(names)) second.complete(names)
        }
    }

    /**
     * Waits until the collection's draft photo is uploading or sent, or its operation has finished (a skip would
     * also show a notice), and returns the photo's state, or null once the operation is gone.
     */
    suspend fun awaitPhotoQueuedOrSettled(state: WhiteNoiseAppState): CollectionItemState? {
        val reached = setOf(CollectionItemState.UPLOADING, CollectionItemState.PUBLISHED, CollectionItemState.SKIPPED)
        val operations =
            state.attachmentCollections.operations.first { all ->
                all.values.none { operation -> operation.items.any { it.id == "photo" && it.state !in reached } }
            }
        return operations.values
            .flatMap { it.items }
            .firstOrNull { it.id == "photo" }
            ?.state
    }
}
