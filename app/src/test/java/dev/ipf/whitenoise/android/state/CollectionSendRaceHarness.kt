@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.ipf.whitenoise.android.state

import android.net.Uri
import dev.ipf.marmotkit.MarmotInterface
import androidx.compose.runtime.snapshots.Snapshot
import dev.ipf.whitenoise.android.ui.conversation.AttachmentCollectionSender
import dev.ipf.whitenoise.android.ui.conversation.CollectionRun
import dev.ipf.whitenoise.android.ui.conversation.ConversationMediaSender
import dev.ipf.whitenoise.android.ui.conversation.collectionChunkKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.yield
import org.junit.Assert.fail
import java.io.File
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

private const val SETTLE_ROUNDS = 200
private const val MOMENT_ROUNDS = 5_000

/** A media server that rejects the files named in [rejects] and records what each call saw. */
internal class RaceServer {
    val rejects: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())
    val attempts: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val uploads: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val publishes: MutableList<String?> = Collections.synchronizedList(mutableListOf())
    val inFlight = AtomicInteger()
    val mostInFlight = AtomicInteger()

    /** Runs before an upload is answered, so a test can hold the upload open. */
    @Volatile
    var onAttempt: suspend (String) -> Unit = {}

    /** Simulates losing the result after dispatching admission, independently of upload failures. */
    @Volatile
    var onPublish: suspend () -> Unit = {}
}

/** Everything one test needs to drive and observe a send. */
internal class RaceFixture(
    val state: WhiteNoiseAppState,
    val controller: ConversationController,
    val sender: ConversationMediaSender,
    val server: RaceServer,
) {
    val account: String = requireNotNull(controller.boundAccountRef)
    val group: String = controller.group.groupIdHex
    val registry: AttachmentCollectionRegistry
        get() = state.attachmentCollections
    val operation: AttachmentCollectionOperation?
        get() =
            registry.operations.value.values
                .singleOrNull()

    /** Sends [documents] with [caption] through the composer's staged-send entry point. */
    fun send(
        documents: List<Pair<Uri, PendingAttachment>>,
        caption: String = "",
    ) {
        sender.sendStagedAttachments(
            imageSlots = emptyList(),
            documentUris = documents.map { it.first },
            caption = caption,
            preparedImageAttachments = emptyMap(),
            preparedDocumentAttachments = documents.toMap(),
        )
    }

    /** The failed message queued for the file at [index], if it has one. */
    fun failedMessage(index: Int): TimelineMessage? {
        val token = operation?.chunks?.getOrNull(index)?.clientToken
        val queued = token?.let { controller.optimisticMessages[collectionChunkKey(it)] }
        return queued?.takeIf { it.status == MessageStatus.Failed }
    }

    /** Where the file at [index] stands, or null once the send is over. */
    fun chunkState(index: Int): CollectionChunkState? = operation?.chunks?.getOrNull(index)?.state

    /** Which files carry the caption, in file order. */
    fun captionFlags(): List<Boolean> = operation?.chunks.orEmpty().map { it.carriesCaption }
}

/** Opens a controller bound to the current account session, still backed by the same scripted server. */
internal fun RaceServer.openController(state: WhiteNoiseAppState): ConversationController =
    collectionLifecycleController(
        state,
        upload = { request ->
            val name = request.attachments.single().fileName
            attempts += name
            mostInFlight.accumulateAndGet(inFlight.incrementAndGet(), ::maxOf)
            try {
                yield()
                onAttempt(name)
                if (name in rejects) error("the media server rejected $name")
                uploads += name
            } finally {
                inFlight.decrementAndGet()
            }
        },
        publish = { caption ->
            publishes += caption
            onPublish()
        },
    )

/** Runs [block] with Main on the test scheduler, a scripted [RaceServer], and the fixture cleaned up afterwards. */
internal fun withRaceServer(
    native: MarmotInterface? = null,
    block: suspend TestScope.(RaceFixture) -> Unit,
) =
    runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val state = native?.let { scriptedMediaSendAppState(Dispatchers.IO, it) } ?: mediaSendReconciliationAppState()
        val server = RaceServer()
        val controller = server.openController(state)
        try {
            controller.retryMembers()
            val context = state.appContext
            val sender = ConversationMediaSender(state, controller, context, fileBackedLimits = { null }) {}
            block(RaceFixture(state, controller, sender, server))
        } finally {
            finishMediaFixture(controller, state)
            Dispatchers.resetMain()
        }
    }

/** Lets queued work and the failure's settle time run, before a test asserts that nothing more happened. */
internal fun TestScope.settleSend() {
    repeat(SETTLE_ROUNDS) {
        Snapshot.sendApplyNotifications()
        testScheduler.advanceUntilIdle()
        Thread.sleep(1L)
    }
}

/** Runs what is due now until [condition] holds, without letting the test clock pass a failure's settle time. */
internal fun TestScope.awaitWithinTheMoment(
    description: String,
    condition: () -> Boolean,
) {
    repeat(MOMENT_ROUNDS) {
        Snapshot.sendApplyNotifications()
        testScheduler.runCurrent()
        if (condition()) return
        Thread.sleep(1L)
    }
    fail("timed out waiting for $description")
}

/** Start at the runner with an already resolved agent so these tests need no native profile lookup. */
internal fun RaceFixture.sendAddressedFiles(
    files: List<Pair<Uri, PendingAttachment>>,
    mention: String,
) {
    val id = "addressed-documents"
    val planned = files.indices.map { PlannedCollectionItem("d$it", CollectionItemKind.DOCUMENT, 64L) }
    val now = registry.now()
    val operation =
        AttachmentCollectionOperation(
            id = id,
            accountRef = account,
            groupIdHex = group,
            items = planned.zip(files) { item, file -> CollectionItem(item.id, file.first.toString(), item.kind) },
            chunks = planAttachmentChunks(id, planned),
            createdAtMs = now,
            updatedAtMs = now,
            followUpAgentMentions = listOf(mention.removePrefix("@")),
        )
    check(registry.start(operation))
    val epoch = state.mediaUploadSessionEpoch()
    val run = CollectionRun(id, account, group, epoch, mention, preparedDocuments = files.toMap())
    state.launchMutation { AttachmentCollectionSender { sender }.drive(run, null) }
}

/** Plain text files on disk, which a resumed send can read again from their URIs. */
internal fun RaceFixture.filesOnDisk(count: Int): List<Pair<Uri, PendingAttachment>> =
    List(count) { index ->
        val file = File(state.appContext.cacheDir, "note-${index + 1}.txt").apply { writeText("note $index") }
        Uri.fromFile(file) to PendingAttachment(file.readBytes(), "text/plain", file.name)
    }
