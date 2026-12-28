package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerTextState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Hold the first mention read so a second tap must wait for that draft's result. */
class AgentQuestionPickConcurrencyTest {
    /** A send or edit retires both taps, even if the original text is typed again. */
    @Test
    fun queuedAnswersNeverReviveASentOrEditedDraft() =
        runTest {
            for (send in listOf(true, false)) {
                val editor = ComposerTextState(TextFieldValue("existing"))
                val saved = mutableListOf<String>()
                val draft = AgentAnswerDraft(editor) { value, _ -> saved += value.text }
                val read = CompletableDeferred<Boolean>()
                val recipient = AgentAnswerRecipient("npub1agent") { read.await() }
                val taps =
                    listOf("Yes", "Later").map { label ->
                        launch(start = CoroutineStart.UNDISPATCHED) { draft.insert(label, recipient) }
                    }
                if (send) {
                    assertTrue(editor.clearAccepted(editor.acceptanceToken()))
                } else {
                    editor.updateValueFromUser(TextFieldValue("changed"))
                    editor.updateValueFromUser(TextFieldValue("existing"))
                }
                read.complete(false)
                taps.forEach { it.join() }
                assertTrue(saved.isEmpty())
                assertEquals(if (send) "" else "existing", editor.valueState.value.text)
                draft.insert("New", recipient)
                assertEquals(if (send) "@npub1agent New" else "@npub1agent existing\nNew", saved.single())
            }
        }

    /** A system share can update the stored draft before the editor sees its new text. */
    @Test
    fun externalWriteRetiresInFlightAndQueuedAnswersBeforeRecomposition() =
        runTest {
            var revision = 1L
            val editor =
                ComposerTextState(
                    TextFieldValue("typed"),
                    captureAnswerDraft = {
                        val original = revision
                        return@ComposerTextState { revision == original }
                    },
                )
            val saved = mutableListOf<String>()
            val draft = AgentAnswerDraft(editor) { value, _ -> saved += value.text }
            val read = CompletableDeferred<Boolean>()
            val recipient = AgentAnswerRecipient("npub1agent") { read.await() }
            val first = launch(start = CoroutineStart.UNDISPATCHED) { draft.insert("One", recipient) }
            val second = launch(start = CoroutineStart.UNDISPATCHED) { draft.insert("Two", recipient) }
            revision++
            read.complete(false)
            first.join()
            second.join()
            assertTrue(saved.isEmpty())
            assertEquals("typed", editor.valueState.value.text)
            assertFalse(editor.agentAnswerPending)
        }

    /** Closing the chat cancels the lookup and any queued taps, leaving Send available on return. */
    @Test
    fun cancellingOneTapKeepsSendBlockedUntilTheLastLookupEnds() =
        runTest {
            val editor = ComposerTextState(TextFieldValue("existing"))
            val draft = AgentAnswerDraft(editor) { _, _ -> error("Cancelled insert saved a draft") }
            val lookup = CompletableDeferred<Boolean>()
            val recipient = AgentAnswerRecipient("npub1agent") { lookup.await() }
            val first = launch(start = CoroutineStart.UNDISPATCHED) { draft.insert("One", recipient) }
            val next = launch(start = CoroutineStart.UNDISPATCHED) { draft.insert("Two", recipient) }
            first.cancel()
            first.join()
            assertTrue(editor.agentAnswerPending)
            next.cancel()
            next.join()
            assertFalse(editor.agentAnswerPending)
        }

    /** A tap from this same batch may append to the draft saved by its predecessor. */
    @Test
    fun consecutiveTapsOnTheSameDraftKeepTheirOrder() =
        runTest {
            val editor = ComposerTextState(TextFieldValue("existing"))
            val saved = mutableListOf<String>()
            val draft = AgentAnswerDraft(editor) { value, _ -> saved += value.text }
            val read = CompletableDeferred<Unit>()
            val recipient =
                AgentAnswerRecipient("npub1agent") { text ->
                    read.await()
                    text.startsWith("@npub1agent ")
                }
            val taps =
                listOf("Yes", "Later").map { label ->
                    launch(start = CoroutineStart.UNDISPATCHED) { draft.insert(label, recipient) }
                }
            assertTrue(saved.isEmpty())
            read.complete(Unit)
            taps.forEach { it.join() }
            val first = "@npub1agent existing\nYes"
            assertEquals(listOf(first, "$first\nLater"), saved)
        }
}
