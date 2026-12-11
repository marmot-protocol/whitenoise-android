package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.runtime.derivedStateOf
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.audio.ConversationDictationController
import dev.ipf.whitenoise.android.audio.ConversationDictationDraftSnapshot
import dev.ipf.whitenoise.android.audio.ConversationDictationFollowUpCaptures
import dev.ipf.whitenoise.android.audio.ConversationDictationMode
import dev.ipf.whitenoise.android.audio.ConversationDictationPlatform
import dev.ipf.whitenoise.android.audio.ConversationDictationRecognitionListener
import dev.ipf.whitenoise.android.audio.ConversationDictationState
import dev.ipf.whitenoise.android.audio.ConversationDictationTarget
import dev.ipf.whitenoise.android.audio.ConversationDictationTimeoutHandle
import dev.ipf.whitenoise.android.audio.complete
import dev.ipf.whitenoise.android.audio.queueDictation
import dev.ipf.whitenoise.android.state.ComposerShortcut
import dev.ipf.whitenoise.android.state.ComposerToolbarSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import dev.ipf.whitenoise.android.audio.ConversationDictationRecognitionSession as Session

/** Dictate in a composer keeps adding recordings to the queue while earlier dictations are transcribed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationQueueAccessTest {
    @Test
    fun aChatKeepsQueueingFromItsComposerBeforeAndAfterItsRecordingIsPromoted() {
        val fixture = Fixture()
        val controller = fixture.controller

        // The first chat is still transcribing; the second chat queues and finishes a recording.
        assertTrue(controller.composerDictationOpen(ACCOUNT, BOB))
        assertTrue(controller.queueDictation(ACCOUNT, BOB, null))
        controller.paste()

        // Its next recording queues too, while the first chat is still transcribing.
        assertTrue(controller.composerDictationOpen(ACCOUNT, BOB))
        assertTrue(controller.composerToolbarOpen(ACCOUNT, BOB))
        assertTrue(controller.queueDictation(ACCOUNT, BOB, null))
        controller.paste()

        // Once the first chat delivers, the second chat's recording is being transcribed. Dictate stays open there.
        fixture.drafts[GROUP] = TextFieldValue("First", TextRange(5))
        controller.complete(fixture.target)
        assertTrue(controller.isOwnedBy(ACCOUNT, BOB))
        assertTrue(controller.composerDictationOpen(ACCOUNT, BOB))
        assertTrue(controller.composerToolbarOpen(ACCOUNT, BOB))
        assertTrue(controller.queueDictation(ACCOUNT, BOB, null))
        controller.paste()

        repeat(2) { controller.complete(requireNotNull(controller.state.target)) }
        assertEquals(BOB, controller.state.target?.groupIdHex)
        assertEquals(listOf(2L, 3L, 4L), fixture.platform.adopted)
        assertTrue(controller.followUpQueueEmpty())
    }

    @Test
    fun theChatBeingTranscribedQueuesFromItsComposer() {
        val controller = Fixture().controller

        assertTrue(controller.composerDictationOpen(ACCOUNT, GROUP))
        assertTrue(controller.composerToolbarOpen(ACCOUNT, GROUP))
        assertTrue(controller.queueDictation(ACCOUNT, GROUP, null))
    }

    @Test
    fun aLiveRecordingKeepsDictateClosedUntilItIsFinished() {
        val fixture = Fixture()
        val controller = fixture.controller
        controller.state = ConversationDictationState.Listening(1L, fixture.target, 0L)
        controller.finishRequested = false

        assertFalse(controller.composerDictationOpen(ACCOUNT, GROUP))
        assertFalse(controller.composerDictationOpen(ACCOUNT, BOB))
        assertFalse(controller.plusMenu(setOf(ComposerShortcut.Dictation), ACCOUNT, GROUP))
    }

    @Test
    fun dictateReopensWhenTheFinishedRecorderReleasesTheMicrophoneLater() {
        val fixture = Fixture()
        fixture.platform.closeLater = true
        val controller = fixture.controller
        val dictateOpen = derivedStateOf { controller.composerDictationOpen(ACCOUNT, BOB) }

        assertTrue(controller.queueDictation(ACCOUNT, BOB, null))
        controller.paste()
        assertFalse(dictateOpen.value)

        fixture.platform.closeRecorders()
        assertTrue(dictateOpen.value)
        assertTrue(controller.queueDictation(ACCOUNT, BOB, null))
    }

    @Test
    fun plusStaysOpenForDictationSafeActionsAndQueueableDictate() {
        val controller = Fixture().controller
        val menu = setOf(ComposerShortcut.Dictation, ComposerShortcut.Camera)

        assertTrue(controller.plusMenu(menu, ACCOUNT, GROUP))
        assertTrue(controller.plusMenu(menu, ACCOUNT, BOB))
        assertFalse(controller.plusMenu(setOf(ComposerShortcut.Camera), ACCOUNT, GROUP))
        assertTrue(controller.plusMenu(setOf(ComposerShortcut.Emoji), ACCOUNT, GROUP))
        assertTrue(controller.plusMenu(setOf(ComposerShortcut.Gallery), ACCOUNT, GROUP))
        assertTrue(controller.plusMenu(setOf(ComposerShortcut.Camera), ACCOUNT, GROUP, hasGifSearch = true))

        controller.finishRequested = false
        assertFalse(controller.plusMenu(menu, ACCOUNT, GROUP))
        assertTrue(controller.plusMenu(setOf(ComposerShortcut.Gallery, ComposerShortcut.Camera), ACCOUNT, GROUP))
    }

    @Test
    fun nonMicShortcutsStayUsableDuringDictationAndLockedDuringVoiceNote() {
        val dictating =
            ComposerToolbarBindings(
                settings = ComposerToolbarSettings(),
                shortcuts = emptyList(),
                attachmentActions = emptyMap(),
                transactionActive = true,
                draftEditsOpen = true,
            )
        assertTrue(dictating.usableDuringTransaction(ComposerShortcut.Dictation))
        assertTrue(dictating.usableDuringTransaction(ComposerShortcut.Agent))
        assertTrue(dictating.usableDuringTransaction(ComposerShortcut.SendingIdentity))
        assertTrue(dictating.usableDuringTransaction(ComposerShortcut.Emoji))
        assertTrue(dictating.usableDuringTransaction(ComposerShortcut.Gallery))
        assertTrue(dictating.usableDuringTransaction(ComposerShortcut.Files))
        assertTrue(dictating.usableDuringTransaction(ComposerShortcut.Sticker))
        assertTrue(dictating.usableDuringTransaction(ComposerShortcut.Location))
        assertTrue(dictating.usableDuringTransaction(ComposerShortcut.Person))
        assertTrue(dictating.usableDuringTransaction(ComposerShortcut.Contact))
        assertTrue(dictating.usableDuringTransaction(ComposerShortcut.Poll))
        assertFalse(dictating.usableDuringTransaction(ComposerShortcut.Camera))
        assertFalse(dictating.usableDuringTransaction(ComposerShortcut.VoiceNote))
        assertFalse(dictating.usableDuringTransaction(ComposerShortcut.Translate))

        val voiceNote = dictating.copy(draftEditsOpen = false)
        assertFalse(voiceNote.usableDuringTransaction(ComposerShortcut.Dictation))
        assertFalse(voiceNote.usableDuringTransaction(ComposerShortcut.Agent))
        assertFalse(voiceNote.usableDuringTransaction(ComposerShortcut.Gallery))
        assertFalse(voiceNote.usableDuringTransaction(ComposerShortcut.Emoji))
        assertTrue(voiceNote.usableDuringTransaction(ComposerShortcut.Paste))
    }

    private fun ConversationDictationController.followUpQueueEmpty() = followUp.queue.isEmpty()

    private class Fixture {
        val platform = FakePlatform()
        val drafts = mutableMapOf<String, TextFieldValue>()
        val target = ConversationDictationTarget(ACCOUNT, GROUP, TextFieldValue(), 0L, ConversationDictationMode.InApp)
        val controller =
            ConversationDictationController(
                platform = platform,
                readDraft = { _, group -> ConversationDictationDraftSnapshot(drafts[group] ?: TextFieldValue(), 0L) },
                writeDraft = { _, group, _, value ->
                    drafts[group] = value
                    0L
                },
                providerDisclosureAccepted = { true },
                markProviderDisclosureAccepted = {},
                scheduleTimeout = { _, _ -> ConversationDictationTimeoutHandle {} },
                targetAvailable = { _, _ -> true },
            ).apply {
                nextSessionId = 1L
                state = ConversationDictationState.Processing(1L, target)
                finishRequested = true
                foregroundMicrophoneRequired = false
            }
    }

    private class FakePlatform : ConversationDictationPlatform {
        val open = mutableSetOf<Long>()
        val adopted = mutableListOf<Long>()
        var closeLater = false
        private val closing = mutableListOf<() -> Unit>()

        fun closeRecorders() {
            val closures = closing.toList()
            closing.clear()
            closures.forEach { it() }
        }

        override fun hasRecordAudioPermission() = true

        override fun recognitionAvailable() = true

        override fun followUpCaptureSupported() = true

        override fun followUpCaptures() =
            object : ConversationDictationFollowUpCaptures {
                override fun beginFollowUp(sessionId: Long): Boolean = open.add(sessionId)

                override fun finishFollowUp(
                    sessionId: Long,
                    onClosed: () -> Unit,
                ): Boolean {
                    if (closeLater) closing += onClosed else onClosed()
                    return sessionId in open
                }

                override fun discardFollowUp(
                    sessionId: Long,
                    onClosed: () -> Unit,
                ): Boolean = open.remove(sessionId).also { onClosed() }

                override fun adoptFollowUp(sessionId: Long): Boolean {
                    adopted += sessionId
                    return open.remove(sessionId)
                }
            }

        override fun callerAudioHasPending() = true

        override fun createSession(listener: ConversationDictationRecognitionListener): Session =
            object : Session {
                override fun usesCallerAudioCapture() = true

                override fun start() = Unit

                override fun stop() = Unit

                override fun cancel() = Unit

                override fun destroy() = Unit
            }
    }

    private companion object {
        const val ACCOUNT = "account"
        const val GROUP = "group"
        const val BOB = "bob"
    }
}
