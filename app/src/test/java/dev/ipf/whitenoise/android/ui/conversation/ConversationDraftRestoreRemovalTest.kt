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
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.editor.DraftPreparedPhoto
import dev.ipf.whitenoise.android.media.editor.EditorSessionStore
import dev.ipf.whitenoise.android.media.editor.MessageDraftRepository
import dev.ipf.whitenoise.android.media.editor.stagedPhotoAttachmentId
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationNoticeDestination
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.captureDraftForSend
import dev.ipf.whitenoise.android.state.clearDraftAfterSuccessfulSend
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.ui.conversation.media.ComposerAttachmentShelf
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import dev.ipf.whitenoise.android.ui.conversation.media.StagedUploadSource
import dev.ipf.whitenoise.android.ui.conversation.media.composerVisualAttachmentWidth
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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
                val gateway =
                    DraftRestoreRemovalGateway(MessageDraftFfi(group.groupIdHex, "caption", null, photos, 1L, 1L))
                val repository =
                    MessageDraftRepository(gateway, EditorSessionStore(EmptyRestoreEditorStrings), dispatcher)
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
                val newerPick = PendingMediaSlot("new-picker-occurrence", newPhotoUri(context))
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
                val gateway =
                    DraftRestoreRemovalGateway(MessageDraftFfi(group.groupIdHex, "", null, listOf(photo), 1L, 1L))
                val repository =
                    MessageDraftRepository(gateway, EditorSessionStore(EmptyRestoreEditorStrings), dispatcher)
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
                    DraftRestoreRemovalGateway(
                        MessageDraftFfi(group.groupIdHex, "caption", null, listOf(attachment), 1L, 1L),
                    )
                val app =
                    appForRestore(
                        context,
                        MessageDraftRepository(gateway, EditorSessionStore(EmptyRestoreEditorStrings), dispatcher),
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
                    DraftRestoreRemovalGateway(
                        MessageDraftFfi(group.groupIdHex, "caption", null, listOf(attachment), 1L, 1L),
                    )
                val app =
                    appForRestore(
                        context,
                        MessageDraftRepository(gateway, EditorSessionStore(EmptyRestoreEditorStrings), dispatcher),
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
                    DraftRestoreRemovalGateway(
                        MessageDraftFfi(group.groupIdHex, "caption", null, listOf(attachment), 1L, 1L),
                    )
                val app =
                    appForRestore(
                        context,
                        MessageDraftRepository(gateway, EditorSessionStore(EmptyRestoreEditorStrings), dispatcher),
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
                val gateway =
                    DraftRestoreRemovalGateway(MessageDraftFfi(group.groupIdHex, "", null, listOf(attachment), 1L, 1L))
                val repository =
                    MessageDraftRepository(gateway, EditorSessionStore(EmptyRestoreEditorStrings), dispatcher)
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

    @Test
    fun removingPreparedPhotoFencesAReplacementComposersRead() = verifyVisualRemoval("image/jpeg", prepared = true)

    @Test
    fun failedRemovalOfAnUnpreparedSavedVideoReconcilesAndReportsFailure() =
        verifyVisualRemoval("video/mp4", prepared = false, writeFailure = IllegalStateException("native write failed"))

    @Suppress("LongMethod") // Keeps the restore, explicit removal, queued write and retry in execution order.
    private fun verifyVisualRemoval(
        mediaType: String,
        prepared: Boolean,
        writeFailure: RuntimeException? = null,
    ) = runTest {
        val readStarted = CountDownLatch(1)
        val finishRead = CountDownLatch(1)
        val writeStarted = CountDownLatch(1)
        val finishWrite = CountDownLatch(1)
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val group = conversationTimelineTestGroup()
            val groupId = group.groupIdHex
            val slot = PendingMediaSlot("saved-picker", Uri.parse("content://picker/saved"))
            val nativeId = stagedPhotoAttachmentId("account", groupId, slot.id)
            val attachment = nativeAttachment(nativeId, "saved.${mediaType.substringAfter('/')}", mediaType)
            val unrelated = nativeAttachment("other-photo", "other.jpg", "image/jpeg")
            val otherSlot = savedNativeSlots(listOf(unrelated)).single()
            val saved = listOf(attachment, unrelated)
            val gateway = DraftRestoreRemovalGateway(MessageDraftFfi(groupId, "caption", null, saved, 1L, 1L))
            val repository = MessageDraftRepository(gateway, EditorSessionStore(EmptyRestoreEditorStrings))
            val app = appForRestore(context, repository)
            val controller = ConversationController(appState = app, initialGroup = group)
            val messages = PhotoEditorMessages("", "", "", "")
            val owner = ConversationMediaDraftState(app, controller, context, backgroundScope, messages)
            val replacement = ConversationMediaDraftState(app, controller, context, backgroundScope, messages)
            owner.updateInputs(listOf(slot, otherSlot), emptyList(), "account")
            if (prepared) {
                assertEquals(listOf(slot, otherSlot), owner.restorePersistedAttachments()?.mediaSlots)
                owner.updateInputs(listOf(otherSlot), emptyList(), "account")
            }
            assertEquals(attachment.takeIf { prepared }, owner.preparedPhotos[slot.id]?.attachment)
            val newerPick = slot.copy(id = "new-occurrence")
            replacement.updateInputs(listOf(slot, newerPick, otherSlot), emptyList(), "account")
            gateway.writeFailure = writeFailure
            gateway.beforeSave = {
                writeStarted.countDown()
                check(finishWrite.await(10, TimeUnit.SECONDS)) { "fixture draft write was never released" }
            }
            val beforeRemoval = app.nativeComposerCleanupRevision("account", groupId)
            gateway.beforeReadReturns = {
                readStarted.countDown()
                check(finishRead.await(10, TimeUnit.SECONDS)) { "fixture native read was never released" }
            }
            val staleRead = async { replacement.restorePersistedAttachments() }
            withContext(Dispatchers.IO) {
                assertTrue("native read did not start", readStarted.await(5, TimeUnit.SECONDS))
            }
            owner.releasePreparedPhoto(slot)
            assertEquals(
                visualDraftAttachmentIds("account", groupId, slot),
                app.draftAttachmentRemovalTombstones.attachmentIds("account", groupId),
            )
            assertTrue(app.draftAttachmentRemovalTombstones.attachmentIds("other-account", groupId).isEmpty())
            assertTrue(app.draftAttachmentRemovalTombstones.attachmentIds("account", "other-group").isEmpty())
            finishRead.countDown()

            assertNull(staleRead.await())
            withContext(Dispatchers.IO) {
                assertTrue("draft write did not start", writeStarted.await(5, TimeUnit.SECONDS))
            }
            val pendingRevision = app.nativeComposerCleanupRevision("account", groupId)
            assertTrue(pendingRevision > beforeRemoval)
            assertEquals(saved, gateway.current?.mediaAttachments)
            val pending = requireNotNull(replacement.restorePersistedAttachments())
            assertEquals(listOf(newerPick, otherSlot), pending.mediaSlots)
            replacement.updateInputs(pending.mediaSlots, emptyList(), "account")
            assertEquals(saved, gateway.current?.mediaAttachments)

            finishWrite.countDown()
            requireNotNull(app.mutationsScope.coroutineContext[Job]).children.toList().joinAll()

            assertTrue(app.draftAttachmentRemovalTombstones.attachmentIds("account", groupId).isEmpty())
            assertTrue(app.nativeComposerCleanupRevision("account", groupId) > pendingRevision)
            val reconciled = requireNotNull(replacement.restorePersistedAttachments())
            assertEquals("caption", gateway.current?.content)
            if (writeFailure == null) {
                assertEquals(listOf(unrelated), gateway.current?.mediaAttachments)
                assertEquals(listOf(newerPick, otherSlot), reconciled.mediaSlots)
                assertNull(app.transientNotice)
            } else {
                assertEquals(saved, gateway.current?.mediaAttachments)
                assertEquals(listOf(newerPick.id, otherSlot.id, nativeId), reconciled.mediaSlots.map { it.id })
                assertEquals(AppText.Resource(R.string.toast_draft_save_failed), app.transientNotice?.title)
                assertEquals(ConversationNoticeDestination("account", groupId), app.transientNotice?.conversation)
            }
        } finally {
            finishRead.countDown()
            finishWrite.countDown()
            closeFixtureJobs()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun visualStagingDropsTheTemporaryCopyWhenTheSlotIsRemovedDuringNativeLookup() =
        runTest {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val copy = File.createTempFile("visual-draft", ".mp4", context.cacheDir)
            try {
                val gateway = DraftRestoreRemovalGateway(null)
                val dispatcher = StandardTestDispatcher(testScheduler)
                val repository =
                    MessageDraftRepository(gateway, EditorSessionStore(EmptyRestoreEditorStrings), dispatcher)
                val slot = PendingMediaSlot("video", Uri.parse("content://picker/video"))
                val source = StagedUploadSource(copy, copy.length())
                val pending = PendingAttachment(ByteArray(0), "video/mp4", "clip.mp4", sourceFile = source)
                var selected = true
                gateway.beforeReadReturns = { selected = false }

                assertNull(stageVisualDraft(repository, "group", "account", slot, pending) { selected })

                assertFalse(selected)
                assertFalse(copy.exists())
                assertNull(gateway.current)
            } finally {
                copy.delete()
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
                val gateway = DraftRestoreRemovalGateway(null)
                val repository =
                    MessageDraftRepository(gateway, EditorSessionStore(EmptyRestoreEditorStrings), dispatcher)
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
    ): WhiteNoiseAppState = createDraftRestoreTestApp(context, repository).also(fixtureApps::add)
}
