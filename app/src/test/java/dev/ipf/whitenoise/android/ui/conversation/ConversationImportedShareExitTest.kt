package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.runtime.mutableStateOf
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.marmotkit.MessageDraftFfi
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.marmotkit.MessageDraftSummaryFfi
import dev.ipf.whitenoise.android.media.editor.EditorSessionStore
import dev.ipf.whitenoise.android.media.editor.EditorStringStore
import dev.ipf.whitenoise.android.media.editor.MessageDraftGateway
import dev.ipf.whitenoise.android.media.editor.MessageDraftRepository
import dev.ipf.whitenoise.android.media.editor.stagedPhotoAttachmentId
import dev.ipf.whitenoise.android.share.PrivateShareFiles
import dev.ipf.whitenoise.android.share.ShareStreamStaging
import dev.ipf.whitenoise.android.state.AttachmentCollectionOperation
import dev.ipf.whitenoise.android.state.CollectionChunk
import dev.ipf.whitenoise.android.state.CollectionItem
import dev.ipf.whitenoise.android.state.CollectionItemKind
import dev.ipf.whitenoise.android.state.CollectionStoredDraft
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.state.RetainedMediaUpload
import dev.ipf.whitenoise.android.state.StagedAttachmentSendClaim
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Covers pre-restore native slot deduplication and imported-share ownership across restore and Back exit. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConversationImportedShareExitTest {
    private var fileSeq = 0

    private val fixtureApps = mutableListOf<WhiteNoiseAppState>()

    /** Saved native slots whose cache copies survive process death do not duplicate when prepared before restore. */
    @Test
    fun prepareMissingAttachmentsBeforeRestoreDoesNotDuplicateSavedNativeSlots() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val context = ApplicationProvider.getApplicationContext<Context>()
            val survivingPhoto = createTempPhotoUri(context)
            try {
                val group = conversationTimelineTestGroup()
                val hashedId = stagedPhotoAttachmentId("account", group.groupIdHex, "initial-pick")
                val foreignId = "foreign-native-id"
                val attachments =
                    listOf(
                        nativeAttachment(hashedId, "photo-1.jpg", "image/jpeg"),
                        nativeAttachment(foreignId, "photo-2.jpg", "image/jpeg"),
                    )
                val gateway = ExitDraftGateway(MessageDraftFfi(group.groupIdHex, "", null, attachments, 1L, 1L))
                val app = appForExit(context, gateway, dispatcher)
                val owner = mediaDraftOwner(app, group, context)
                owner.updateInputs(
                    listOf(PendingMediaSlot(hashedId, survivingPhoto), PendingMediaSlot(foreignId, survivingPhoto)),
                    emptyList(),
                    "account",
                )

                owner.prepareMissingAttachments()
                app.awaitMutations()
                assertEquals(listOf(hashedId, foreignId), gateway.current?.mediaAttachments?.map { it.id })

                val restored = requireNotNull(owner.restorePersistedAttachments())
                owner.prepareMissingAttachments()
                app.awaitMutations()
                assertEquals(listOf(hashedId, foreignId), restored.mediaSlots.map { it.id })
                assertEquals(listOf(hashedId, foreignId), gateway.current?.mediaAttachments?.map { it.id })
            } finally {
                File(requireNotNull(survivingPhoto.path)).delete()
                closeFixtureJobs()
                Dispatchers.resetMain()
            }
        }

    /** Staging a restored video or non-editable slot with a foreign native ID recovers it without duplication. */
    @Test
    fun stageVisualDraftRecoversExistingForeignNativeVideoIdWithoutDuplication() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val group = conversationTimelineTestGroup()
            val foreignVideo = nativeAttachment("foreign-video-id", "clip.mp4", "video/mp4")
            val gateway = ExitDraftGateway(MessageDraftFfi(group.groupIdHex, "", null, listOf(foreignVideo), 1L, 1L))
            val repository = MessageDraftRepository(gateway, EditorSessionStore(ExitEmptyStrings), dispatcher)
            val slot = PendingMediaSlot("foreign-video-id", Uri.parse("content://native/clip.mp4"))
            val pending = PendingAttachment(byteArrayOf(9, 8, 7), "video/mp4", "clip.mp4")

            val prepared = requireNotNull(stageVisualDraft(repository, group.groupIdHex, "account", slot, pending))

            assertEquals("foreign-video-id", prepared.attachment.id)
            assertTrue(prepared.restoredFromNative)
            assertEquals(listOf("foreign-video-id"), gateway.current?.mediaAttachments?.map { it.id })
        }

    @Test
    fun releaseExitingImportedSharesRemovesNativeDraftCopiesAndPrivateShareLeases() =
        withShareExit("exit-share") { dispatcher, context, shareFiles ->
            val group = conversationTimelineTestGroup()
            val photoUri = stageShareFile(shareFiles, "shared.jpg", "image/jpeg", byteArrayOf(1, 2, 3))
            val docUri = stageShareFile(shareFiles, "shared.pdf", "application/pdf", byteArrayOf(4, 5, 6))
            shareFiles.leases.changeShelf("account-hex", group.groupIdHex, emptyList(), listOf(photoUri, docUri))

            val identity = ImportedShareIdentity("account", group.groupIdHex)
            val photoSlot = identity.mediaSlot(photoUri)
            val docId = requireNotNull(identity.documentAttachmentId(docUri))
            val attachments =
                listOf(
                    nativeAttachment(photoSlot.id, "shared.jpg", "image/jpeg"),
                    nativeAttachment(docId, "shared.pdf", "application/pdf"),
                    nativeAttachment("ordinary-photo", "keep.jpg", "image/jpeg"),
                )
            val gateway = ExitDraftGateway(MessageDraftFfi(group.groupIdHex, "", null, attachments, 1L, 1L))
            val app = appForExit(context, gateway, dispatcher)

            app.releaseExitingImportedShares(
                shareFiles,
                "account-hex",
                identity,
                RestoredConversationAttachments(listOf(photoSlot), listOf(docUri)),
            )
            app.awaitMutations()

            assertTrue(shareFiles.leases.loadShelf("account-hex", group.groupIdHex).isEmpty())
            assertEquals(listOf("ordinary-photo"), gateway.current?.mediaAttachments?.map { it.id })
        }

    /** Exiting a chat never deletes a native draft copy still owned by an active attachment collection. */
    @Test
    fun releaseExitingImportedSharesPreservesCollectionOwnedDraftAttachments() =
        withShareExit("exit-owned") { dispatcher, context, shareFiles ->
            val group = conversationTimelineTestGroup()
            val photoUri = stageShareFile(shareFiles, "shared.jpg", "image/jpeg", byteArrayOf(1, 2, 3))
            shareFiles.leases.changeShelf("account-hex", group.groupIdHex, emptyList(), listOf(photoUri))

            val identity = ImportedShareIdentity("account", group.groupIdHex)
            val photoSlot = identity.mediaSlot(photoUri)
            val attachment = nativeAttachment(photoSlot.id, "shared.jpg", "image/jpeg")
            val gateway = ExitDraftGateway(MessageDraftFfi(group.groupIdHex, "", null, listOf(attachment), 1L, 1L))
            val app = appForExit(context, gateway, dispatcher)
            startVisualCollection(app, group.groupIdHex, photoUri, photoSlot.id)

            app.releaseExitingImportedShares(
                shareFiles,
                "account-hex",
                identity,
                RestoredConversationAttachments(listOf(photoSlot), emptyList()),
            )
            app.awaitMutations()

            assertEquals(listOf(photoSlot.id), gateway.current?.mediaAttachments?.map { it.id })
        }

    /** Shelf restore reads current documentDraftIds published by native restore and rebinds matched native docs. */
    @Test
    fun importedShareShelfRestoreReadsCurrentDocumentDraftIdsAndRebindsNativeDocument() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val shareRoot = tempShareRoot(context, "current-doc-ids")
        try {
            val shareFiles = PrivateShareFiles(shareRoot, SHARE_AUTHORITY)
            val group = conversationTimelineTestGroup()
            val docUri = stageShareFile(shareFiles, "report.pdf", "application/pdf", byteArrayOf(4, 5, 6))
            val docId = stagedDocumentAttachmentId("account", group.groupIdHex, docUri.toString())
            val nativeDocUri = Uri.parse("content://native/report.pdf")
            val mediaState = mutableStateOf<List<PendingMediaSlot>>(emptyList())
            val docState = mutableStateOf<List<Uri>>(emptyList())
            val docIdsState = mutableStateOf<Map<String, String>>(emptyMap())
            val shelf = ImportedShareComposerShelf(mediaState, docState, docIdsState, "account", group.groupIdHex)

            docState.value = listOf(nativeDocUri)
            docIdsState.value = mapOf(nativeDocUri.toString() to docId)
            shelf.restore(ShareStreamStaging(emptyList(), listOf(docUri)), shareFiles)

            assertEquals(listOf(docUri), docState.value)
            assertTrue(docIdsState.value.isEmpty())
        } finally {
            shareRoot.deleteRecursively()
        }
    }

    /** Native-first restore preserves imported ownership so Back removes imported copies and keeps ordinary picks. */
    @Test
    fun nativeFirstImportedShareRestorePreservesOwnershipThroughExitAndKeepsOrdinaryPicks() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val context = ApplicationProvider.getApplicationContext<Context>()
            val shareRoot = tempShareRoot(context, "native-first-exit")
            try {
                val shareFiles = PrivateShareFiles(shareRoot, SHARE_AUTHORITY)
                val group = conversationTimelineTestGroup()
                val sharedPhoto = stageShareFile(shareFiles, "shared.jpg", "image/jpeg", byteArrayOf(1, 2, 3))
                val sharedDoc = stageShareFile(shareFiles, "shared.pdf", "application/pdf", byteArrayOf(4, 5, 6))
                val shared = listOf(sharedPhoto, sharedDoc)
                shareFiles.leases.changeShelf("account-hex", group.groupIdHex, emptyList(), shared)

                val identity = ImportedShareIdentity("account", group.groupIdHex)
                val sharedPhotoId = requireNotNull(identity.mediaSlotId(sharedPhoto))
                val sharedDocId = requireNotNull(identity.documentAttachmentId(sharedDoc))
                val ordinaryPhoto = PendingMediaSlot("ordinary-photo", Uri.parse("content://native/ordinary.jpg"))
                val ordinaryDocUri = Uri.parse("content://native/ordinary.pdf")
                val nativePhotoUri = Uri.parse("content://native/$sharedPhotoId")
                val nativeDocUri = Uri.parse("content://native/$sharedDocId")
                val gateway = ExitDraftGateway(nativeFirstMixedDraft(group.groupIdHex, sharedPhotoId, sharedDocId))
                val app = appForExit(context, gateway, dispatcher)
                val owner = mediaDraftOwner(app, group, context)
                val mediaState = mutableStateOf(listOf(PendingMediaSlot(sharedPhotoId, nativePhotoUri), ordinaryPhoto))
                val docState = mutableStateOf(listOf(nativeDocUri, ordinaryDocUri))
                val docIds = mapOf(nativeDocUri.toString() to sharedDocId, ordinaryDocUri.toString() to "ordinary-doc")
                val docIdsState = mutableStateOf(docIds)
                val shelf = ImportedShareComposerShelf(mediaState, docState, docIdsState, "account", group.groupIdHex)
                owner.updateInputs(mediaState.value, docState.value, "account", docIdsState.value)

                shelf.restore(ShareStreamStaging(listOf(sharedPhoto), listOf(sharedDoc)), shareFiles)
                assertEquals(listOf(PendingMediaSlot(sharedPhotoId, sharedPhoto), ordinaryPhoto), mediaState.value)
                assertEquals(listOf(sharedDoc, ordinaryDocUri), docState.value)

                shelf.exit(app, shareFiles, "account-hex", owner)
                app.awaitMutations()

                assertEquals(listOf(ordinaryPhoto), mediaState.value)
                assertEquals(listOf(ordinaryDocUri), docState.value)
                assertEquals(mapOf(ordinaryDocUri.toString() to "ordinary-doc"), docIdsState.value)
                assertTrue(shareFiles.leases.loadShelf("account-hex", group.groupIdHex).isEmpty())
                assertEquals(listOf("ordinary-photo", "ordinary-doc"), gateway.current?.mediaAttachments?.map { it.id })
            } finally {
                shareRoot.deleteRecursively()
                closeFixtureJobs()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun exitWhileSendOrCollectionAdmissionIsInFlightPreservesNativeDraftCopies() =
        withShareExit("exit-inflight-send") { dispatcher, context, shareFiles ->
            val group = conversationTimelineTestGroup()
            val photoUri = stageShareFile(shareFiles, "shared.jpg", "image/jpeg", byteArrayOf(1, 2, 3))
            val identity = ImportedShareIdentity("account", group.groupIdHex)
            val photoSlot = identity.mediaSlot(photoUri)
            val attachment = nativeAttachment(photoSlot.id, "shared.jpg", "image/jpeg")
            val gateway = ExitDraftGateway(MessageDraftFfi(group.groupIdHex, "", null, listOf(attachment), 1L, 1L))
            val app = appForExit(context, gateway, dispatcher)

            // Case 1: StagedAttachmentSendClaim is held (Send tapped, then immediate Back).
            app.releaseExitingImportedShares(
                shareFiles,
                "account-hex",
                identity,
                RestoredConversationAttachments(listOf(photoSlot), emptyList()),
                sendInFlight = true,
            )
            app.awaitMutations()
            assertEquals(listOf(photoSlot.id), gateway.current?.mediaAttachments?.map { it.id })

            // Case 2: Collection admission began before registry.start completed.
            val admission = app.attachmentCollections.admissions.begin("account", group.groupIdHex)
            try {
                app.releaseExitingImportedShares(
                    shareFiles,
                    "account-hex",
                    identity,
                    RestoredConversationAttachments(listOf(photoSlot), emptyList()),
                )
                app.awaitMutations()
                assertEquals(listOf(photoSlot.id), gateway.current?.mediaAttachments?.map { it.id })
            } finally {
                app.attachmentCollections.admissions.release(admission)
            }
        }

    /** Rebinding a native slot URI to its imported share mid-preparation keeps the existing edited attachment. */
    @Test
    fun uriRebindDuringInFlightPhotoPreparationPreservesExistingNativeAttachment() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val context = ApplicationProvider.getApplicationContext<Context>()
            val shareRoot = tempShareRoot(context, "rebind-mid-prep")
            val survivingPhoto = createTempPhotoUri(context)
            try {
                val shareFiles = PrivateShareFiles(shareRoot, SHARE_AUTHORITY)
                val group = conversationTimelineTestGroup()
                val sharedPhoto = stageShareFile(shareFiles, "shared.jpg", "image/jpeg", byteArrayOf(1, 2, 3))
                val identity = ImportedShareIdentity("account", group.groupIdHex)
                val photoId = requireNotNull(identity.mediaSlotId(sharedPhoto))
                val editedBytes = byteArrayOf(42, 43, 44)
                val edited = nativeAttachment(photoId, "edited.jpg", "image/jpeg").copy(plaintext = editedBytes)
                val gateway = ExitDraftGateway(MessageDraftFfi(group.groupIdHex, "", null, listOf(edited), 1L, 1L))
                val app = appForExit(context, gateway, dispatcher)
                val owner = mediaDraftOwner(app, group, context)
                val mediaState = mutableStateOf(listOf(PendingMediaSlot(photoId, survivingPhoto)))
                val docState = mutableStateOf<List<Uri>>(emptyList())
                val docIdsState = mutableStateOf<Map<String, String>>(emptyMap())
                val shelf = ImportedShareComposerShelf(mediaState, docState, docIdsState, "account", group.groupIdHex)
                owner.updateInputs(mediaState.value, emptyList(), "account")

                gateway.beforeRead = {
                    gateway.beforeRead = null
                    shelf.restore(ShareStreamStaging(listOf(sharedPhoto), emptyList()), shareFiles)
                    owner.updateInputs(mediaState.value, emptyList(), "account")
                }

                owner.prepareMissingAttachments()
                app.awaitMutations()

                assertEquals(listOf(PendingMediaSlot(photoId, sharedPhoto)), mediaState.value)
                val persisted = requireNotNull(gateway.current?.mediaAttachments?.single())
                assertEquals(photoId, persisted.id)
                assertTrue(persisted.plaintext.contentEquals(editedBytes))
            } finally {
                File(requireNotNull(survivingPhoto.path)).delete()
                shareRoot.deleteRecursively()
                closeFixtureJobs()
                Dispatchers.resetMain()
            }
        }

    /** Exiting while a failed media reply is being retried preserves the whole draft and its captured revision. */
    @Test
    fun exitDuringRetriedMediaReplyPreservesWholeNativeDraftWithoutHeldClaim() =
        withShareExit("exit-retry-reply") { dispatcher, context, shareFiles ->
            val group = conversationTimelineTestGroup()
            val photoUri = stageShareFile(shareFiles, "shared.jpg", "image/jpeg", byteArrayOf(1, 2, 3))
            val secondUri = stageShareFile(shareFiles, "extra.jpg", "image/jpeg", byteArrayOf(4, 5, 6))
            val identity = ImportedShareIdentity("account", group.groupIdHex)
            val photoSlot = identity.mediaSlot(photoUri)
            val secondSlot = identity.mediaSlot(secondUri)
            val attachments =
                listOf(
                    nativeAttachment(photoSlot.id, "shared.jpg", "image/jpeg"),
                    nativeAttachment(secondSlot.id, "extra.jpg", "image/jpeg"),
                )
            val draft = MessageDraftFfi(group.groupIdHex, "caption", "target", attachments, 1L, 1L)
            val gateway = ExitDraftGateway(draft)
            val app = appForExit(context, gateway, dispatcher)
            val owner = mediaDraftOwner(app, group, context)
            val mediaState = mutableStateOf(listOf(photoSlot, secondSlot))
            val docState = mutableStateOf<List<Uri>>(emptyList())
            val docIdsState = mutableStateOf<Map<String, String>>(emptyMap())
            val shelf = ImportedShareComposerShelf(mediaState, docState, docIdsState, "account", group.groupIdHex)
            val pending =
                PendingAttachment(
                    byteArrayOf(1, 2, 3),
                    "image/jpeg",
                    "shared.jpg",
                    nativeDraftAttachmentId = photoSlot.id,
                )
            val upload =
                RetainedMediaUpload(
                    listOf(pending),
                    caption = "caption",
                    replyTarget = "target",
                    replyRevision = draftRevision(),
                )
            app.retainedMediaUploads("account", group.groupIdHex).put("msg:reply", upload)
            app.activeUploadKeys("account", group.groupIdHex) += "msg:reply"

            // Bubble Retry does not reacquire attachmentSendClaim (sendInFlight = false).
            shelf.exit(app, shareFiles, "account-hex", owner, sendInFlight = false)
            app.awaitMutations()

            assertEquals(listOf(photoSlot.id, secondSlot.id), gateway.current?.mediaAttachments?.map { it.id })
        }

    /**
     * Exiting while a draftless voice or contact reply is active still removes unrelated imported share copies, because
     * draftless replies own no native draft revision (#4902).
     */
    @Test
    fun exitDuringDraftlessMediaReplyRemovesUnrelatedImportedShareCopies() =
        withShareExit("exit-draftless-reply") { dispatcher, context, shareFiles ->
            val group = conversationTimelineTestGroup()
            val photoUri = stageShareFile(shareFiles, "shared.jpg", "image/jpeg", byteArrayOf(1, 2, 3))
            val identity = ImportedShareIdentity("account", group.groupIdHex)
            val photoSlot = identity.mediaSlot(photoUri)
            val attachment = nativeAttachment(photoSlot.id, "shared.jpg", "image/jpeg")
            val gateway = ExitDraftGateway(MessageDraftFfi(group.groupIdHex, "", null, listOf(attachment), 1L, 1L))
            val app = appForExit(context, gateway, dispatcher)
            val owner = mediaDraftOwner(app, group, context)
            val mediaState = mutableStateOf(listOf(photoSlot))
            val docState = mutableStateOf<List<Uri>>(emptyList())
            val docIdsState = mutableStateOf<Map<String, String>>(emptyMap())
            val shelf = ImportedShareComposerShelf(mediaState, docState, docIdsState, "account", group.groupIdHex)
            val contact = PendingAttachment(byteArrayOf(7), "text/vcard", "ada.vcf")
            val draftlessReply = RetainedMediaUpload(listOf(contact), caption = "Ada", replyTarget = "target")
            app.retainedMediaUploads("account", group.groupIdHex).put("msg:contact-reply", draftlessReply)
            app.activeUploadKeys("account", group.groupIdHex) += "msg:contact-reply"

            shelf.exit(app, shareFiles, "account-hex", owner, sendInFlight = false)
            app.awaitMutations()

            assertTrue(shareFiles.leases.loadShelf("account-hex", group.groupIdHex).isEmpty())
            val remainingAttachments = gateway.current?.mediaAttachments.orEmpty()
            assertTrue(remainingAttachments.isEmpty())
        }

    /** Exiting while a send is held survives recomposition's updateInputs so in-flight staging never deletes it. */
    @Test
    fun exitWhileSendIsHeldDoesNotDeleteInFlightStagedPhoto() =
        withShareExit("exit-held-prep") { dispatcher, context, shareFiles ->
            val group = conversationTimelineTestGroup()
            val sharedPhoto = stageShareFile(shareFiles, "shared.jpg", "image/jpeg", byteArrayOf(1, 2, 3))
            val identity = ImportedShareIdentity("account", group.groupIdHex)
            val photoSlot = identity.mediaSlot(sharedPhoto)
            val attachment = nativeAttachment(photoSlot.id, "shared.jpg", "image/jpeg")
            val gateway = ExitDraftGateway(MessageDraftFfi(group.groupIdHex, "", null, listOf(attachment), 1L, 1L))
            val app = appForExit(context, gateway, dispatcher)
            val owner = mediaDraftOwner(app, group, context)
            val claim = StagedAttachmentSendClaim()
            val hold = requireNotNull(claim.tryClaim())
            val mediaState = mutableStateOf(listOf(photoSlot))
            val docState = mutableStateOf<List<Uri>>(emptyList())
            val docIdsState = mutableStateOf<Map<String, String>>(emptyMap())
            val shelf = ImportedShareComposerShelf(mediaState, docState, docIdsState, "account", group.groupIdHex)
            owner.updateInputs(mediaState.value, emptyList(), "account")
            gateway.beforeRead = {
                gateway.beforeRead = null
                shelf.exit(app, shareFiles, "account-hex", owner, sendInFlight = claim.isHeld)
                owner.updateInputs(mediaState.value, docState.value, "account", docIdsState.value)
            }
            try {
                owner.prepareMissingAttachments()
                app.awaitMutations()
                assertEquals(listOf(photoSlot.id), gateway.current?.mediaAttachments?.map { it.id })
            } finally {
                hold.release()
            }
        }

    /** Explicitly removing an unrelated photo while a media reply is uploading still removes it from the draft. */
    @Test
    fun explicitRemovalDuringActiveMediaReplyStillDeletesPreparedPhoto() =
        withShareExit("remove-during-reply") { dispatcher, context, _ ->
            val group = conversationTimelineTestGroup()
            val photoUri = createTempPhotoUri(context)
            try {
                val removedSlot = PendingMediaSlot("removed-slot", photoUri)
                val replyAttachment = nativeAttachment("reply-photo", "reply.jpg", "image/jpeg")
                val draft = MessageDraftFfi(group.groupIdHex, "caption", "target", listOf(replyAttachment), 1L, 1L)
                val gateway = ExitDraftGateway(draft)
                val app = appForExit(context, gateway, dispatcher)
                val owner = mediaDraftOwner(app, group, context)
                val pending =
                    PendingAttachment(
                        byteArrayOf(1),
                        "image/jpeg",
                        "reply.jpg",
                        nativeDraftAttachmentId = "reply-photo",
                    )
                val upload =
                    RetainedMediaUpload(
                        listOf(pending),
                        caption = "caption",
                        replyTarget = "target",
                        replyRevision = draftRevision(),
                    )
                app.retainedMediaUploads("account", group.groupIdHex).put("msg:reply", upload)
                app.activeUploadKeys("account", group.groupIdHex) += "msg:reply"
                owner.updateInputs(listOf(removedSlot), emptyList(), "account")

                gateway.beforeRead = {
                    gateway.beforeRead = null
                    owner.updateInputs(emptyList(), emptyList(), "account")
                }

                owner.prepareMissingAttachments()
                app.awaitMutations()

                assertEquals(listOf("reply-photo"), gateway.current?.mediaAttachments?.map { it.id })
            } finally {
                File(requireNotNull(photoUri.path)).delete()
            }
        }

    /** Shelf-first restore of a legacy reclassified image reuses its native document without creating a second copy. */
    @Test
    fun legacyShelfFirstMixedImageReusesExistingNativeDocumentWithoutDuplication() =
        withShareExit("legacy-shelf-first") { dispatcher, context, shareFiles ->
            val group = conversationTimelineTestGroup()
            val sharedPhoto = stageShareFile(shareFiles, "shared.jpg", "image/jpeg", byteArrayOf(1, 2, 3))
            val identity = ImportedShareIdentity("account", group.groupIdHex)
            val photoSlot = identity.mediaSlot(sharedPhoto)
            val docId = requireNotNull(identity.documentAttachmentId(sharedPhoto))
            val docAttachment = nativeAttachment(docId, "shared.jpg", "image/jpeg")
            val gateway = ExitDraftGateway(MessageDraftFfi(group.groupIdHex, "", null, listOf(docAttachment), 1L, 1L))
            val app = appForExit(context, gateway, dispatcher)
            val owner = mediaDraftOwner(app, group, context)
            owner.updateInputs(listOf(photoSlot), emptyList(), "account")

            owner.prepareMissingAttachments()
            app.awaitMutations()
            assertEquals(listOf(docId), gateway.current?.mediaAttachments?.map { it.id })

            val restored = requireNotNull(owner.restorePersistedAttachments())
            owner.prepareMissingAttachments()
            app.awaitMutations()
            assertEquals(listOf(photoSlot.id), restored.mediaSlots.map { it.id })
            assertTrue(restored.documentUris.isEmpty())
            assertEquals(listOf(docId), gateway.current?.mediaAttachments?.map { it.id })
        }

    private fun withShareExit(
        prefix: String,
        block: suspend TestScope.(kotlinx.coroutines.CoroutineDispatcher, Context, PrivateShareFiles) -> Unit,
    ) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val shareRoot = tempShareRoot(context, prefix)
        try {
            block(dispatcher, context, PrivateShareFiles(shareRoot, SHARE_AUTHORITY))
        } finally {
            shareRoot.deleteRecursively()
            closeFixtureJobs()
            Dispatchers.resetMain()
        }
    }

    private fun nativeFirstMixedDraft(
        groupIdHex: String,
        sharedPhotoId: String,
        sharedDocId: String,
    ): MessageDraftFfi =
        MessageDraftFfi(
            groupIdHex,
            "",
            null,
            listOf(
                nativeAttachment(sharedPhotoId, "shared.jpg", "image/jpeg"),
                nativeAttachment(sharedDocId, "shared.pdf", "application/pdf"),
                nativeAttachment("ordinary-photo", "ordinary.jpg", "image/jpeg"),
                nativeAttachment("ordinary-doc", "ordinary.pdf", "application/pdf"),
            ),
            1L,
            1L,
        )

    private fun TestScope.mediaDraftOwner(
        app: WhiteNoiseAppState,
        group: AppGroupRecordFfi,
        context: Context,
    ): ConversationMediaDraftState =
        ConversationMediaDraftState(
            app,
            ConversationController(appState = app, initialGroup = group),
            context,
            backgroundScope,
            PhotoEditorMessages("", "", "", ""),
        )

    private fun appForExit(
        context: Context,
        gateway: ExitDraftGateway,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
    ): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(ExitEmptyDrafts),
            accountIdHexResolver = { null },
            accounts = emptyList(),
            activeAccountRef = "account",
            messageDraftRepository = MessageDraftRepository(gateway, EditorSessionStore(ExitEmptyStrings), dispatcher),
        ).also(fixtureApps::add)

    private suspend fun WhiteNoiseAppState.awaitMutations() {
        requireNotNull(mutationsScope.coroutineContext[Job]).children.toList().joinAll()
    }

    private fun startVisualCollection(
        app: WhiteNoiseAppState,
        groupIdHex: String,
        uri: Uri,
        attachmentId: String,
    ) {
        val item =
            CollectionItem(
                "pick",
                uri.toString(),
                CollectionItemKind.MEDIA,
                storedDraft = CollectionStoredDraft(attachmentId, 3L, "image/jpeg"),
            )
        val operation =
            AttachmentCollectionOperation(
                "op",
                "account",
                groupIdHex,
                listOf(item),
                listOf(CollectionChunk("chunk", 0, listOf("pick"), true)),
                1L,
                1L,
            )
        assertTrue(
            app.attachmentCollections.start(
                operation,
                app.attachmentCollections.admissions.begin("account", groupIdHex),
            ) { true },
        )
    }

    private fun stageShareFile(
        shareFiles: PrivateShareFiles,
        name: String,
        mime: String,
        bytes: ByteArray,
    ): Uri {
        val (uri, file) = shareFiles.newFile()
        file.writeBytes(bytes)
        shareFiles.finish(uri, name, mime, bytes.size.toLong())
        return uri
    }

    private fun tempShareRoot(
        context: Context,
        prefix: String,
    ): File = File(context.cacheDir, "$prefix-${fileSeq++}").apply { mkdirs() }

    private fun nativeAttachment(
        id: String,
        name: String,
        mediaType: String,
    ) = MessageDraftAttachmentFfi(
        id = id,
        fileName = name,
        mediaType = mediaType,
        plaintext = byteArrayOf(1, 2, 3),
        dim = null,
        thumbhash = null,
        durationSeconds = null,
        waveformSamples = emptyList(),
    )

    private fun createTempPhotoUri(context: Context): Uri {
        val image = File(context.cacheDir, "surviving-photo-${fileSeq++}.png")
        val bitmap = Bitmap.createBitmap(160, 100, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.rgb(64, 128, 144))
        image.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        return Uri.fromFile(image)
    }

    private suspend fun closeFixtureJobs() {
        withContext(NonCancellable) {
            try {
                for (app in fixtureApps) {
                    app.mutationsScope.coroutineContext[Job]?.cancelAndJoin()
                }
            } finally {
                fixtureApps.clear()
            }
        }
    }

    private object ExitEmptyStrings : EditorStringStore {
        override fun readAll(): Map<String, String> = emptyMap()

        override fun replaceAll(values: Map<String, String>) = true

        override fun clear() = Unit
    }

    private object ExitEmptyDrafts : DraftPersistence {
        override fun read(): Map<String, String> = emptyMap()

        override fun write(
            key: String,
            value: String?,
        ) = Unit
    }

    /** Allocates an opaque draft revision token without invoking the native constructor. */
    private fun draftRevision(): MessageDraftRevisionFfi {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        return unsafeClass
            .getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, MessageDraftRevisionFfi::class.java)
            as MessageDraftRevisionFfi
    }

    private companion object {
        const val SHARE_AUTHORITY = "dev.ipf.whitenoise.test.private-share"
    }
}

private class ExitDraftGateway(
    var current: MessageDraftFfi?,
) : MessageDraftGateway {
    var beforeRead: (() -> Unit)? = null

    override fun read(
        accountRef: String,
        groupIdHex: String,
    ): MessageDraftFfi? {
        beforeRead?.invoke()
        return current?.takeIf { it.groupIdHex == groupIdHex }
    }

    override fun save(
        accountRef: String,
        groupIdHex: String,
        content: String,
        replyToMessageIdHex: String?,
        mediaAttachments: List<MessageDraftAttachmentFfi>,
    ): MessageDraftFfi =
        MessageDraftFfi(groupIdHex, content, replyToMessageIdHex, mediaAttachments, 1L, 1L)
            .also { current = it }

    override fun delete(
        accountRef: String,
        groupIdHex: String,
    ) {
        if (current?.groupIdHex == groupIdHex) current = null
    }

    override fun summaries(accountRef: String): List<MessageDraftSummaryFfi> = emptyList()
}
