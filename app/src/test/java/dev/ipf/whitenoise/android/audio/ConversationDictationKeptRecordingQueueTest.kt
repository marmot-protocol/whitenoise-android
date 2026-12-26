package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.audio.ConversationDictationController.Companion.MAX_PARKED_RECOVERIES
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A recording that could not be transcribed while another dictation already waits for its turn. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationKeptRecordingQueueTest : ConversationDictationControllerHarness() {
    /** The next dictation takes the controller at once, and the person still hears about the failed one. */
    @Test
    fun aFailureWithAnotherDictationQueuedIsMentionedOnce() {
        val mentioned = mutableListOf<String>()
        val f = queueFixture(onRecoveryElsewhere = { mentioned.add(it.groupIdHex) })
        f.controller.onShellLanded(CHAT_LIST)

        failWith(f, GROUP) { f.queue(OTHER_GROUP) }

        assertTrue(f.controller.hasParkedComposerAudio(ACCOUNT, GROUP))
        assertEquals(OTHER_GROUP, f.activeChat)
        f.controller.onAppForegrounded()
        assertEquals(listOf(GROUP), mentioned)
    }

    /** Behind another app nobody can read it, so every chat with an unmentioned recording is named on the return. */
    @Test
    fun failuresBehindAnotherAppAreMentionedOnTheReturn() {
        var inFront = false
        val mentioned = mutableListOf<String>()
        val f =
            queueFixture { target ->
                inFront.also { if (it) mentioned += target.groupIdHex }
            }
        failWith(f, GROUP) { f.queue(OTHER_GROUP) }
        f.failActive()
        assertEquals(emptyList<String>(), mentioned)

        inFront = true
        repeat(2) {
            f.controller.onAppForegrounded()
            f.controller.onShellLanded(CHAT_LIST)
        }

        assertEquals(listOf(GROUP, OTHER_GROUP), mentioned)
    }

    /** Until the app has settled on a screen it is not known who still has to hear about which recording. */
    @Test
    fun theLandingDecidesWhichRecordingsAreMentioned() {
        val mentioned = mutableListOf<String>()
        val f = queueFixture(onRecoveryElsewhere = { mentioned.add(it.groupIdHex) })
        failWith(f, GROUP) { f.queue(OTHER_GROUP) }
        f.failActive()
        f.controller.onAppForegrounded()
        assertEquals("the app is still on its way", emptyList<String>(), mentioned)

        f.controller.onShellLanded(ORIGIN_CHAT)
        f.controller.onRecoverySeen(f.offeredIn(GROUP))
        f.controller.onShellLanded(null)
        f.controller.onShellLanded(CHAT_LIST)

        assertEquals("its own chat shows the recording", listOf(OTHER_GROUP), mentioned)
    }

    /** While a search, chat info or another page takes the composer's place, nobody sees that its recording waits. */
    @Test
    fun itsOwnChatWithoutTheComposerKeepsTheNoticeForTheNextScreen() {
        val mentioned = mutableListOf<String>()
        val f = queueFixture(onRecoveryElsewhere = { mentioned.add(it.groupIdHex) })
        failWith(f, GROUP) {}

        f.controller.onShellLanded(ORIGIN_CHAT)
        assertEquals("not over the chat itself", emptyList<String>(), mentioned)
        f.controller.onShellLanded(CHAT_LIST)
        f.controller.onShellLanded(CHAT_LIST)

        assertEquals(listOf(GROUP), mentioned)
    }

    /** A late report from a chat that is no longer in front proves nothing, and neither does one of another chat. */
    @Test
    fun onlyTheChatInFrontCanReportItsRecordingAsSeen() {
        var readable = false
        val mentioned = mutableListOf<String>()
        val f =
            queueFixture { target ->
                readable.also { if (it) mentioned += target.groupIdHex }
            }
        failWith(f, GROUP) { f.queue(OTHER_GROUP) }
        f.failActive()

        f.controller.onRecoverySeen(f.offeredIn(GROUP))
        f.controller.onShellLanded(ORIGIN_CHAT)
        f.controller.onRecoverySeen(f.offeredIn(OTHER_GROUP))
        readable = true
        f.controller.onShellLanded(CHAT_LIST)

        assertEquals(listOf(GROUP, OTHER_GROUP), mentioned)
    }

    /** Two recordings can wait in one chat, and its composer shows only the card of the newer one. */
    @Test
    fun aRecordingIsNotSeenBecauseAnotherOneOfItsChatIs() {
        val mentioned = mutableListOf<String>()
        val f = queueFixture(onRecoveryElsewhere = { mentioned.add(it.groupIdHex) })
        failWith(f, GROUP) {}
        failWith(f, GROUP) {}

        f.controller.onShellLanded(ORIGIN_CHAT)
        f.controller.onRecoverySeen(f.offeredIn(GROUP))
        f.controller.onShellLanded(CHAT_LIST)

        assertEquals("the older one is still to be mentioned", listOf(GROUP), mentioned)
    }

    /** A recording that was discarded in the meantime is no longer worth a notice. */
    @Test
    fun aRecordingThatIsGoneIsNotMentioned() {
        var inFront = false
        val mentioned = mutableListOf<String>()
        val f =
            queueFixture { target ->
                inFront.also { if (it) mentioned += target.groupIdHex }
            }
        failWith(f, GROUP) { f.queue(OTHER_GROUP) }
        f.controller.discardComposerAudio(f.controller.composerAccess(ACCOUNT, GROUP))

        inFront = true
        f.controller.onShellLanded(CHAT_LIST)

        assertEquals(emptyList<String>(), mentioned)
    }

    /** With every place taken, Retry on an older recording still runs, and the queued dictation follows it. */
    @Test
    fun retryOnAnOlderRecordingRunsBeforeTheQueuedDictation() {
        val f = fullFixtureWithQueuedSend()
        val oldest = f.controller.composerAccess(ACCOUNT, CHATS.first())
        assertTrue(f.controller.canRetryComposerAudio(oldest))

        f.controller.retryComposerAudio(oldest)

        assertEquals(CHATS.first(), f.activeChat)
        assertTrue(f.controller.state is ConversationDictationState.Starting)
        assertEquals(CHATS.drop(1), f.setAsideChats)
        assertEquals(1, f.queued.size)
        assertEquals(0, f.platform.parkedAudioDiscards)

        f.scheduler.advanceBy(500L)
        f.platform.pendingCallerAudio = false
        f.platform.listener.onResult("oldest words")

        assertEquals("oldest words", f.drafts.getValue(ACCOUNT to CHATS.first()).text)
        assertEquals(CHATS.last(), f.activeChat)
        assertEquals(
            "a Send behind a dictation that did not arrive keeps its text for review",
            f.controller.state.sessionId,
            f.controller.followUp.blockedSendSessionId,
        )
    }

    /** Discarding an older recording frees the place the failed one needs, so the queued dictation goes on. */
    @Test
    fun discardingAnOlderRecordingLetsTheQueuedDictationGoOn() {
        val f = fullFixtureWithQueuedSend()

        f.controller.discardComposerAudio(f.controller.composerAccess(ACCOUNT, CHATS.first()))

        assertEquals(CHATS.drop(1), f.setAsideChats)
        assertEquals(CHATS.last(), f.activeChat)
        assertTrue(f.controller.state is ConversationDictationState.Starting)
        assertTrue(f.queued.isEmpty())
    }

    /** App Lock closes the microphone of a queued recording too, and keeps what was said. */
    @Test
    fun appLockSealsAQueuedRecording() {
        val f = queueFixture()
        failWith(f, GROUP) {}
        f.controller.requestFreshComposerStart(ACCOUNT, OTHER_GROUP, TextFieldValue(""), null)
        f.scheduler.advanceBy(500L)
        f.platform.pendingCallerAudio = true
        f.platform.listener.onReady()
        f.controller.paste()
        assertTrue(f.controller.queueDictation(ACCOUNT, GROUP, null))

        f.controller.onAppLocked()

        val waiting = f.queued.single()
        assertEquals(ConversationDictationFollowUpOwner.Phase.Sealed, waiting.phase)
        assertEquals("the chosen Paste goes on", OTHER_GROUP, f.activeChat)
        assertEquals(listOf(GROUP), f.setAsideChats)
    }

    /** Four recordings set aside, a fifth that just failed and a Send for its chat that waits behind it. */
    private fun fullFixtureWithQueuedSend(): Fixture {
        val f = queueFixture()
        CHATS.dropLast(1).forEach { chat -> failWith(f, chat) {} }
        failWith(f, CHATS.last()) { f.queue(CHATS.last(), send = true) }
        assertEquals(MAX_PARKED_RECOVERIES, f.setAsideChats.size)
        assertTrue(f.controller.state is ConversationDictationState.Failed)
        assertEquals(1, f.queued.size)
        return f
    }

    /** Dictates into [chat] without any recognized word, running [meanwhile] once the microphone is closed. */
    private fun failWith(
        f: Fixture,
        chat: String,
        meanwhile: () -> Unit,
    ) {
        f.controller.requestFreshComposerStart(ACCOUNT, chat, TextFieldValue(""), null)
        f.scheduler.advanceBy(500L)
        assertEquals(chat, f.activeChat)
        f.platform.pendingCallerAudio = true
        f.platform.listener.onReady()
        f.controller.paste()
        meanwhile()
        f.failActive()
    }

    /** Ends the active dictation's whole retry budget without a match. */
    private fun Fixture.failActive() {
        val session = controller.state.sessionId
        repeat(MAX_ATTEMPTS) {
            if (controller.state.sessionId != session || controller.state is ConversationDictationState.Failed) return
            if (controller.state is ConversationDictationState.Starting) scheduler.advanceBy(500L)
            platform.session.callerAudioFinalChunk = true
            platform.listener.onError(ConversationDictationFailure.NoMatch)
        }
        val stillTrying = controller.inActiveRecognitionState && controller.state.sessionId == session
        assertFalse("the retry budget never ended", stillTrying)
    }

    /** The recording whose card the composer of [chat] shows. */
    private fun Fixture.offeredIn(chat: String): Long {
        val access = controller.composerAccess(ACCOUNT, chat)
        assertEquals(ConversationDictationComposerPhase.RemainingAudio, access.phase)
        return checkNotNull(access.sessionId)
    }

    /** Records and finishes another dictation behind the active one. */
    private fun Fixture.queue(
        chat: String,
        send: Boolean = false,
    ) {
        assertTrue(controller.queueDictation(ACCOUNT, chat, null))
        if (send) controller.send() else controller.paste()
    }

    private val Fixture.activeChat: String?
        get() = controller.state.target?.groupIdHex

    private val Fixture.setAsideChats: List<String>
        get() = controller.parkedRecoveries.map { it.failure.target.groupIdHex }

    private val Fixture.queued: List<ConversationDictationFollowUpOwner.Pending>
        get() = controller.followUp.queue

    /** A controller whose platform can record a dictation while an earlier one is transcribed. */
    private fun queueFixture(onRecoveryElsewhere: (ConversationDictationTarget) -> Boolean = { true }): Fixture =
        fixture(
            draft = TextFieldValue(""),
            platform = QueueingPlatform(),
            onRecoveryElsewhere = onRecoveryElsewhere,
        ).also { f ->
            f.platform.allowAudioParking = true
            (CHATS + OTHER_GROUP).forEach { f.drafts[ACCOUNT to it] = TextFieldValue("") }
        }

    /** The shared fake platform with recorders for queued dictations. */
    private class QueueingPlatform : FakePlatform() {
        private val recorded = mutableSetOf<Long>()

        /** A second dictation may record while the first is transcribed. */
        override fun followUpCaptureSupported() = true

        /** Recorders that only remember which session they belong to. */
        override fun followUpCaptures() =
            object : ConversationDictationFollowUpCaptures {
                /** Starts recording for a queued dictation. */
                override fun beginFollowUp(sessionId: Long): Boolean = recorded.add(sessionId)

                /** Closes the microphone at once and keeps the recording. */
                override fun finishFollowUp(
                    sessionId: Long,
                    onClosed: () -> Unit,
                ): Boolean = (sessionId in recorded).also { onClosed() }

                /** Drops the recording of a queued dictation. */
                override fun discardFollowUp(
                    sessionId: Long,
                    onClosed: () -> Unit,
                ): Boolean = recorded.remove(sessionId).also { onClosed() }

                /** Hands the recording to the controller as audio that still has to be transcribed. */
                override fun adoptFollowUp(sessionId: Long): Boolean {
                    val adopted = recorded.remove(sessionId)
                    if (adopted) pendingCallerAudio = true
                    return adopted
                }
            }
    }

    private companion object {
        /** More attempts than the retry budget of one recording allows. */
        const val MAX_ATTEMPTS = 5

        /** The app shows no chat at all. */
        val CHAT_LIST = DictationLanding(chat = null)

        /** The chat of the first recording. */
        val ORIGIN = ConversationDictationKey.from(ACCOUNT, GROUP)

        /** The app shows [ORIGIN]. */
        val ORIGIN_CHAT = DictationLanding(ORIGIN)

        /** One chat more than recordings can be set aside. */
        val CHATS = (1..MAX_PARKED_RECOVERIES + 1).map { "chat-$it" }
    }
}
