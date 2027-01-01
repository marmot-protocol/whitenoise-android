package dev.ipf.whitenoise.android.ui.conversation

import android.net.Uri
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.whitenoise.android.media.captureSharedPlaintextWrite
import dev.ipf.whitenoise.android.media.editor.EditorAttachmentSession
import dev.ipf.whitenoise.android.media.editor.EditorSessionPhase
import dev.ipf.whitenoise.android.media.editor.EditorSessionStore
import dev.ipf.whitenoise.android.media.editor.EditorSourceStageResult
import dev.ipf.whitenoise.android.media.editor.EditorSourceStore
import dev.ipf.whitenoise.android.media.editor.InMemoryEditorPayloads
import dev.ipf.whitenoise.android.media.editor.InMemoryMessageDraftGateway
import dev.ipf.whitenoise.android.media.editor.MessageDraftRepository
import dev.ipf.whitenoise.android.media.editor.NoOpEditorStringStore
import dev.ipf.whitenoise.android.media.editor.PhotoEditRecipe
import dev.ipf.whitenoise.android.share.PrivateShareFiles
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.AttachmentCollectionJournal
import dev.ipf.whitenoise.android.state.AttachmentCollectionOperation
import dev.ipf.whitenoise.android.state.CollectionOperationPhase
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.ACCOUNT_ID
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.ACCOUNT_REF
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.MediaQuality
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
import dev.ipf.whitenoise.android.ui.conversation.media.DEFAULT_PROVIDER_READ_TIMEOUT_MS
import dev.ipf.whitenoise.android.ui.conversation.media.PendingCameraCaptureFiles
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    /** Uploads wait while a test holds this. */
    val uploads: Mutex,
    private val sessions: EditorSessionStore,
) {
    val account = requireNotNull(controller.boundAccountRef)
    val group = controller.group.groupIdHex
    val operation: AttachmentCollectionOperation?
        get() =
            state.attachmentCollections.operations.value.values
                .singleOrNull()

    /** Whether a send was accepted and its operation has nothing left to do, sent or held. */
    val hasEnded: Boolean
        get() =
            events.any { it.startsWith("accepted") } &&
                (operation == null || operation?.phase == CollectionOperationPhase.BLOCKED)

    @Volatile
    private var opensBeforeAcceptance = Int.MAX_VALUE

    /** Whether the accepted send is waiting in a read of its own, not in one Send gave up on before. */
    val readsAfterAcceptance: Boolean
        get() = PickedPhotoProvider.opens.get() > opensBeforeAcceptance && PickedPhotoProvider.readsHeld

    /** The operation's private copies still on disk. */
    val copies: List<String>
        get() {
            awaitAttachmentCollectionJournal()
            return sequenceOf(state.appContext.cacheDir, state.appContext.noBackupFilesDir)
                .flatMap { it.walkTopDown() }
                .map(File::getName)
                .filter { "collection-" in it }
                .toList()
        }

    /** The attachments the composer's native draft holds. */
    val draftRows: List<MessageDraftAttachmentFfi>
        get() = draft.current?.mediaAttachments.orEmpty()

    /** Gives every draft row the encrypted original its photo editor keeps, and returns the store with their ids. */
    fun keepEditorSources(): Pair<EditorSourceStore, List<String>> {
        val sources = EditorSourceStore(InMemoryEditorPayloads(), NoOpEditorStringStore)
        WhiteNoiseAppState::class.java
            .getDeclaredField("editorSourceStore")
            .apply { isAccessible = true }
            .set(state, sources)
        val leases =
            draftRows.map { row ->
                val lease = (sources.stageBytes(row.id.toByteArray()) as EditorSourceStageResult.Success).lease.id
                val quality = MediaQuality.Standard.name
                val pending = EditorSessionPhase.Pending
                val session =
                    EditorAttachmentSession(account, group, row.id, "", lease, quality, PhotoEditRecipe(), pending, 0L)
                check(sessions.savePending(session))
                lease
            }
        return sources to leases
    }

    /** Writes the record an early send of [slots] leaves on disk when the process ends before it is prepared. */
    suspend fun journalEarlySend(slots: List<PendingMediaSlot>) {
        val context = state.appContext
        val request = CollectionSendRequest(slots, emptyList(), null, unpreparedPhotos = declaredTypes(slots))
        val plan = planCollectionOperation(context, account, group, request, System.currentTimeMillis())
        val shared = SharedReadDeadline(sender.providerReadTimeoutMs)
        val held = holdEarlyPhotos(context, plan, request, captureSharedPlaintextWrite(account), shared)
        check(AttachmentCollectionJournal(context.noBackupFilesDir).write(held))
    }

    /** Makes [accountRef] the active account the way a switch does, without the native work around it. */
    @Suppress("UNCHECKED_CAST")
    fun activateAccount(accountRef: String) {
        val delegate = WhiteNoiseAppState::class.java.getDeclaredField("activeAccountRef\$delegate")
        delegate.isAccessible = true
        (delegate.get(state) as MutableState<String?>).value = accountRef
    }

    /** Stages a photo whose width tells it apart in the upload. */
    fun photo(index: Int) = PendingMediaSlot("slot-$index", picker.add("$index", width = PICKED_WIDTH + index))

    /** The type the picker declares for each of [slots], as the composer passes it to Send. */
    private fun declaredTypes(slots: List<PendingMediaSlot>) = slots.associate { it.id to "${picker.getType(it.uri)}" }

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
        unpreparedPhotos = declaredTypes(slots) - prepared.keys,
        onAccepted = {
            opensBeforeAcceptance = PickedPhotoProvider.opens.get()
            events += "accepted"
        },
        onRejected = { events += "rejected" },
    )

    /** A composer holding [slots], with the real draft state already working through them and holding [cameras]. */
    fun composerWith(
        slots: List<PendingMediaSlot>,
        cameras: PendingCameraCaptureFiles? = null,
    ): ConversationStagedAttachments {
        val context = state.appContext
        val messages = PhotoEditorMessages("", "", "", "")
        val draftState =
            ConversationMediaDraftState(state, controller, context, state.mutationsScope, messages, cameras)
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

/**
 * Runs [block] with Main on the test scheduler, a working picker, and everything cleaned up afterwards. The sender's
 * provider reads use [providerReadTimeoutMs] as their idle limit. [runtime] handles native cleanup after acceptance.
 * [scheduleDraftIo] delivers draft results on the test scheduler so tests can drain the read and Main together.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun earlyPhotoConversation(
    providerReadTimeoutMs: Long = DEFAULT_PROVIDER_READ_TIMEOUT_MS,
    runtime: AppMarmotRuntime? = null,
    beforeSeed: suspend (String) -> Unit = {},
    beforeUpload: suspend () -> Unit = {},
    scheduleDraftIo: Boolean = false,
    block: suspend TestScope.(EarlyPhotoFixture) -> Unit,
) = runTest {
    Dispatchers.setMain(StandardTestDispatcher(testScheduler))
    PickedPhotoProvider.reset()
    val picker =
        Robolectric.buildContentProvider(PickedPhotoProvider::class.java).create(PickedPhotoProvider.AUTHORITY)
    val draft = InMemoryMessageDraftGateway()
    val draftIo = if (scheduleDraftIo) StandardTestDispatcher(testScheduler) else Dispatchers.IO
    val sessions = EditorSessionStore(NoOpEditorStringStore)
    val state =
        WhiteNoiseAppState(
            context = ApplicationProvider.getApplicationContext(),
            draftStore = DraftStore(NoOpDraftPersistence),
            accountIdHexResolver = { ACCOUNT_ID },
            accounts = listOf(StateRecords.accountSummary(label = ACCOUNT_REF, accountIdHex = ACCOUNT_ID)),
            activeAccountRef = ACCOUNT_REF,
            messageDraftRepository = MessageDraftRepository(draft, sessions, draftIo),
            initialMarmotRuntime = runtime,
        )
    val events = Collections.synchronizedList(mutableListOf<String>())
    val uploads = Mutex()
    val controller =
        collectionLifecycleController(
            state,
            beforeSeed = beforeSeed,
            upload = { request ->
                beforeUpload()
                uploads.withLock { events += "upload " + request.attachments.joinToString { "${it.dim}" } }
            },
            publish = { caption -> events += "publish $caption" },
        )
    try {
        controller.retryMembers()
        val context = state.appContext
        val sender =
            ConversationMediaSender(
                state,
                controller,
                context,
                fileBackedLimits = { null },
                providerReadTimeoutMs = providerReadTimeoutMs,
            ) {}
        block(EarlyPhotoFixture(state, controller, sender, picker.get(), draft, events, uploads, sessions))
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
    rounds: Int = AWAIT_ROUNDS,
    condition: () -> Boolean,
) {
    repeat(rounds) {
        Snapshot.sendApplyNotifications()
        testScheduler.advanceUntilIdle()
        if (condition()) return
        Thread.sleep(1L)
    }
    fail("timed out waiting for $description")
}
