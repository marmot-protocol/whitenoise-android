package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.marmotkit.MessageDraftFfi
import dev.ipf.marmotkit.MessageDraftSummaryFfi
import dev.ipf.whitenoise.android.media.editor.DraftPreparedPhoto
import dev.ipf.whitenoise.android.media.editor.EditorAttachmentSession
import dev.ipf.whitenoise.android.media.editor.EditorEncryptedPayloadStore
import dev.ipf.whitenoise.android.media.editor.EditorSessionPhase
import dev.ipf.whitenoise.android.media.editor.EditorSessionStore
import dev.ipf.whitenoise.android.media.editor.EditorSourceStageResult
import dev.ipf.whitenoise.android.media.editor.EditorSourceStore
import dev.ipf.whitenoise.android.media.editor.EditorStringStore
import dev.ipf.whitenoise.android.media.editor.MessageDraftGateway
import dev.ipf.whitenoise.android.media.editor.MessageDraftRepository
import dev.ipf.whitenoise.android.media.editor.PhotoEditRecipe
import dev.ipf.whitenoise.android.media.editor.editorDigest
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
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.captureDraftForSend
import dev.ipf.whitenoise.android.state.clearDraftAfterSuccessfulSend
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.ui.conversation.media.ComposerAttachmentShelf
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import dev.ipf.whitenoise.android.ui.conversation.media.composerVisualAttachmentWidth
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Exercises the real composer owner while a controlled native read returns a stale snapshot. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConversationDraftRestoreRemovalTest {
    private val fixtureApps = mutableListOf<WhiteNoiseAppState>()

    @get:Rule val composeRule = createComposeRule()

    /** Successful send cleanup retires restored native photos without discarding a newer picker occurrence. */
    @Test
    fun nativeSendCleanupRemovesRestoredPhotosButPreservesANewPickerSelection() {
        var finalShelf: List<PendingMediaSlot> = emptyList()
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            try {
                val context = ApplicationProvider.getApplicationContext<Context>()
                val group = conversationTimelineTestGroup()
                val photos = cleanupAttachments(group.groupIdHex)
                val gateway = RestoreGateway(MessageDraftFfi(group.groupIdHex, "caption", null, photos, 1L, 1L))
                val repository = MessageDraftRepository(gateway, EditorSessionStore(EmptyStrings), dispatcher)
                val app = appForRestore(context, repository)
                val controller = ConversationController(appState = app, initialGroup = group)
                val owner =
                    ConversationMediaDraftState(
                        app,
                        controller,
                        context,
                        backgroundScope,
                        PhotoEditorMessages("", "", "", ""),
                    )
                val savedSlots =
                    listOf(
                        savedNativeSlots(photos).first(),
                        PendingMediaSlot("saved-picker", Uri.parse("content://picker/saved")),
                    )
                owner.updateInputs(savedSlots, listOf(Uri.parse("content://picker/document")), "account")
                // Matches the screen: its preparation effect takes the owner mutex first.
                owner.prepareMissingAttachments()
                advanceUntilIdle()
                gateway.beforeReadReturns = { error("transient native read failure") }
                val restored = requireNotNull(owner.restorePersistedAttachments())
                assertEquals(2, restored.mediaSlots.size)
                val newerPick =
                    PendingMediaSlot(
                        "new-picker-occurrence",
                        newPhotoUri(context),
                    )
                val shareRevision = app.inboundShareRevision
                val pendingClear = requireNotNull(app.captureDraftForSend("account", group.groupIdHex))
                app.clearDraftAfterSuccessfulSend(pendingClear)
                advanceUntilIdle()
                assertNull(gateway.current)
                assertEquals(shareRevision, app.inboundShareRevision)

                // A picker change before SideEffect must reject publication without committing it.
                assertNull(owner.restorePersistedAttachments { false })
                assertEquals(2, owner.preparedAttachments().size)
                assertEquals(1, owner.preparedDocumentAttachments().size)
                owner.updateInputs(restored.mediaSlots + newerPick, restored.documentUris, "account")
                val reconciled = requireNotNull(owner.restorePersistedAttachments { true })

                assertEquals(listOf(newerPick), reconciled.mediaSlots)
                finalShelf = reconciled.mediaSlots
                assertTrue(owner.preparedAttachments().isEmpty())
                assertTrue(reconciled.documentUris.isEmpty())
                assertTrue(owner.preparedDocumentAttachments().isEmpty())
            } finally {
                closeFixtureJobs()
                Dispatchers.resetMain()
            }
        }
        captureReconciledShelf(finalShelf)
    }

    /** Native refresh must not shadow editable backing or relabel a freshly staged local source. */
    @Test
    fun cleanupProjectionKeepsFreshEditableAndPreparedSourcesLocallyOwned() {
        val group = conversationTimelineTestGroup()
        val editable =
            nativeAttachment(
                stagedPhotoAttachmentId("account", group.groupIdHex, "editable"),
                "edited.png",
                "image/png",
            )
        val fresh =
            nativeAttachment(stagedPhotoAttachmentId("account", group.groupIdHex, "fresh"), "fresh.png", "image/png")
        val restored = nativeAttachment("restored", "old.png", "image/png")
        val freshPrepared = DraftPreparedPhoto(fresh, "local-digest")
        val nativePhotos =
            nativePhotosNeedingRestoration(
                mapOf("editable" to editable, "fresh" to fresh, "restored" to restored),
                setOf("editable"),
                mapOf("fresh" to freshPrepared, "restored" to DraftPreparedPhoto(restored, "old-digest", true)),
            )
        assertEquals(setOf("restored"), nativePhotos.keys)
        assertTrue(!freshPrepared.restoredFromNative)

        val freshUri = Uri.parse("content://picker/fresh-document")
        val restoredUri = Uri.parse("content://picker/restored-document")
        val document = nativeAttachment("document", "document.pdf", "application/pdf")
        val nativeDocuments =
            nativeDocumentsNeedingRestoration(
                mapOf(freshUri.toString() to document, restoredUri.toString() to document),
                mapOf(freshUri to DraftPreparedPhoto(document, "fresh-digest")),
            )
        assertEquals(setOf(restoredUri), nativeDocuments.keys)
    }

    /** The real snapshot-state getter detects a picker update before SideEffect updates the owner. */
    @Test
    fun liveComposerInputsRejectLateRestorationAndRetryWithoutLosingBytes() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            try {
                val context = ApplicationProvider.getApplicationContext<Context>()
                val group = conversationTimelineTestGroup()
                val photo = nativeAttachment("saved-photo", "saved.jpg", "image/jpeg")
                val gateway = RestoreGateway(MessageDraftFfi(group.groupIdHex, "", null, listOf(photo), 1L, 1L))
                val repository = MessageDraftRepository(gateway, EditorSessionStore(EmptyStrings), dispatcher)
                val app = appForRestore(context, repository)
                val owner =
                    ConversationMediaDraftState(
                        app,
                        ConversationController(appState = app, initialGroup = group),
                        context,
                        backgroundScope,
                        PhotoEditorMessages("", "", "", ""),
                    )
                val visibleSlots = mutableStateOf(savedNativeSlots(listOf(photo)))
                val captured = visibleSlots.value
                val newerPick = PendingMediaSlot("new-pick", Uri.parse("content://picker/new"))
                owner.updateInputs(captured, emptyList(), "account")
                gateway.beforeReadReturns = { visibleSlots.value = captured + newerPick }

                assertNull(owner.restorePersistedAttachments { visibleSlots.value == captured })
                assertEquals(captured + newerPick, visibleSlots.value)
                assertTrue(owner.preparedAttachments().isEmpty())
                val latest = visibleSlots.value
                owner.updateInputs(latest, emptyList(), "account")
                val restored = requireNotNull(owner.restorePersistedAttachments { visibleSlots.value == latest })
                assertEquals(latest, restored.mediaSlots)
                assertEquals(setOf("saved-photo"), owner.preparedAttachments().keys)
            } finally {
                closeFixtureJobs()
                Dispatchers.resetMain()
            }
        }

    /** Covers native-id and saved picker-id photos plus a saved picker document. */
    private fun cleanupAttachments(groupIdHex: String): List<MessageDraftAttachmentFfi> =
        listOf(
            nativeAttachment("native-photo-1", "photo-1.jpg", "image/jpeg"),
            nativeAttachment(
                stagedPhotoAttachmentId("account", groupIdHex, "saved-picker"),
                "photo-2.jpg",
                "image/jpeg",
            ),
            nativeAttachment(
                stagedDocumentAttachmentId("account", groupIdHex, "content://picker/document"),
                "document.pdf",
                "application/pdf",
            ),
        )

    private fun nativeAttachment(
        id: String,
        name: String,
        mediaType: String,
    ): MessageDraftAttachmentFfi =
        MessageDraftAttachmentFfi(
            id,
            name,
            mediaType,
            byteArrayOf(1, 2, 3),
            null,
            null,
            null,
            emptyList(),
        )

    private fun newPhotoUri(context: Context): Uri {
        val image = File(context.cacheDir, "new-photo.png")
        val bitmap = Bitmap.createBitmap(160, 100, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.rgb(64, 128, 144))
        image.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        return Uri.fromFile(image)
    }

    /** The consumed album disappears while the new composition remains visible in both themes. */
    private fun captureReconciledShelf(slots: List<PendingMediaSlot>) {
        val accessible = mutableStateOf(false)
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = accessible.value) {
                CompositionLocalProvider(
                    LocalDensity provides Density(1f, if (accessible.value) 2f else 1f),
                    LocalLayoutDirection provides if (accessible.value) LayoutDirection.Rtl else LayoutDirection.Ltr,
                ) {
                    Surface(Modifier.width(360.dp)) {
                        ComposerAttachmentShelf(slots, emptyList(), emptyMap(), {}, {}, {})
                    }
                }
            }
        }
        val decodedPhotoWidth = composerVisualAttachmentWidth(160f / 100f)
        composeRule.waitUntil(5_000) {
            composeRule
                .onNodeWithTag("conversation.composer.attachment.0")
                .fetchSemanticsNode()
                .size.width == decodedPhotoWidth
        }
        composeRule
            .onNodeWithTag("conversation.composer.attachments")
            .captureRoboImage("src/test/snapshots/composer_after_native_cleanup_light.png")
        composeRule.runOnIdle { accessible.value = true }
        composeRule
            .onNodeWithTag("conversation.composer.attachments")
            .captureRoboImage("src/test/snapshots/composer_after_native_cleanup_dark_large_rtl.png")
    }

    /** Generic hydration and another chat's cleanup cannot restore attachments queued by this send. */
    @Test
    fun pendingMediaDoesNotReappearOnUnrelatedOrSupersededDraftChanges() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            try {
                val context = ApplicationProvider.getApplicationContext<Context>()
                val group = conversationTimelineTestGroup()
                val attachment =
                    nativeAttachment("native-photo", "photo.jpg", "image/jpeg")
                val gateway =
                    RestoreGateway(
                        MessageDraftFfi(group.groupIdHex, "caption", null, listOf(attachment), 1L, 1L),
                    )
                val app =
                    appForRestore(
                        context,
                        MessageDraftRepository(gateway, EditorSessionStore(EmptyStrings), dispatcher),
                    )
                val owner =
                    ConversationMediaDraftState(
                        app,
                        ConversationController(appState = app, initialGroup = group),
                        context,
                        backgroundScope,
                        PhotoEditorMessages("", "", "", ""),
                    )
                owner.updateInputs(
                    savedNativeSlots(requireNotNull(gateway.current).mediaAttachments),
                    emptyList(),
                    "account",
                )
                val restored = requireNotNull(owner.restorePersistedAttachments())
                val pendingClear = requireNotNull(app.captureDraftForSend("account", group.groupIdHex))
                val acceptedSlotIds = restored.mediaSlots.mapTo(mutableSetOf()) { it.id }
                owner.forgetAcceptedAttachments(acceptedSlotIds, emptySet())
                owner.updateInputs(emptyList(), emptyList(), "account")
                app.loadDraft("account", group.groupIdHex)
                val other = requireNotNull(app.captureDraftForSend("account", "bb".repeat(16)))
                app.clearDraftAfterSuccessfulSend(other)
                advanceUntilIdle()

                assertEquals(0L, app.nativeComposerCleanupRevision("account", group.groupIdHex))
                assertNull(owner.restorePersistedAttachments())
                assertTrue(owner.preparedAttachments().isEmpty())

                app.setDraft(
                    "account",
                    group.groupIdHex,
                    androidx.compose.ui.text.input
                        .TextFieldValue("next message"),
                )
                app.clearDraftAfterSuccessfulSend(pendingClear)
                advanceUntilIdle()
                assertEquals("next message", gateway.current?.content)
                assertEquals(0L, app.nativeComposerCleanupRevision("account", group.groupIdHex))
                assertNull(owner.restorePersistedAttachments())
            } finally {
                closeFixtureJobs()
                Dispatchers.resetMain()
            }
        }

    /** A failed authoritative read cannot erase restored bytes or newer picker input. */
    @Test
    fun failedNativeRefreshPreservesTheCurrentShelf() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            try {
                val context = ApplicationProvider.getApplicationContext<Context>()
                val group = conversationTimelineTestGroup()
                val attachment =
                    MessageDraftAttachmentFfi(
                        "native-photo",
                        "photo.jpg",
                        "image/jpeg",
                        byteArrayOf(1, 2),
                        null,
                        null,
                        null,
                        emptyList(),
                    )
                val gateway =
                    RestoreGateway(
                        MessageDraftFfi(group.groupIdHex, "caption", null, listOf(attachment), 1L, 1L),
                    )
                val app =
                    appForRestore(
                        context,
                        MessageDraftRepository(gateway, EditorSessionStore(EmptyStrings), dispatcher),
                    )
                val owner =
                    ConversationMediaDraftState(
                        app,
                        ConversationController(appState = app, initialGroup = group),
                        context,
                        backgroundScope,
                        PhotoEditorMessages("", "", "", ""),
                    )
                owner.updateInputs(
                    savedNativeSlots(requireNotNull(gateway.current).mediaAttachments),
                    emptyList(),
                    "account",
                )
                val restored = requireNotNull(owner.restorePersistedAttachments())
                val newerPick =
                    PendingMediaSlot(
                        "new-picker",
                        Uri.parse("content://picker/new"),
                    )
                owner.updateInputs(restored.mediaSlots + newerPick, emptyList(), "account")
                val pendingClear = requireNotNull(app.captureDraftForSend("account", group.groupIdHex))
                app.clearDraftAfterSuccessfulSend(pendingClear)
                advanceUntilIdle()
                gateway.readFailure = IllegalStateException("native read unavailable")

                assertNull(owner.restorePersistedAttachments())
                assertEquals(setOf("native-photo"), owner.preparedAttachments().keys)
            } finally {
                closeFixtureJobs()
                Dispatchers.resetMain()
            }
        }

    /** Late native bytes from the previous account never populate the newly selected account. */
    @Test
    fun accountChangeDuringReadDiscardsTheOldSnapshot() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            try {
                val context = ApplicationProvider.getApplicationContext<Context>()
                val group = conversationTimelineTestGroup()
                val attachment =
                    MessageDraftAttachmentFfi(
                        "native-photo",
                        "photo.jpg",
                        "image/jpeg",
                        byteArrayOf(1, 2),
                        null,
                        null,
                        null,
                        emptyList(),
                    )
                val gateway =
                    RestoreGateway(
                        MessageDraftFfi(group.groupIdHex, "caption", null, listOf(attachment), 1L, 1L),
                    )
                val app =
                    appForRestore(
                        context,
                        MessageDraftRepository(gateway, EditorSessionStore(EmptyStrings), dispatcher),
                    )
                val owner =
                    ConversationMediaDraftState(
                        app,
                        ConversationController(appState = app, initialGroup = group),
                        context,
                        backgroundScope,
                        PhotoEditorMessages("", "", "", ""),
                    )
                owner.updateInputs(
                    savedNativeSlots(requireNotNull(gateway.current).mediaAttachments),
                    emptyList(),
                    "account",
                )
                gateway.beforeReadReturns = { owner.updateInputs(emptyList(), emptyList(), "other-account") }

                assertNull(owner.restorePersistedAttachments())
                assertTrue(owner.preparedAttachments().isEmpty())
            } finally {
                closeFixtureJobs()
                Dispatchers.resetMain()
            }
        }

    /** Removing a saved URI during native restoration neither resurrects it nor retains its native bytes. */
    @Test
    fun removingSavedDocumentWhileDraftReadIsPendingRemovesNativeAttachment() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            try {
                val context = ApplicationProvider.getApplicationContext<Context>()
                val group = conversationTimelineTestGroup()
                val uri = Uri.parse("content://picker/document/saved")
                val attachment =
                    MessageDraftAttachmentFfi(
                        stagedDocumentAttachmentId("account", group.groupIdHex, uri.toString()),
                        "document.pdf",
                        "application/pdf",
                        byteArrayOf(1, 2, 3),
                        null,
                        null,
                        null,
                        emptyList(),
                    )
                val gateway = RestoreGateway(MessageDraftFfi(group.groupIdHex, "", null, listOf(attachment), 1L, 1L))
                val repository = MessageDraftRepository(gateway, EditorSessionStore(EmptyStrings), dispatcher)
                val app = appForRestore(context, repository)
                val controller = ConversationController(appState = app, initialGroup = group)
                val owner =
                    ConversationMediaDraftState(
                        app,
                        controller,
                        context,
                        backgroundScope,
                        PhotoEditorMessages("", "", "", ""),
                    )
                owner.updateInputs(emptyList(), listOf(uri), "account")
                gateway.beforeReadReturns = {
                    owner.releasePreparedDocument(uri)
                    owner.updateInputs(emptyList(), emptyList(), "account")
                }

                val restored = owner.restorePersistedAttachments()
                advanceUntilIdle()

                assertTrue(requireNotNull(restored).documentUris.isEmpty())
                assertTrue(owner.preparedDocumentAttachments().isEmpty())
                assertNull(gateway.current)
            } finally {
                closeFixtureJobs()
                Dispatchers.resetMain()
            }
        }

    /** A late bubble Retry clears an unchanged shelf, but never a new occurrence of the same document URI. */
    @Test
    fun delayedSendSettlementRejectsReplacedShelfIdentity() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            try {
                val context = ApplicationProvider.getApplicationContext<Context>()
                val group = conversationTimelineTestGroup()
                val gateway = RestoreGateway(null)
                val repository = MessageDraftRepository(gateway, EditorSessionStore(EmptyStrings), dispatcher)
                val app = appForRestore(context, repository)
                val controller = ConversationController(appState = app, initialGroup = group)
                val owner =
                    ConversationMediaDraftState(
                        app,
                        controller,
                        context,
                        backgroundScope,
                        PhotoEditorMessages("", "", "", ""),
                    )
                val uri = Uri.parse("content://picker/document/same-name")
                owner.updateInputs(emptyList(), listOf(uri), "account")
                val canSettle = owner.captureSendSettlement()
                assertTrue(canSettle())
                owner.updateInputs(emptyList(), emptyList(), "account")
                owner.updateInputs(emptyList(), listOf(uri), "account")
                assertFalse(canSettle())
                val replacement = owner.captureSendSettlement()
                owner.updateInputs(emptyList(), listOf(uri), "other-account")
                assertFalse(replacement())
            } finally {
                closeFixtureJobs()
                Dispatchers.resetMain()
            }
        }

    /** Saved native slots whose cache copies survive process death do not duplicate when prepared before restore. */
    @Test
    fun prepareMissingAttachmentsBeforeRestoreDoesNotDuplicateSavedNativeSlots() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val context = ApplicationProvider.getApplicationContext<Context>()
            val survivingPhoto = newPhotoUri(context)
            try {
                val group = conversationTimelineTestGroup()
                val hashedId = stagedPhotoAttachmentId("account", group.groupIdHex, "initial-pick")
                val foreignId = "foreign-native-id"
                val attachments =
                    listOf(
                        nativeAttachment(hashedId, "photo-1.jpg", "image/jpeg"),
                        nativeAttachment(foreignId, "photo-2.jpg", "image/jpeg"),
                    )
                val gateway = RestoreGateway(MessageDraftFfi(group.groupIdHex, "", null, attachments, 1L, 1L))
                val repository = MessageDraftRepository(gateway, EditorSessionStore(EmptyStrings), dispatcher)
                val app = appForRestore(context, repository)
                val owner =
                    ConversationMediaDraftState(
                        app,
                        ConversationController(appState = app, initialGroup = group),
                        context,
                        backgroundScope,
                        PhotoEditorMessages("", "", "", ""),
                    )
                owner.updateInputs(
                    listOf(PendingMediaSlot(hashedId, survivingPhoto), PendingMediaSlot(foreignId, survivingPhoto)),
                    emptyList(),
                    "account",
                )

                owner.prepareMissingAttachments()
                requireNotNull(app.mutationsScope.coroutineContext[Job]).children.toList().joinAll()
                assertEquals(listOf(hashedId, foreignId), gateway.current?.mediaAttachments?.map { it.id })

                val restored = requireNotNull(owner.restorePersistedAttachments())
                owner.prepareMissingAttachments()
                requireNotNull(app.mutationsScope.coroutineContext[Job]).children.toList().joinAll()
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
            val gateway = RestoreGateway(MessageDraftFfi(group.groupIdHex, "", null, listOf(foreignVideo), 1L, 1L))
            val repository = MessageDraftRepository(gateway, EditorSessionStore(EmptyStrings), dispatcher)
            val slot = PendingMediaSlot("foreign-video-id", Uri.parse("content://native/clip.mp4"))
            val pending = PendingAttachment(byteArrayOf(9, 8, 7), "video/mp4", "clip.mp4")

            val prepared = requireNotNull(stageVisualDraft(repository, group.groupIdHex, "account", slot, pending))

            assertEquals("foreign-video-id", prepared.attachment.id)
            assertTrue(prepared.restoredFromNative)
            assertEquals(listOf("foreign-video-id"), gateway.current?.mediaAttachments?.map { it.id })
        }

    /** Exiting a chat with imported shares removes both private-share leases and staged native draft copies. */
    @Test
    fun releaseExitingImportedSharesRemovesNativeDraftCopiesAndPrivateShareLeases() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val context = ApplicationProvider.getApplicationContext<Context>()
            val shareRoot = File(context.cacheDir, "exit-share-test-${System.nanoTime()}").apply { mkdirs() }
            try {
                val shareFiles = PrivateShareFiles(shareRoot, "dev.ipf.whitenoise.test.private-share")
                val group = conversationTimelineTestGroup()
                val (photoUri, photoFile) = shareFiles.newFile()
                photoFile.writeBytes(byteArrayOf(1, 2, 3))
                shareFiles.finish(photoUri, "shared.jpg", "image/jpeg", 3L)
                val (docUri, docFile) = shareFiles.newFile()
                docFile.writeBytes(byteArrayOf(4, 5, 6))
                shareFiles.finish(docUri, "shared.pdf", "application/pdf", 3L)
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
                val gateway = RestoreGateway(MessageDraftFfi(group.groupIdHex, "", null, attachments, 1L, 1L))
                val repository = MessageDraftRepository(gateway, EditorSessionStore(EmptyStrings), dispatcher)
                val app = appForRestore(context, repository)

                app.releaseExitingImportedShares(
                    shareFiles,
                    "account-hex",
                    identity,
                    RestoredConversationAttachments(listOf(photoSlot), listOf(docUri)),
                )
                requireNotNull(app.mutationsScope.coroutineContext[Job]).children.toList().joinAll()

                assertTrue(shareFiles.leases.loadShelf("account-hex", group.groupIdHex).isEmpty())
                assertEquals(listOf("ordinary-photo"), gateway.current?.mediaAttachments?.map { it.id })
            } finally {
                shareRoot.deleteRecursively()
                closeFixtureJobs()
                Dispatchers.resetMain()
            }
        }

    /** Exiting a chat never deletes a native draft copy still owned by an active attachment collection. */
    @Test
    fun releaseExitingImportedSharesPreservesCollectionOwnedDraftAttachments() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val context = ApplicationProvider.getApplicationContext<Context>()
            val shareRoot = File(context.cacheDir, "exit-owned-test-${System.nanoTime()}").apply { mkdirs() }
            try {
                val shareFiles = PrivateShareFiles(shareRoot, "dev.ipf.whitenoise.test.private-share")
                val group = conversationTimelineTestGroup()
                val (photoUri, photoFile) = shareFiles.newFile()
                photoFile.writeBytes(byteArrayOf(1, 2, 3))
                shareFiles.finish(photoUri, "shared.jpg", "image/jpeg", 3L)
                shareFiles.leases.changeShelf("account-hex", group.groupIdHex, emptyList(), listOf(photoUri))

                val identity = ImportedShareIdentity("account", group.groupIdHex)
                val photoSlot = identity.mediaSlot(photoUri)
                val gateway =
                    RestoreGateway(
                        MessageDraftFfi(
                            group.groupIdHex,
                            "",
                            null,
                            listOf(nativeAttachment(photoSlot.id, "shared.jpg", "image/jpeg")),
                            1L,
                            1L,
                        ),
                    )
                val repository = MessageDraftRepository(gateway, EditorSessionStore(EmptyStrings), dispatcher)
                val app = appForRestore(context, repository)
                val item =
                    CollectionItem(
                        "pick",
                        photoUri.toString(),
                        CollectionItemKind.VISUAL,
                        storedDraft = CollectionStoredDraft(photoSlot.id, 3L, "image/jpeg"),
                    )
                val operation =
                    AttachmentCollectionOperation(
                        "op",
                        "account",
                        group.groupIdHex,
                        listOf(item),
                        listOf(CollectionChunk("chunk", 0, listOf("pick"), true)),
                        1L,
                        1L,
                    )
                assertTrue(
                    app.attachmentCollections.start(
                        operation,
                        app.attachmentCollections.admissions.begin("account", group.groupIdHex),
                    ) { true },
                )

                app.releaseExitingImportedShares(
                    shareFiles,
                    "account-hex",
                    identity,
                    RestoredConversationAttachments(listOf(photoSlot), emptyList()),
                )
                requireNotNull(app.mutationsScope.coroutineContext[Job]).children.toList().joinAll()

                assertEquals(listOf(photoSlot.id), gateway.current?.mediaAttachments?.map { it.id })
            } finally {
                shareRoot.deleteRecursively()
                closeFixtureJobs()
                Dispatchers.resetMain()
            }
        }

    /** Delayed shelf restore reads live documentDraftIds published by native restore instead of stale initial state. */
    @Test
    fun delayedImportedShareShelfRestoreReadsLiveDocumentDraftIdsPublishedByNativeRestore() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val context = ApplicationProvider.getApplicationContext<Context>()
            val shareRoot = File(context.cacheDir, "delayed-doc-test-${System.nanoTime()}").apply { mkdirs() }
            try {
                val shareFiles = PrivateShareFiles(shareRoot, "dev.ipf.whitenoise.test.private-share")
                val group = conversationTimelineTestGroup()
                val (docUri, docFile) = shareFiles.newFile()
                docFile.writeBytes(byteArrayOf(4, 5, 6))
                shareFiles.finish(docUri, "report.pdf", "application/pdf", 3L)

                val docId = stagedDocumentAttachmentId("account", group.groupIdHex, docUri.toString())
                val nativeDocUri = Uri.parse("content://native/report.pdf")
                val gateway =
                    RestoreGateway(
                        MessageDraftFfi(
                            group.groupIdHex,
                            "",
                            null,
                            listOf(nativeAttachment(docId, "report.pdf", "application/pdf")),
                            1L,
                            1L,
                        ),
                    )
                val repository = MessageDraftRepository(gateway, EditorSessionStore(EmptyStrings), dispatcher)
                val app = appForRestore(context, repository)
                val mediaState = mutableStateOf<List<PendingMediaSlot>>(emptyList())
                val docState = mutableStateOf<List<Uri>>(emptyList())
                val docIdsState = mutableStateOf<Map<String, String>>(emptyMap())
                val shelf = ImportedShareComposerShelf(mediaState, docState, docIdsState, "account", group.groupIdHex)

                // Simulate native restore completing after shelf creation while disk I/O was in flight.
                docState.value = listOf(nativeDocUri)
                docIdsState.value = mapOf(nativeDocUri.toString() to docId)

                shelf.restore(app, ShareStreamStaging(emptyList(), listOf(docUri)), shareFiles)

                assertEquals(listOf(nativeDocUri), docState.value)
            } finally {
                shareRoot.deleteRecursively()
                closeFixtureJobs()
                Dispatchers.resetMain()
            }
        }

    /** Pre-upgrade random-UUID imported photos reconcile in shelf-first order while preserving edited native bytes. */
    @Test
    fun preUpgradeImportedShareDraftReconcilesInShelfFirstOrderPreservingEditedBytes() =
        runTest {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val shareRoot = File(context.cacheDir, "legacy-shelf-first-${System.nanoTime()}").apply { mkdirs() }
            try {
                val group = conversationTimelineTestGroup()
                val shareFiles = PrivateShareFiles(shareRoot, "dev.ipf.whitenoise.test.private-share")
                val originalBytes = byteArrayOf(10, 20, 30, 40)
                val editedBytes = byteArrayOf(99, 88, 77)
                val (sharedUri, sharedFile) = shareFiles.newFile()
                sharedFile.writeBytes(originalBytes)
                shareFiles.finish(sharedUri, "shared.jpg", "image/jpeg", originalBytes.size.toLong())

                val legacyId = stagedPhotoAttachmentId("account", group.groupIdHex, "old-random-uuid")
                val editedAttachment =
                    MessageDraftAttachmentFfi(
                        legacyId,
                        "shared-edited.jpg",
                        "image/jpeg",
                        editedBytes,
                        "100x80",
                        null,
                        null,
                        emptyList(),
                    )
                val sources = EditorSourceStore(InMemoryEditorPayloads(), InMemoryEditorStrings())
                val lease = (sources.stageBytes(originalBytes) as EditorSourceStageResult.Success).lease
                val sessions = EditorSessionStore(InMemoryEditorStrings())
                assertTrue(
                    sessions.savePending(
                        EditorAttachmentSession(
                            "account",
                            group.groupIdHex,
                            legacyId,
                            editedAttachment.editorDigest(),
                            lease.id,
                            "standard",
                            PhotoEditRecipe(quarterTurnsClockwise = 1),
                            EditorSessionPhase.Pending,
                            1L,
                        ),
                    ),
                )
                val promoted = sessions.promote("account", group.groupIdHex, legacyId, editedAttachment.editorDigest())
                assertTrue(promoted != null)

                val legacyIds =
                    resolveLegacyImportedMediaIds(
                        "account",
                        group.groupIdHex,
                        listOf(sharedUri),
                        listOf(editedAttachment),
                        LegacyImportedMediaLookup(shareFiles, sessions, sources),
                    )
                val identity = ImportedShareIdentity("account", group.groupIdHex, legacyMediaIds = legacyIds)
                val shelfFirst =
                    restoreImportedComposerAttachments(
                        emptyList(),
                        emptyList(),
                        ShareStreamStaging(listOf(sharedUri), emptyList()),
                        shareFiles::owns,
                        identity,
                    )
                val reconciliation =
                    reconcilePersistedDraftAttachments(
                        "account",
                        group.groupIdHex,
                        shelfFirst.mediaSlots.map(PendingMediaSlot::id),
                        emptyMap(),
                        listOf(editedAttachment),
                    )

                assertEquals(listOf(legacyId), shelfFirst.mediaSlots.map(PendingMediaSlot::id))
                assertTrue(reconciliation.unmatched.isEmpty())
                assertTrue(
                    reconciliation.mediaBySlotId[legacyId]
                        ?.plaintext
                        ?.contentEquals(editedBytes) == true,
                )
            } finally {
                shareRoot.deleteRecursively()
            }
        }

    /** Pre-upgrade random-UUID imported photos reconcile in native-first order while preserving edited native bytes. */
    @Test
    fun preUpgradeImportedShareDraftReconcilesInNativeFirstOrderPreservingEditedBytes() =
        runTest {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val shareRoot = File(context.cacheDir, "legacy-native-first-${System.nanoTime()}").apply { mkdirs() }
            try {
                val group = conversationTimelineTestGroup()
                val shareFiles = PrivateShareFiles(shareRoot, "dev.ipf.whitenoise.test.private-share")
                val originalBytes = byteArrayOf(11, 22, 33, 44)
                val editedBytes = byteArrayOf(77, 66, 55)
                val (sharedUri, sharedFile) = shareFiles.newFile()
                sharedFile.writeBytes(originalBytes)
                shareFiles.finish(sharedUri, "shared.jpg", "image/jpeg", originalBytes.size.toLong())

                val legacyId = stagedPhotoAttachmentId("account", group.groupIdHex, "old-random-uuid")
                val editedAttachment =
                    MessageDraftAttachmentFfi(
                        legacyId,
                        "shared-edited.jpg",
                        "image/jpeg",
                        editedBytes,
                        "100x80",
                        null,
                        null,
                        emptyList(),
                    )
                val sources = EditorSourceStore(InMemoryEditorPayloads(), InMemoryEditorStrings())
                val lease = (sources.stageBytes(originalBytes) as EditorSourceStageResult.Success).lease
                val sessions = EditorSessionStore(InMemoryEditorStrings())
                assertTrue(
                    sessions.savePending(
                        EditorAttachmentSession(
                            "account",
                            group.groupIdHex,
                            legacyId,
                            editedAttachment.editorDigest(),
                            lease.id,
                            "standard",
                            PhotoEditRecipe(quarterTurnsClockwise = 1),
                            EditorSessionPhase.Pending,
                            1L,
                        ),
                    ),
                )
                val promoted = sessions.promote("account", group.groupIdHex, legacyId, editedAttachment.editorDigest())
                assertTrue(promoted != null)

                val legacyIds =
                    resolveLegacyImportedMediaIds(
                        "account",
                        group.groupIdHex,
                        listOf(sharedUri),
                        listOf(editedAttachment),
                        LegacyImportedMediaLookup(shareFiles, sessions, sources),
                    )
                val identity = ImportedShareIdentity("account", group.groupIdHex, legacyMediaIds = legacyIds)
                val nativeSlot = PendingMediaSlot(legacyId, Uri.parse("content://native/$legacyId"))
                val nativeFirst =
                    restoreImportedComposerAttachments(
                        listOf(nativeSlot),
                        emptyList(),
                        ShareStreamStaging(listOf(sharedUri), emptyList()),
                        shareFiles::owns,
                        identity,
                    )

                assertEquals(listOf(nativeSlot), nativeFirst.mediaSlots)
            } finally {
                shareRoot.deleteRecursively()
            }
        }

    /** Stops IO continuations owned by these fixtures before the process-wide Main dispatcher is reset. */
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

    /** Records the app-scoped jobs created by each isolated native-draft fixture for deterministic teardown. */
    private fun appForRestore(
        context: Context,
        repository: MessageDraftRepository,
    ): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(EmptyDrafts),
            accountIdHexResolver = { null },
            accounts = emptyList(),
            activeAccountRef = "account",
            messageDraftRepository = repository,
        ).also(fixtureApps::add)

    /** Native-id slots model an already restored saveable shelf without relying on FileProvider shadows. */
    private fun savedNativeSlots(attachments: List<MessageDraftAttachmentFfi>): List<PendingMediaSlot> =
        attachments.map { PendingMediaSlot(it.id, Uri.parse("content://native.saved/${it.id}")) }

    /** Keeps editor bookkeeping isolated from the Android key store. */
    private object EmptyStrings : EditorStringStore {
        override fun readAll(): Map<String, String> = emptyMap()

        override fun replaceAll(values: Map<String, String>) = true

        override fun clear() = Unit
    }

    /** Keeps unrelated text draft storage entirely in memory. */
    private object EmptyDrafts : DraftPersistence {
        override fun read(): Map<String, String> = emptyMap()

        override fun write(
            key: String,
            value: String?,
        ) = Unit
    }
}

