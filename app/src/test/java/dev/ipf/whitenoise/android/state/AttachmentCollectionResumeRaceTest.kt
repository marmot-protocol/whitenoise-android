package dev.ipf.whitenoise.android.state

import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.ui.conversation.CollectionTokenStatus
import dev.ipf.whitenoise.android.ui.conversation.ConversationMediaSender
import dev.ipf.whitenoise.android.ui.conversation.awaitUntil
import dev.ipf.whitenoise.android.ui.conversation.resumeCollection
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private typealias ResumeScenario = suspend TestScope.(RaceFixture, ConversationMediaSender, TimelineMessage) -> Unit

/** A failed timeline row can survive both its upload and the token it started with. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@OptIn(ExperimentalCoroutinesApi::class)
class AttachmentCollectionResumeRaceTest {
    /** Delete joins the commit queue behind the caption move, before either can cancel the failed row. */
    @Test
    fun deleteBehindHandoverNeverUploadsTheDiscardedFile() =
        withPausedFiles { fixture, sender, failed ->
            val server = fixture.server
            server.rejects.clear()
            val previous = server.attempts.toList()
            fixture.state.withGroupCommitLock(fixture.account, fixture.group) {
                sender.resumeCollection(requireNotNull(fixture.operation).id) { CollectionTokenStatus.NOT_ACCEPTED }
                awaitUntil("the handover to the first document") { fixture.operation?.captionHandover != null }
                settleSend()
                val delete = launch(start = CoroutineStart.UNDISPATCHED) { sender.controller.discardFailedSend(failed) }
                assertTrue(delete.isActive)
            }
            awaitUntil("the remaining send to settle") { fixture.operation == null }
            assertEquals(previous + "note-1.txt", server.attempts.toList())
            assertEquals(listOf<String?>(CAPTION), server.publishes)
        }

    /** The live collection owns the draft even when its carrier's bytes have already been evicted. */
    @Test
    fun evictionBeforeResumePreservesCaptionAndClearsItsDraft() =
        withPausedFiles { fixture, sender, failed ->
            sender.controller.retainedMediaUploads.remove(failed.id)
            fixture.server.rejects.clear()
            sender.resumeCollection(requireNotNull(fixture.operation).id) { CollectionTokenStatus.NOT_ACCEPTED }
            awaitUntil("both documents sent") { fixture.operation == null }
            assertEquals(listOf(CAPTION, null), fixture.server.publishes)
            assertEquals(null, fixture.state.draftFor(fixture.account, fixture.group))
        }

    /** An edit made after Resume must not replace the old caption or be consumed with it. */
    @Test
    fun removingTheUploadDuringResumePreservesTheNewDraft() =
        withPausedFiles { fixture, sender, failed ->
            fixture.server.rejects.clear()
            sender.resumeCollection(requireNotNull(fixture.operation).id) { CollectionTokenStatus.NOT_ACCEPTED }
            sender.controller.retainedMediaUploads.remove(failed.id)
            fixture.state.setDraft(fixture.account, fixture.group, TextFieldValue("new text"))
            awaitUntil("both documents sent") { fixture.operation == null }
            assertEquals(listOf(CAPTION, null), fixture.server.publishes)
            assertEquals("new text", fixture.state.draftFor(fixture.account, fixture.group))
        }

    /** Fail both uploads and switch away and back, leaving the caption on the second failed row. */
    private fun withPausedFiles(block: ResumeScenario) =
        withRaceServer { fixture ->
            val state = fixture.state
            state.setDraft(fixture.account, fixture.group, TextFieldValue(CAPTION))
            fixture.server.rejects += setOf("note-1.txt", "note-2.txt")
            fixture.send(fixture.filesOnDisk(2), CAPTION)
            awaitUntil("both files failed") { fixture.operation?.failedChunks?.size == 2 }
            state.switchMediaSessionForTest("other-account")
            state.switchMediaSessionForTest(fixture.account)
            awaitUntil("paused") { fixture.operation?.paused == true }
            val journal = encodeCollectionOperation(requireNotNull(fixture.operation), withUris = true)
            assertFalse(journal.decodeToString().contains(CAPTION))
            val reopened = fixture.server.openController(state)
            try {
                reopened.retryMembers()
                val sender = ConversationMediaSender(state, reopened, state.appContext, fileBackedLimits = { null }) {}
                assertEquals(CAPTION, state.draftFor(fixture.account, fixture.group))
                block(fixture, sender, requireNotNull(fixture.failedMessage(1)))
            } finally {
                reopened.onCleared()
            }
        }

    private companion object {
        const val CAPTION = "invoice for April"
    }
}
