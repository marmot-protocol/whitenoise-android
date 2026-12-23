package dev.ipf.whitenoise.android.ui.conversation

import android.net.Uri
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.media.editor.EditorSessionStore
import dev.ipf.whitenoise.android.media.editor.InMemoryMessageDraftGateway
import dev.ipf.whitenoise.android.media.editor.MessageDraftRepository
import dev.ipf.whitenoise.android.media.editor.NoOpEditorStringStore
import dev.ipf.whitenoise.android.share.PrivateShareFiles
import dev.ipf.whitenoise.android.state.AttachmentCollectionOperation
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.ACCOUNT_ID
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.ACCOUNT_REF
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.NoOpDraftPersistence
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.state.StagedAttachmentSendClaim
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.state.awaitAttachmentCollectionJournal
import dev.ipf.whitenoise.android.state.chatListItemFromProjection
import dev.ipf.whitenoise.android.state.collectionLifecycleController
import dev.ipf.whitenoise.android.state.finishMediaFixture
import dev.ipf.whitenoise.android.state.notificationChatListRow
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.fail
import org.robolectric.Robolectric
import java.io.File
import java.util.Collections
import java.util.concurrent.atomic.AtomicReference

/** How wide the first photo of an [EarlyPhotoFixture] is; each later one is a pixel wider. */
internal const val PICKED_WIDTH = 40
private const val AWAIT_ROUNDS = 5_000

/** One conversation, its picker, and what each native call saw. */
internal class EarlyPhotoFixture(
    val state: WhiteNoiseAppState,
    val controller: ConversationController,
    val sender: ConversationMediaSender,
    val picker: PickedPhotoProvider,
    val draft: InMemoryMessageDraftGateway,
    val events: MutableList<String>,
) {
    val account = requireNotNull(controller.boundAccountRef)
    val group = controller.group.groupIdHex
    val operation: AttachmentCollectionOperation?
        get() =
            state.attachmentCollections.operations.value.values
                .singleOrNull()

    /** The operation's private copies still on disk. */
    val copies: List<String>
        get() {
            awaitAttachmentCollectionJournal()
            return state.appContext.cacheDir
                .walkTopDown()
                .map(File::getName)
                .filter { "collection-" in it }
                .toList()
        }

    /** Stages a photo whose width tells it apart in the upload. */
    fun photo(index: Int) = PendingMediaSlot("slot-$index", picker.add("$index", width = PICKED_WIDTH + index))

    /** Sends [slots] while [prepared] holds the only ones the composer finished. */
    fun send(
        slots: List<PendingMediaSlot>,
        caption: String = "",
        prepared: Map<String, PendingAttachment> = emptyMap(),
    ) = sender.sendStagedAttachments(
        imageSlots = slots,
        documentUris = emptyList(),
        caption = caption,
        preparedImageAttachments = prepared,
        unpreparedPhotoIds = slots.map { it.id }.toSet() - prepared.keys,
        onAccepted = { events += "accepted" },
        onRejected = { events += "rejected" },
    )

    /** A composer holding [slots], with the real draft state already working through them. */
    fun composerWith(slots: List<PendingMediaSlot>): ConversationStagedAttachments {
        val context = state.appContext
        val messages = PhotoEditorMessages("", "", "", "")
        val draftState = ConversationMediaDraftState(state, controller, context, state.mutationsScope, messages)
        draftState.updateInputs(slots, emptyList(), account)
        draftState.prepareMissingAttachments()
        val media = mutableStateOf(slots)
        val documents = mutableStateOf(emptyList<Uri>())
        val documentIds = mutableStateOf(emptyMap<String, String>())
        val states =
            StagedAttachmentStates(
                mediaSlots = media,
                documentUris = documents,
                documentDraftIds = documentIds,
                mediaPreviewIndex = mutableStateOf(null),
                stagedDocument = mutableStateOf(null),
                importedShareFiles = PrivateShareFiles(context),
                sendClaim = StagedAttachmentSendClaim(),
                importedShareShelf = ImportedShareComposerShelf(media, documents, documentIds, account, group),
                importedShareAccount = account,
                activeMediaDraft = AtomicReference(draftState),
            )
        val chat = chatListItemFromProjection(notificationChatListRow())
        val owner = StagedAttachmentOwner(state, controller, chat, sender, context)
        return ConversationStagedAttachments(owner, states, mediaDraftState = draftState, onAfterSend = {})
    }
}

/** Runs [block] with Main on the test scheduler, a working picker, and everything cleaned up afterwards. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun earlyPhotoConversation(block: suspend TestScope.(EarlyPhotoFixture) -> Unit) =
    runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        PickedPhotoProvider.reset()
        val picker =
            Robolectric.buildContentProvider(PickedPhotoProvider::class.java).create(PickedPhotoProvider.AUTHORITY)
        val draft = InMemoryMessageDraftGateway()
        val state =
            WhiteNoiseAppState(
                context = ApplicationProvider.getApplicationContext(),
                draftStore = DraftStore(NoOpDraftPersistence),
                accountIdHexResolver = { ACCOUNT_ID },
                accounts = listOf(StateRecords.accountSummary(label = ACCOUNT_REF, accountIdHex = ACCOUNT_ID)),
                activeAccountRef = ACCOUNT_REF,
                messageDraftRepository = MessageDraftRepository(draft, EditorSessionStore(NoOpEditorStringStore)),
            )
        val events = Collections.synchronizedList(mutableListOf<String>())
        val controller =
            collectionLifecycleController(
                state,
                upload = { request -> events += "upload " + request.attachments.joinToString { "${it.dim}" } },
                publish = { caption -> events += "publish $caption" },
            )
        try {
            controller.retryMembers()
            val context = state.appContext
            val sender = ConversationMediaSender(state, controller, context, fileBackedLimits = { null }) {}
            block(EarlyPhotoFixture(state, controller, sender, picker.get(), draft, events))
        } finally {
            PickedPhotoProvider.reset()
            finishMediaFixture(controller, state)
            Dispatchers.resetMain()
        }
    }

/** Advances Main and the snapshot system until [condition] holds, with real time for IO hops. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun TestScope.awaitUntil(
    description: String,
    condition: () -> Boolean,
) {
    repeat(AWAIT_ROUNDS) {
        Snapshot.sendApplyNotifications()
        testScheduler.advanceUntilIdle()
        if (condition()) return
        Thread.sleep(1L)
    }
    fail("timed out waiting for $description")
}
