package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.GROUP_ID
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.TARGET_REF
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.appState
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.controller
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.native
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Delete for everyone re-checks the capability before it hides the message or reaches MDK, and hides the message
 * only while MDK's delete can still succeed: a failed or cancelled delete shows the message again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ConversationDeleteForEveryoneTest {
    private val deletes = CopyOnWriteArrayList<List<Any?>>()
    private var nativeDelete: (ConversationController) -> Unit = {}
    private lateinit var conversation: ConversationController
    private lateinit var state: WhiteNoiseAppState

    /** A member who is not an admin cannot delete someone else's message: nothing is hidden and MDK is never asked. */
    @Test
    fun unauthorizedDeleteChangesNothingAndNeverReachesMdk() =
        runTest {
            val controller = open()
            controller.applyGroupStateForTest(controller.group.copy(admins = emptyList()))

            val result = controller.deleteMessageResult(received(), presentFailure = false)

            assertTrue("${result.exceptionOrNull()}", result.exceptionOrNull() is SecurityException)
            assertEquals(emptySet<String>(), controller.deletedMessageIds)
            assertEquals(emptyList<List<Any?>>(), deletes)
        }

    /** An admin's delete hides the message while MDK deletes it and keeps it hidden once MDK succeeds. */
    @Test
    fun authorizedDeleteHidesTheMessageWhileMdkDeletesIt() =
        runTest {
            val controller = open()
            var hiddenDuringDelete = false
            nativeDelete = { hiddenDuringDelete = MESSAGE in it.deletedMessageIds }

            val result = controller.deleteMessageResult(received(), presentFailure = false)

            assertTrue(result.isSuccess)
            assertTrue("the message was not hidden while MDK deleted it", hiddenDuringDelete)
            assertEquals(setOf(MESSAGE), controller.deletedMessageIds)
            assertEquals(listOf(listOf(TARGET_REF, GROUP_ID, MESSAGE)), deletes)
        }

    /** A delete MDK rejects shows the message again and returns MDK's failure without a toast of its own. */
    @Test
    fun failedDeleteShowsTheMessageAgain() =
        runTest {
            val controller = open()
            val rejection = IllegalStateException("relay refused")
            nativeDelete = { throw rejection }

            val result = controller.deleteMessageResult(received(), presentFailure = false)

            assertEquals(rejection.message, result.exceptionOrNull()?.message)
            assertEquals(emptySet<String>(), controller.deletedMessageIds)
            assertNull(state.toast)
        }

    /** A delete cancelled inside MDK shows the message again before the cancellation reaches the caller. */
    @Test
    fun cancelledDeleteShowsTheMessageAgainAndStaysCancelled() =
        runTest {
            val controller = open()
            nativeDelete = { throw CancellationException("screen left") }

            val failure = runCatching { controller.deleteMessageResult(received(), presentFailure = false) }

            assertTrue("${failure.exceptionOrNull()}", failure.exceptionOrNull() is CancellationException)
            assertEquals(emptySet<String>(), controller.deletedMessageIds)
        }

    /** Opens the fixture group as its admin, on a runtime that answers only MDK's message delete. */
    private suspend fun open(): ConversationController {
        val engine =
            native { name, args ->
                if (name != "deleteMessage") throw UnsupportedOperationException("Unused native test call: $name")
                deletes += args.toList().filterNot { it is kotlin.coroutines.Continuation<*> }
                nativeDelete(conversation)
            }
        state = appState(engine)
        conversation = controller(state)
        return conversation
    }

    private companion object {
        val MESSAGE = "d5".repeat(32)

        /** A delivered chat message from another member. */
        fun received() =
            AppMessageRecordFfi(
                messageIdHex = MESSAGE,
                invalidated = false,
                direction = "received",
                groupIdHex = GROUP_ID,
                sender = "f6".repeat(32),
                plaintext = "Original",
                contentTokens =
                    MarkdownDocumentFfi(truncated = false, blocks = emptyList(), blankLinesBefore = ByteArray(0)),
                kind = 9uL,
                tags = emptyList(),
                sourceEpoch = 1uL,
                retentionSeconds = null,
                retentionExpiresAt = null,
                recordedAt = 1uL,
                receivedAt = 1uL,
                sticker = null,
            )
    }
}
