package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.whitenoise.android.media.RestartAttachmentRetentionProbe
import dev.ipf.whitenoise.android.media.editor.EditorSessionStore
import dev.ipf.whitenoise.android.media.editor.MessageDraftRepository
import dev.ipf.whitenoise.android.state.AttachmentCollectionJournal
import dev.ipf.whitenoise.android.state.AttachmentCollectionOperation
import dev.ipf.whitenoise.android.state.CollectionChunkState
import dev.ipf.whitenoise.android.state.CollectionItem
import dev.ipf.whitenoise.android.state.CollectionItemKind
import dev.ipf.whitenoise.android.state.CollectionItemState
import dev.ipf.whitenoise.android.state.CollectionOperationPhase
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.PlannedCollectionItem
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.state.awaitAttachmentCollectionJournal
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.planAttachmentChunks
import dev.ipf.whitenoise.android.state.withChunkState
import dev.ipf.whitenoise.android.state.withChunkToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Runs cancellation and recovery in independently launched Android processes with controlled token answers. */
@RunWith(AndroidJUnit4::class)
class ConversationCollectionColdCancelDeviceTest {
    /** Cancels two partial collections and checks both recovery paths in a new Android process. */
    @Test
    fun cancelledCollectionStaysStoppedAcrossProcessRestart() =
        runBlocking {
            val args = InstrumentationRegistry.getArguments()
            val phase = args.getString("coldCancelPhase")
            assumeTrue(phase == "prepare" || phase == "read")
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            check(context.packageName in FIXTURE_PACKAGES)
            val session = requireNotNull(args.getString("fixtureRestartSession"))
            val root = RestartAttachmentRetentionProbe.createRoot(context, phase, session)
            val account = "cold-cancel-$session"
            val pid = File(root, "cancel-pid")
            val group = conversationTimelineTestGroup()
            val app = withContext(Dispatchers.Main.immediate) { testApp(context, account) }
            val controller = ConversationController(app, initialGroup = group, startOnConstruction = false)
            try {
                if (phase == "prepare") {
                    prepare(app, controller, account)
                    pid.writeText(Process.myPid().toString())
                } else {
                    assertNotEquals(
                        "The fixture must restart the Android process",
                        pid.readText().toInt(),
                        Process.myPid(),
                    )
                    val sender = ConversationMediaSender(app, controller, context, fileBackedLimits = { null }) {}
                    verifyRecovery(app, sender, account, group.groupIdHex)
                }
            } finally {
                app.mutationsScope.cancel()
                if (phase == "read" || !pid.isFile) {
                    withContext(Dispatchers.IO) {
                        awaitAttachmentCollectionJournal()
                        AttachmentCollectionJournal(context.noBackupFilesDir).deleteAccount(account)
                        check(root.deleteRecursively())
                    }
                }
            }
        }

    /** Reads both on-disk records after the production controller cancels their remaining work. */
    private suspend fun prepare(
        app: WhiteNoiseAppState,
        controller: ConversationController,
        account: String,
    ) {
        val group = controller.group.groupIdHex
        val registry = app.attachmentCollections
        for (case in CASES) {
            val operation = uploadingCollection("$account-$case", account, group, registry.now())
            assertTrue(withContext(Dispatchers.IO) { registry.start(operation) })
            withContext(Dispatchers.Main.immediate) { controller.cancelCollection(operation.id) }
        }
        val saved =
            withContext(Dispatchers.IO) {
                awaitAttachmentCollectionJournal()
                AttachmentCollectionJournal(app.appContext.noBackupFilesDir).read(account, group)
            }
        assertEquals(2, saved.size)
        saved.forEach { operation ->
            assertEquals(CollectionChunkState.ACCEPTED, operation.chunks[0].state)
            assertEquals(CollectionChunkState.UPLOADING, operation.chunks[1].state)
            assertEquals(operation.id, operation.chunks[1].clientToken)
            assertEquals(CollectionChunkState.CANCELLED, operation.chunks[2].state)
        }
    }

    /** Checks that unresolved work stays paused and confirmed rejection clears the journal. */
    private suspend fun verifyRecovery(
        app: WhiteNoiseAppState,
        sender: ConversationMediaSender,
        account: String,
        group: String,
    ) {
        val absent = "$account-confirmed"
        val pending = "$account-unresolved"
        val registry = app.attachmentCollections
        withContext(Dispatchers.Main.immediate) {
            app.restoreCollectionOperations(account, group, readable = { true }) { token ->
                when (token) {
                    absent -> CollectionTokenStatus.NOT_ACCEPTED
                    pending -> CollectionTokenStatus.UNRESOLVED
                    else -> error("Unexpected fixture token")
                }
            }
        }
        assertFalse(absent in registry.operations.value)
        val waiting = registry.operations.value.getValue(pending)
        assertEquals(CollectionOperationPhase.PAUSED, waiting.phase)
        assertEquals(CollectionChunkState.ACCEPTED, waiting.chunks[0].state)
        assertEquals(CollectionItemState.PUBLISHED, waiting.items[0].state)
        assertEquals(pending, waiting.nextChunk?.clientToken)
        assertEquals(CollectionItemState.CANCELLED, waiting.items[2].state)

        withContext(Dispatchers.Main.immediate) {
            sender.resumeCollection(pending) { token ->
                assertEquals(pending, token)
                CollectionTokenStatus.NOT_ACCEPTED
            }
        }
        withTimeout(WAIT_MS) { registry.operations.first { pending !in it } }
        assertNull(app.toast)
        val remaining =
            withContext(Dispatchers.IO) {
                awaitAttachmentCollectionJournal()
                AttachmentCollectionJournal(app.appContext.noBackupFilesDir).read(account, group)
            }
        assertTrue(remaining.isEmpty())
    }

    /** Builds three document chunks with one published and a second carrying an in-flight token. */
    private fun uploadingCollection(
        id: String,
        account: String,
        group: String,
        now: Long,
    ): AttachmentCollectionOperation {
        val picks = List(3) { PlannedCollectionItem("file-$it", CollectionItemKind.DOCUMENT, 1L) }
        val chunks = planAttachmentChunks(id, picks)
        return AttachmentCollectionOperation(
            id = id,
            accountRef = account,
            groupIdHex = group,
            items = picks.map { CollectionItem(it.id, "content://test/${it.id}", it.kind) },
            chunks = chunks,
            createdAtMs = now,
            updatedAtMs = now,
        ).withChunkState(chunks[0].id, CollectionChunkState.ACCEPTED, CollectionItemState.PUBLISHED, now)
            .withChunkToken(chunks[1].id, id, now)
            .withChunkState(chunks[1].id, CollectionChunkState.UPLOADING, CollectionItemState.UPLOADING, now)
    }

    /** Constructs a synthetic-account app state with a no-op draft gateway for isolated instrumentation. */
    private fun testApp(
        context: Context,
        account: String,
    ): WhiteNoiseAppState =
        createDraftRestoreTestApp(
            context,
            MessageDraftRepository(DraftRestoreRemovalGateway(null), EditorSessionStore(EmptyRestoreEditorStrings)),
            account,
        )

    private companion object {
        val CASES = listOf("confirmed", "unresolved")
        val FIXTURE_PACKAGES =
            setOf(
                "dev.ipf.whitenoise.android.dev",
                "dev.ipf.whitenoise.android.medialatency",
                "dev.ipf.whitenoise.android.preview.pr900000",
            )
        const val WAIT_MS = 15_000L
    }
}
