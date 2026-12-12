package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import dev.ipf.whitenoise.android.audio.ConversationDictationRecognitionSession as RecognitionSession

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationFollowUpTest {
    @Test
    fun followUpRecordsWithoutARecognizerAndUsesTheDraftAfterFirstDelivery() =
        with(Fixture()) {
            assertTrue(controller.continueDictation())
            assertEquals(1, platform.captures)
            assertEquals(0, platform.recognizers)

            controller.paste()
            draft = TextFieldValue("First part", TextRange(0))
            controller.complete(target)

            assertEquals(1, platform.recognizers)
            val capturedDraft = requireNotNull(controller.state.target).capturedDraft
            assertEquals(TextRange(0), capturedDraft.selection)
            assertEquals("First part", capturedDraft.text)
            assertNull(controller.followUp.pending)
        }

    @Test
    fun cancelWaitsForNativeClosureBeforeAReplacementRecorderOpens() =
        with(Fixture()) {
            assertTrue(controller.continueDictation())
            controller.cancel()
            assertFalse(controller.continueDictation())
            assertEquals(1, platform.captures)

            platform.discardedCaptureClosed()
            assertTrue(controller.continueDictation())
            assertEquals(2, platform.captures)
            assertTrue(controller.completionActionsEnabled)
        }

    @Test
    fun cancelDiscardsFollowUpWhilePreservingFailedPredecessor() =
        with(Fixture()) {
            assertTrue(controller.continueDictation())
            val failed = ConversationDictationState.Failed(1L, target, ConversationDictationFailure.TimedOut)
            controller.state = failed
            controller.cancel()

            assertSame(failed, controller.state)
            assertNull(controller.followUp.pending)
            assertEquals(0, platform.recognizers)
        }

    @Test
    fun anotherChatRecordsWhileTheFirstIsTranscribedAndLandsInItsOwnDraft() =
        with(Fixture()) {
            drafts["bob"] = TextFieldValue("Hi Bob ", TextRange(7))
            assertTrue(controller.canQueueDictation("account", "bob"))
            assertTrue(controller.queueDictation("account", "bob", "reply-to-bob"))
            assertTrue(controller.followUpRecordingFor("account", "bob"))
            assertFalse(controller.followUpRecordingFor("account", "group"))
            assertEquals(0, platform.recognizers)

            controller.send()
            controller.complete(target)

            val promoted = requireNotNull(controller.state.target)
            assertEquals("bob", promoted.groupIdHex)
            assertEquals("Hi Bob ", promoted.capturedDraft.text)
            assertEquals("reply-to-bob", promoted.replyToMessageIdHex)
            assertEquals(ConversationDictationDeliveryMode.SendOnFinish, controller.requestedDeliveryMode)
            assertEquals(listOf(2L), platform.adopted)
            assertEquals(1, platform.recognizers)
        }

    @Test
    fun recordingsFromSeveralChatsArePromotedInTheOrderTheyWereMade() =
        with(Fixture()) {
            assertTrue(controller.queueDictation("account", "bob", null))
            assertFalse(controller.canQueueDictation("account", "carol"))
            controller.send()
            queuePaste("carol")
            continuePaste()
            assertEquals(listOf("bob", "carol", "group"), controller.followUp.queue.map { it.target.groupIdHex })

            controller.complete(target)
            assertEquals("bob", controller.state.target?.groupIdHex)
            assertEquals(ConversationDictationDeliveryMode.SendOnFinish, controller.requestedDeliveryMode)

            completeCurrent()
            assertEquals("carol", controller.state.target?.groupIdHex)
            assertEquals(ConversationDictationDeliveryMode.PasteIntoDraft, controller.requestedDeliveryMode)

            completeCurrent()
            assertEquals("group", controller.state.target?.groupIdHex)
            assertEquals(listOf(2L, 3L, 4L), platform.adopted)
            assertTrue(controller.followUp.queue.isEmpty())
        }

    @Test
    fun theQueueIsBounded() =
        with(Fixture()) {
            repeat(ConversationDictationFollowUpOwner.MAX_QUEUED) { queuePaste("chat$it") }
            assertFalse(controller.canQueueDictation("account", "another"))
            assertFalse(controller.queueDictation("account", "another", null))
        }

    @Test
    fun anUndeliveredDictationBlocksOnlyAQueuedSendInItsOwnChat() =
        with(Fixture()) {
            listOf("bob", "group").forEach { group ->
                assertTrue(controller.queueDictation("account", group, null))
                controller.send()
            }
            controller.cancelSession()
            assertEquals("bob", controller.state.target?.groupIdHex)
            assertFalse(controller.followUpSendBlocked(requireNotNull(controller.state.sessionId)))

            completeCurrent()
            assertEquals("group", controller.state.target?.groupIdHex)
            assertTrue(controller.followUpSendBlocked(requireNotNull(controller.state.sessionId)))
        }

    @Test
    fun aDeliveredSendConsumesTheReplyOnlyInItsOwnChat() =
        with(Fixture()) {
            startReplySend("a1")
            continuePaste()
            queuePaste("bob", "b1")

            completeCurrent()
            assertEquals("group", controller.state.target?.groupIdHex)
            assertNull(controller.state.target?.replyToMessageIdHex)
            completeCurrent()
            assertEquals("bob", controller.state.target?.groupIdHex)
            assertEquals("b1", controller.state.target?.replyToMessageIdHex)
        }

    @Test
    fun continuingInTheActiveChatAndQueueingANewReplyKeepTheirDestinations() =
        with(Fixture()) {
            val first = startReplySend("a1")
            queuePaste("bob", "b1")
            continuePaste()

            controller.complete(first)
            assertEquals("bob", controller.state.target?.groupIdHex)
            queuePaste("group", "a2")
            completeCurrent()
            assertEquals("group", controller.state.target?.groupIdHex)
            assertNull(controller.state.target?.replyToMessageIdHex)
            completeCurrent()
            assertEquals("a2", controller.state.target?.replyToMessageIdHex)
        }

    @Test
    fun removingAChatDropsOnlyItsWaitingRecordings() =
        with(Fixture()) {
            queuePaste("bob")
            queuePaste("carol")

            removed += "bob"
            controller.onTargetRemoved("account", "bob")

            assertEquals(listOf("carol"), controller.followUp.queue.map { it.target.groupIdHex })
            assertEquals(listOf(2L), platform.discarded)
            platform.discardedCaptureClosed()
            controller.complete(target)
            assertEquals("carol", controller.state.target?.groupIdHex)
        }

    @Test
    fun removingTheDrainingChatDoesNotDropLaterRecordingsForAnotherChat() =
        with(Fixture()) {
            repeat(2) { queuePaste("bob") }
            failedDraftReads += "bob"
            controller.onTargetRemoved("account", "group")

            assertEquals("bob", controller.state.target?.groupIdHex)
            assertEquals(listOf(2L), platform.discarded)
            assertEquals(listOf(3L), platform.adopted)
        }

    @Test
    fun anUnavailableChatCannotQueue() =
        with(Fixture()) {
            removed += "bob"
            assertFalse(controller.canQueueDictation("account", "bob"))
            assertFalse(controller.queueDictation("account", "bob", null))
        }

    @Test
    fun aHeldGestureFollowsItsRecordingThroughPromotion() =
        with(Fixture()) {
            assertTrue(controller.queueDictation("account", "bob", null))
            val gesture = controller.gestureSessionId
            assertEquals(2L, gesture)
            controller.complete(target)

            assertEquals("bob", controller.state.target?.groupIdHex)
            assertEquals(gesture, controller.gestureSessionId)
            assertTrue(controller.captureInProgress)
        }

    private class Fixture {
        val platform = FakePlatform()
        val drafts = mutableMapOf<String, TextFieldValue>()
        val removed = mutableSetOf<String>()
        val failedDraftReads = mutableSetOf<String>()
        var draft: TextFieldValue
            get() = drafts["group"] ?: TextFieldValue()
            set(value) {
                drafts["group"] = value
            }
        val target =
            ConversationDictationTarget("account", "group", TextFieldValue(), 0L, ConversationDictationMode.InApp)
        val controller =
            ConversationDictationController(
                platform = platform,
                readDraft = { _, group ->
                    check(!failedDraftReads.remove(group))
                    ConversationDictationDraftSnapshot(drafts[group] ?: TextFieldValue(), 0L)
                },
                writeDraft = { _, group, _, value ->
                    drafts[group] = value
                    0L
                },
                providerDisclosureAccepted = { true },
                markProviderDisclosureAccepted = {},
                scheduleTimeout = { _, _ -> ConversationDictationTimeoutHandle {} },
                targetAvailable = { _, group -> group !in removed },
            ).apply {
                nextSessionId = 1L
                state = ConversationDictationState.Processing(1L, target)
                finishRequested = true
                foregroundMicrophoneRequired = false
            }

        fun queuePaste(
            group: String,
            replyId: String? = null,
        ) {
            assertTrue(controller.queueDictation("account", group, replyId))
            controller.paste()
        }

        fun continuePaste() {
            assertTrue(controller.continueDictation())
            controller.paste()
        }

        fun completeCurrent() = controller.complete(requireNotNull(controller.state.target))

        fun startReplySend(replyId: String): ConversationDictationTarget {
            val replyTarget = target.copy(replyToMessageIdHex = replyId)
            controller.state = ConversationDictationState.Processing(1L, replyTarget)
            controller.completion.intent.choose(ConversationDictationDeliveryMode.SendOnFinish)
            return replyTarget
        }
    }

    private class FakePlatform : ConversationDictationPlatform {
        var captures = 0
        var recognizers = 0
        val open = mutableSetOf<Long>()
        val discarded = mutableListOf<Long>()
        val adopted = mutableListOf<Long>()
        lateinit var discardedCaptureClosed: () -> Unit

        override fun hasRecordAudioPermission() = true

        override fun recognitionAvailable() = true

        override fun followUpCaptureSupported() = true

        override fun followUpCaptures() =
            object : ConversationDictationFollowUpCaptures {
                override fun beginFollowUp(sessionId: Long): Boolean {
                    captures++
                    open += sessionId
                    return true
                }

                override fun finishFollowUp(
                    sessionId: Long,
                    onClosed: () -> Unit,
                ): Boolean {
                    onClosed()
                    return sessionId in open
                }

                override fun discardFollowUp(
                    sessionId: Long,
                    onClosed: () -> Unit,
                ): Boolean {
                    if (!open.remove(sessionId)) return false
                    discarded += sessionId
                    discardedCaptureClosed = onClosed
                    return true
                }

                override fun adoptFollowUp(sessionId: Long): Boolean {
                    adopted += sessionId
                    return open.remove(sessionId)
                }
            }

        override fun callerAudioHasPending() = true

        override fun createSession(listener: ConversationDictationRecognitionListener): RecognitionSession {
            recognizers++
            return object : RecognitionSession {
                override fun usesCallerAudioCapture() = true

                override fun start() = Unit

                override fun stop() = Unit

                override fun cancel() = Unit

                override fun destroy() = Unit
            }
        }
    }
}