/** Returns the captured native snapshot after a shelf action, then accepts exact draft cleanup. */
private class RestoreGateway(
    var current: MessageDraftFfi?,
) : MessageDraftGateway {
    var beforeReadReturns: (() -> Unit)? = null
    var readFailure: RuntimeException? = null

    /** Delivers one controlled stale read without replaying the removal callback during cleanup. */
    override fun read(
        accountRef: String,
        groupIdHex: String,
    ): MessageDraftFfi? {
        readFailure?.let { throw it }
        val snapshot = current?.takeIf { it.groupIdHex == groupIdHex }
        val action = beforeReadReturns
        beforeReadReturns = null
        action?.invoke()
        return snapshot
    }

    /** Preserves other native draft fields when only one attachment is removed. */
    override fun save(
        accountRef: String,
        groupIdHex: String,
        content: String,
        replyToMessageIdHex: String?,
        mediaAttachments: List<MessageDraftAttachmentFfi>,
    ): MessageDraftFfi =
        MessageDraftFfi(groupIdHex, content, replyToMessageIdHex, mediaAttachments, 1L, 1L)
            .also { current = it }

    /** Removes the empty native draft after its last attachment is explicitly discarded. */
    override fun delete(
        accountRef: String,
        groupIdHex: String,
    ) {
        if (current?.groupIdHex == groupIdHex) current = null
    }

    /** No chat-list background work is part of this restoration fixture. */
    override fun summaries(accountRef: String): List<MessageDraftSummaryFfi> = emptyList()
}

private class InMemoryEditorPayloads : EditorEncryptedPayloadStore {
    private val values = linkedMapOf<String, ByteArray>()

    override fun prepare() = Unit

    override fun contains(key: String): Boolean = key in values

    override fun get(key: String): ByteArray? = values[key]?.copyOf()

    override fun put(
        key: String,
        bytes: ByteArray,
    ): Boolean {
        values[key] = bytes.copyOf()
        return true
    }

    override fun remove(key: String) {
        values.remove(key)
    }

    override fun clear() = values.clear()
}

private class InMemoryEditorStrings : EditorStringStore {
    private var values = linkedMapOf<String, String>()

    override fun readAll(): Map<String, String> = values.toMap()

    override fun replaceAll(values: Map<String, String>): Boolean {
        this.values = LinkedHashMap(values)
        return true
    }

    override fun clear() = values.clear()
}
