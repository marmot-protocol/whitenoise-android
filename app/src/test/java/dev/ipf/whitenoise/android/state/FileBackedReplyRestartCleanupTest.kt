package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.ACCOUNT_REF
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.GROUP_ID
import dev.ipf.whitenoise.android.state.FileBackedReplyFixtures.draftContent
import dev.ipf.whitenoise.android.state.FileBackedReplyFixtures.realAdmissionController
import dev.ipf.whitenoise.android.state.FileBackedReplyFixtures.replyAppState
import dev.ipf.whitenoise.android.state.FileBackedReplyFixtures.storedDescriptor
import dev.ipf.whitenoise.android.state.FileBackedReplyFixtures.storedPick
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.joinMutations
import dev.ipf.whitenoise.android.ui.conversation.CollectionTokenStatus
import dev.ipf.whitenoise.android.ui.conversation.restoreCollectionOperations
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A reply MDK accepted without consuming its staged draft is cleaned by Android afterwards. These tests stop the
 * process between those two steps and check that reopening the chat finishes the cleanup from the journal (#5848).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class FileBackedReplyRestartCleanupTest {
    /**
     * The same stored document picked twice, accepted, then restarted before cleanup: nothing returns to the composer.
     */
    @Test
    fun acceptedDuplicateStoredReplyDoesNotReturnAfterRestart() =
        runTest {
            val engine = duplicateReplyEngine()
            stopAfterAcceptance(engine)
            assertEquals("two copies", engine.currentDraft?.content)

            restartAndReconcile(engine)

            assertNull("the sent document, caption and reply must not come back", engine.currentDraft)
        }

    /** A caption typed after the send is kept by the restart cleanup, while the sent document is still removed. */
    @Test
    fun restartCleanupKeepsCaptionEditedAfterAcceptance() =
        runTest {
            val engine = duplicateReplyEngine()
            stopAfterAcceptance(engine) { engine.saveExternal("newer words", TARGET) }

            restartAndReconcile(engine)

            val draft = checkNotNull(engine.currentDraft) { "the newer caption must stay" }
            assertEquals("newer words", draft.content)
            assertTrue("the sent document must be removed", draft.mediaAttachments.isEmpty())
            assertEquals(TARGET, draft.replyToMessageIdHex)
        }

    /**
     * A reply started from a draft with no reply target injects the sent target. A caption typed after the send carries
     * that target forward, and the restart cleanup removes it while keeping the newer caption.
     */
    @Test
    fun restartCleanupRemovesInjectedTargetCarriedByNewerCaption() =
        runTest {
            val engine = duplicateReplyEngine(storedTarget = null)
            stopAfterAcceptance(engine) { engine.saveExternal("newer words", TARGET) }

            restartAndReconcile(engine)

            val draft = checkNotNull(engine.currentDraft) { "the newer caption must stay" }
            assertEquals("newer words", draft.content)
            assertTrue("the sent document must be removed", draft.mediaAttachments.isEmpty())
            assertNull("the injected reply target must not outlive the send", draft.replyToMessageIdHex)
        }

    /** A reply target the user selects after the send is their own choice, and the restart cleanup keeps it. */
    @Test
    fun restartCleanupKeepsTargetSelectedAfterAcceptance() =
        runTest {
            val engine = duplicateReplyEngine(storedTarget = null)
            stopAfterAcceptance(engine) { engine.saveExternal("newer words", OTHER_TARGET) }

            restartAndReconcile(engine)

            val draft = checkNotNull(engine.currentDraft) { "the newer caption must stay" }
            assertEquals("newer words", draft.content)
            assertEquals(OTHER_TARGET, draft.replyToMessageIdHex)
        }

    /**
     * A file the user puts in the draft after the send under the sent row's ID, with the same size but another name,
     * is not the sent file, and the restart cleanup keeps it.
     */
    @Test
    fun restartCleanupKeepsReplacementFileReusingTheSentId() =
        runTest {
            val engine = duplicateReplyEngine()
            val replacement = storedDescriptor(DOC_ID, "other.bin", "application/octet-stream", BODY.size.toULong())
            stopAfterAcceptance(engine) { engine.replaceExternal("newer words", TARGET, listOf(replacement)) }

            restartAndReconcile(engine)

            val draft = checkNotNull(engine.currentDraft) { "the replacement file must stay" }
            assertEquals(listOf(replacement), draft.mediaAttachments)
        }

    /** When Android's own cleanup succeeds, the reply leaves no journal record behind. */
    @Test
    fun completedReplyCleanupLeavesNoJournalRecord() =
        runTest {
            val engine = duplicateReplyEngine()
            val journal = sendDuplicateReply(engine)

            assertNull(engine.currentDraft)
            assertTrue(journal.read(ACCOUNT_REF, GROUP_ID).isEmpty())
        }

    /** A draft holding one stored document under [storedTarget], with the caption "two copies". */
    private fun duplicateReplyEngine(storedTarget: String? = TARGET): FileBackedReplyEngine {
        val desc = storedDescriptor(DOC_ID, "spec.bin", "application/octet-stream", BODY.size.toULong())
        return FileBackedReplyEngine(draftContent("two copies", storedTarget, desc), mapOf(DOC_ID to BODY))
    }

    /**
     * Sends [DOC_ID] twice as a reply and leaves what a process stopped right after native acceptance would: the draft
     * as it was at admission, plus [afterAdmission]'s edit, and on disk only the record written before admission.
     */
    private suspend fun TestScope.stopAfterAcceptance(
        engine: FileBackedReplyEngine,
        afterAdmission: () -> Unit = {},
    ) {
        var writeAhead: AttachmentCollectionOperation? = null
        val journal =
            sendDuplicateReply(engine) { opened ->
                engine.onAdmitReply = {
                    writeAhead = opened.read(ACCOUNT_REF, GROUP_ID).singleOrNull()
                    engine.refuseDraftWrites = true
                    afterAdmission()
                }
            }
        val record = checkNotNull(writeAhead) { "the reply must be journaled before admission" }
        assertEquals(TARGET, record.sentCaption?.replyTarget)
        assertTrue(journal.write(record))
        engine.refuseDraftWrites = false
    }

    /**
     * Queues [DOC_ID] twice as a reply to [TARGET] and runs it through real admission, returning the chat's journal.
     */
    private suspend fun TestScope.sendDuplicateReply(
        engine: FileBackedReplyEngine,
        prepare: (AttachmentCollectionJournal) -> Unit = {},
    ): AttachmentCollectionJournal {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val state = replyAppState(dispatcher, engine.marmot)
        val journal = AttachmentCollectionJournal(state.appContext.noBackupFilesDir)
        prepare(journal)
        val controller = realAdmissionController(state)
        val pick = storedPick(DOC_ID, "spec.bin", "application/octet-stream", BODY.size.toLong())
        try {
            controller.retryMembers()
            val seeded =
                requireNotNull(controller.queueAttachments(listOf(pick, pick), "two copies", replyTarget = TARGET))
            requireNotNull(controller.retainedMediaUploads.get(seeded.key)).newTransferControl =
                ::fakeFileTransferControl
            controller.uploadQueued(seeded)
            joinMutations(state)
            awaitAttachmentCollectionJournal()
        } finally {
            finishMediaFixture(controller, state)
            Dispatchers.resetMain()
        }
        return journal
    }

    /** Opens a fresh app state over [engine]'s draft and settles the chat's journal as reopening it does. */
    private suspend fun TestScope.restartAndReconcile(engine: FileBackedReplyEngine) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val reopened = replyAppState(dispatcher, engine.marmot)
        val journal = AttachmentCollectionJournal(reopened.appContext.noBackupFilesDir)
        try {
            reopened.restoreCollectionOperations(ACCOUNT_REF, GROUP_ID, readable = { false }) {
                CollectionTokenStatus.ACCEPTED
            }
            awaitAttachmentCollectionJournal()
            reopened.restoreCollectionOperations(ACCOUNT_REF, GROUP_ID, readable = { false }) {
                CollectionTokenStatus.ACCEPTED
            }
            awaitAttachmentCollectionJournal()
            assertTrue("a settled reply leaves no record", journal.read(ACCOUNT_REF, GROUP_ID).isEmpty())
        } finally {
            finishMediaFixture(state = reopened)
            Dispatchers.resetMain()
        }
    }

    private companion object {
        val TARGET = "e6".repeat(32)
        val OTHER_TARGET = "a7".repeat(32)
        const val DOC_ID = "${DOCUMENT_ATTACHMENT_ID_PREFIX}shared-1"
        val BODY = ByteArray(1024) { 3 }
    }
}
