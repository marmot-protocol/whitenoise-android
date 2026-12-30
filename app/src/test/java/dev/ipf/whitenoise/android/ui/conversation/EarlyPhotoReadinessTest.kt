package dev.ipf.whitenoise.android.ui.conversation

import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MessageDraftFfi
import dev.ipf.whitenoise.android.media.editor.EditorSessionStore
import dev.ipf.whitenoise.android.media.editor.MessageDraftRepository
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Which staged picks hold Send back while the real composer state is still preparing them (#5944). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@OptIn(ExperimentalCoroutinesApi::class)
class EarlyPhotoReadinessTest {
    /** Twenty photos whose provider has not answered leave Send on, except in a reply. */
    @Test
    fun photosStillPreparingDoNotBlockSend() =
        composer { state, picker ->
            val slots = List(20) { PendingMediaSlot("slot-$it", picker.add("$it")) }
            state.stage(slots)
            awaitUntil("photos known") { !state.blocksSend(slots, emptyList(), isReply = false) }
            assertTrue(state.isPreparing)
            assertEquals(slots.associate { it.id to "image/png" }, state.unpreparedPhotos(slots))
            assertTrue("a reply waits", state.blocksSend(slots, emptyList(), isReply = true))
        }

    /** A video or a document behind a photo still has to finish, even before its own turn comes. */
    @Test
    fun aVideoOrDocumentBehindAPhotoStillBlocksSend() =
        composer { state, picker ->
            val photo = PendingMediaSlot("photo", picker.add("photo"))
            val video = PendingMediaSlot("video", picker.add("video", mediaType = "video/mp4"))
            val document = picker.add("document", mediaType = "application/pdf")
            state.stage(listOf(photo, video), listOf(document))
            awaitUntil("photo known") { !state.blocksSend(listOf(photo), emptyList(), isReply = false) }
            assertTrue(state.blocksSend(listOf(photo, video), emptyList(), isReply = false))
            assertTrue(state.blocksSend(listOf(photo), listOf(document), isReply = false))
        }

    /** Once the composer gave up on a pick, Send reports it the usual way instead of taking it early. */
    @Test
    fun aPickTheComposerCouldNotPrepareNeitherBlocksNorGoesEarly() =
        composer { state, picker ->
            val slots = listOf(PendingMediaSlot("gone", picker.add("gone")))
            PickedPhotoProvider.refused += "gone"
            state.stage(slots)
            awaitUntil("photo known") { state.unpreparedPhotos(slots).isNotEmpty() }
            PickedPhotoProvider.releaseReads()
            awaitUntil("preparation over") { !state.isPreparing && !state.early.passRunning }
            assertFalse(state.blocksSend(slots, emptyList(), isReply = false))
            assertEquals(emptyMap<String, String>(), state.unpreparedPhotos(slots))
        }

    /** Puts the picks on the shelf and starts preparing them. */
    private fun ConversationMediaDraftState.stage(
        slots: List<PendingMediaSlot>,
        documents: List<Uri> = emptyList(),
    ) {
        updateInputs(slots, documents, "account")
        prepareMissingAttachments()
    }

    /** Runs [test] over a real draft state whose picker answers for types but stalls every read. */
    private fun composer(test: suspend TestScope.(ConversationMediaDraftState, PickedPhotoProvider) -> Unit) =
        runTest {
            val context = ApplicationProvider.getApplicationContext<android.content.Context>()
            val dispatcher = StandardTestDispatcher(testScheduler)
            val group = conversationTimelineTestGroup()
            val gateway = DraftRestoreRemovalGateway(MessageDraftFfi(group.groupIdHex, "", null, emptyList(), 1L, 1L))
            val repository = MessageDraftRepository(gateway, EditorSessionStore(EmptyRestoreEditorStrings), dispatcher)
            Dispatchers.setMain(dispatcher)
            PickedPhotoProvider.reset()
            PickedPhotoProvider.stallReads()
            val picker =
                Robolectric.buildContentProvider(PickedPhotoProvider::class.java).create(PickedPhotoProvider.AUTHORITY)
            try {
                val app = createDraftRestoreTestApp(context, repository)
                try {
                    val controller = ConversationController(app, initialGroup = group, startOnConstruction = false)
                    val messages = PhotoEditorMessages("", "", "", "")
                    val state = ConversationMediaDraftState(app, controller, context, backgroundScope, messages)
                    test(state, picker.get())
                } finally {
                    PickedPhotoProvider.reset()
                    withContext(NonCancellable) { app.mutationsScope.coroutineContext[Job]?.cancelAndJoin() }
                }
            } finally {
                Dispatchers.resetMain()
            }
        }

    /** Advances Main until [condition] holds, with real time for the provider calls on the IO pool. */
    private fun TestScope.awaitUntil(
        description: String,
        condition: () -> Boolean,
    ) {
        repeat(AWAIT_ROUNDS) {
            testScheduler.advanceUntilIdle()
            if (condition()) return
            Thread.sleep(1L)
        }
        fail("timed out waiting for $description")
    }

    private companion object {
        const val AWAIT_ROUNDS = 5_000
    }
}
