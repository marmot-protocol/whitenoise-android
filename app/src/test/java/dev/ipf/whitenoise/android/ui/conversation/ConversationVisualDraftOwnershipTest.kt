package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MessageDraftFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.editor.DraftPreparedPhoto
import dev.ipf.whitenoise.android.media.editor.EditorSessionStore
import dev.ipf.whitenoise.android.media.editor.MessageDraftRepository
import dev.ipf.whitenoise.android.media.editor.PhotoDraftStager
import dev.ipf.whitenoise.android.media.editor.PhotoEditorRenderer
import dev.ipf.whitenoise.android.media.editor.editorDigest
import dev.ipf.whitenoise.android.media.editor.stagedPhotoAttachmentId
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationNoticeDestination
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationVisualDraftOwnershipTest {
    @Test
    fun losingTheShelfSlotDuringNativePhotoLookupPreservesTheExistingDraft() {
        val group = conversationTimelineTestGroup()
        val slot = PendingMediaSlot("pending-photo", Uri.parse("content://picker/missing"))
        val id = stagedPhotoAttachmentId("account", group.groupIdHex, slot.id)
        val photo = nativeAttachment(id, "stored.jpg", "image/jpeg")
        val draft = MessageDraftFfi(group.groupIdHex, "caption", null, listOf(photo), 1L, 1L)

        withDraftApp(draft) { context, gateway, app ->
            val controller = ConversationController(app, initialGroup = group, startOnConstruction = false)
            val messages = PhotoEditorMessages("", "", "", "")
            val owner = ConversationMediaDraftState(app, controller, context, backgroundScope, messages)
            owner.updateInputs(listOf(slot), emptyList(), "account")
            gateway.beforeReadReturns = {
                owner.updateInputs(emptyList(), emptyList(), "account")
            }

            owner.prepareMissingAttachments()
            requireNotNull(app.mutationsScope.coroutineContext[Job]).children.toList().joinAll()

            assertNull(gateway.beforeReadReturns)
            assertEquals(draft, gateway.current)
            assertTrue(owner.preparedPhotos.isEmpty())
        }
    }

    @Test
    fun removingAnUnresolvedLegacySlotKeepsStoredPhotosAndReportsFailureInItsChat() {
        val group = conversationTimelineTestGroup()
        val legacySlot = PendingMediaSlot("legacy-media-slot:fixture", Uri.parse("content://picker/missing"))
        val legacy = nativeAttachment("legacy-native-id", "legacy.jpg", "image/jpeg")
        val sibling = nativeAttachment("sibling-native-id", "sibling.jpg", "image/jpeg")
        val groupId = group.groupIdHex
        val draft = MessageDraftFfi(groupId, "caption", null, listOf(legacy, sibling), 1L, 1L)

        withDraftApp(draft) { context, gateway, app ->
            val controller = ConversationController(app, initialGroup = group, startOnConstruction = false)
            val messages = PhotoEditorMessages("", "", "", "")
            val owner = ConversationMediaDraftState(app, controller, context, backgroundScope, messages)
            val siblingSlot = savedNativeSlots(listOf(sibling)).single()
            owner.updateInputs(listOf(legacySlot, siblingSlot), emptyList(), "account")
            var writes = 0
            gateway.beforeSave = { writes += 1 }

            owner.releasePreparedPhoto(legacySlot)
            advanceUntilIdle()

            assertEquals(0, writes)
            assertEquals(draft, gateway.current)
            assertTrue(app.draftAttachmentRemovalTombstones.attachmentIds("account", groupId).isEmpty())
            assertEquals(0L, app.nativeComposerCleanupRevision("other-account", groupId))
            assertEquals(AppText.Resource(R.string.toast_draft_save_failed), app.transientNotice?.title)
            assertEquals(ConversationNoticeDestination("account", groupId), app.transientNotice?.conversation)
        }
    }

    @Test
    fun storedPhotoRemovalCompletesWhileAnotherPickIsPreparing() {
        val photo = nativeAttachment("remove-native-id", "stored.jpg", "image/jpeg")
        val sibling = nativeAttachment("keep-native-id", "sibling.jpg", "image/jpeg")
        val slot = savedNativeSlots(listOf(photo)).single()
        val draft = MessageDraftFfi("group", "caption", null, listOf(photo, sibling), 1L, 1L)

        withDraftApp(draft) { context, gateway, app ->
            val mutex = Mutex()
            val removals = createRemovals(context, app, mutex)
            val prepared = DraftPreparedPhoto(photo, photo.editorDigest(), restoredFromNative = true)
            mutex.withLock {
                removals.remove("account", slot, null, prepared, isPreparing = false)
                advanceUntilIdle()

                assertEquals(listOf(sibling), gateway.current?.mediaAttachments)
                assertEquals("caption", gateway.current?.content)
                assertTrue(app.draftAttachmentRemovalTombstones.attachmentIds("account", "group").isEmpty())
            }
        }
    }

    @Test
    fun removalReceivesALateLegacyAttachmentIdBeforeTheStagingLockReleases() {
        val slot = PendingMediaSlot("legacy-media-slot:fixture", Uri.parse("content://picker/legacy"))
        val older = nativeAttachment("legacy-native-id", "old.jpg", "image/jpeg")
        val unrelated = nativeAttachment("keep-native-id", "keep.jpg", "image/jpeg")
        val draft = MessageDraftFfi("group", "caption", null, listOf(unrelated), 1L, 1L)

        withDraftApp(draft) { context, gateway, app ->
            val mutex = Mutex()
            val removals = createRemovals(context, app, mutex)
            val tombstones = app.draftAttachmentRemovalTombstones
            val slotIds = visualDraftAttachmentIds("account", "group", slot)
            mutex.withLock {
                removals.remove("account", slot, null, null, isPreparing = true)
                advanceUntilIdle()
                assertEquals(slotIds, tombstones.attachmentIds("account", "group"))
                assertTrue(removals.acceptPrepared("account", slot.id, unrelated.id, restoredFromNative = true))
                assertEquals(slotIds, tombstones.attachmentIds("account", "group"))
                gateway.current = draft.copy(mediaAttachments = listOf(older, unrelated))
                assertTrue(removals.acceptPrepared("account", slot.id, older.id, restoredFromNative = false))
                assertEquals(slotIds + older.id, tombstones.attachmentIds("account", "group"))
            }
            advanceUntilIdle()

            assertEquals(listOf(unrelated), gateway.current?.mediaAttachments)
            assertTrue(tombstones.attachmentIds("account", "group").isEmpty())
        }
    }

    private fun createRemovals(
        context: Context,
        app: WhiteNoiseAppState,
        mutex: Mutex,
    ): ConversationVisualDraftRemovals {
        val stager =
            PhotoDraftStager(
                context.contentResolver,
                app.editorSourceStore,
                app.editorSessionStore,
                PhotoEditorRenderer(),
                app.messageDraftRepository,
            )
        return ConversationVisualDraftRemovals(app, "group", stager, mutex)
    }

    /** Shares one scheduler with the composer and fake native gateway. */
    private fun withDraftApp(
        draft: MessageDraftFfi,
        test: suspend TestScope.(Context, DraftRestoreRemovalGateway, WhiteNoiseAppState) -> Unit,
    ) = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gateway = DraftRestoreRemovalGateway(draft)
        val repository = MessageDraftRepository(gateway, EditorSessionStore(EmptyRestoreEditorStrings), dispatcher)
        Dispatchers.setMain(dispatcher)
        try {
            val app = createDraftRestoreTestApp(context, repository)
            try {
                test(context, gateway, app)
            } finally {
                withContext(NonCancellable) { app.mutationsScope.coroutineContext[Job]?.cancelAndJoin() }
            }
        } finally {
            Dispatchers.resetMain()
        }
    }
}
