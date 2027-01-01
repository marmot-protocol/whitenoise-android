package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Registered gate for dictated words whose chat or account is gone before they reached its draft.
 *
 * The words are the only copy left, so they stay until the person discards them. Nothing may write them into the
 * chat, send them or record for it again, whichever control, card, event or return to the app asks for it. The same
 * table says what each of them does while the chat is still there.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationRemovedChatCoverageTest : ConversationDictationControllerHarness() {
    /** Every command and event decides what it may do with unsaved words, with and without their chat. */
    @Test
    fun everyActionDecidesWhatItMayWrite() {
        val events = dictationControllerEvents.keys
        assertEquals("commands without a decision", dictationControllerCommandNames(), commandNames(events))
        assertEquals("events without a decision", dictationControllerEventNames(), events)
        val wrong = mutableListOf<String>()
        for ((name, action) in actions) {
            for (intent in Intent.entries) {
                for (place in Place.entries) {
                    val expected = if (place == Place.Open) action.open(intent) else action.gone
                    val happened = effectOf(action, intent, place)
                    if (happened != expected) wrong += "$name, $intent words, chat $place: $happened, not $expected"
                }
            }
        }
        assertEquals("", wrong.joinToString("\n"))
    }

    /** Whatever else a dictation was doing when it lost its chat, nothing that happens later reaches that chat. */
    @Test
    fun nothingReachesTheChatFromAnyOtherStage() {
        val wrong = mutableListOf<String>()
        for (stage in Stage.entries) {
            for (place in listOf(Place.Removed, Place.AccountGone)) {
                for ((name, action) in actions - composerStarts) {
                    runTest {
                        val case = case()
                        with(stage) { reach(case) }
                        case.leave(place)
                        val saved = case.draft
                        val f = case.fixture
                        action.happens(f)
                        // Everything that was under way still answers.
                        case.membership.complete(ConversationDictationTargetValidation.Available)
                        f.platform.listener.onResult("late")
                        f.scheduler.advanceBy(LATE_MILLIS)
                        advanceUntilIdle()
                        if (case.draft != saved || case.sent > 0) {
                            wrong += "$name after $stage, chat $place: draft '${case.draft}', sent ${case.sent}"
                        }
                    }
                }
            }
        }
        assertEquals("", wrong.joinToString("\n"))
    }

    /** Words that wait for the unlock are not written when their chat is removed behind the lock. */
    @Test
    fun wordsDeferredByAppLockAreNotWrittenAfterTheirChatWasRemoved() {
        var locked = false
        val f = fixture(draft = TextFieldValue(""), appLocked = { locked })
        f.controller.requestStart(ACCOUNT, GROUP, TextFieldValue(""))
        f.platform.listener.onReady()
        f.controller.paste()
        locked = true
        f.platform.listener.onResult(WORDS)

        f.controller.onTargetRemoved(ACCOUNT, GROUP)
        locked = false
        f.controller.onAppForegrounded()

        assertEquals("", f.drafts.getValue(key()).text)
        assertEquals(WORDS, f.words)
    }

    /** The words wait in the shell itself, so no notice sends the person to a chat that is gone. */
    @Test
    fun wordsWithoutTheirChatAreNotAnnouncedAsARecordingInIt() {
        val mentioned = mutableListOf<String>()
        val f =
            fixture(
                draft = TextFieldValue(""),
                allowDraftWrite = { false },
                onRecoveryElsewhere = { mentioned.add(it.groupIdHex) },
            )
        failRecognizedTail(f, send = false)
        f.controller.onTargetRemoved(ACCOUNT, GROUP)
        assertEquals("first", f.words)

        f.controller.onShellLanded(DictationLanding(chat = null))

        assertEquals(emptyList<String>(), mentioned)
    }

    /** Runs [action] on fresh unsaved words and says what became of them. */
    private fun effectOf(
        action: Action,
        intent: Intent,
        place: Place,
    ): Effect {
        lateinit var effect: Effect
        runTest {
            val case = unsavedWords(intent, place)
            val f = case.fixture
            val sessions = f.platform.sessions.size
            action.happens(f)
            advanceUntilIdle()
            effect =
                when {
                    case.sent > 0 -> Effect.Sends
                    case.draft.isNotEmpty() -> Effect.Writes
                    f.words == null -> Effect.Discards
                    else -> Effect.Nothing
                }
            if (place != Place.Open) assertEquals("records for a chat that is gone", sessions, f.platform.sessions.size)
        }
        return effect
    }

    /** A dictation whose words could not be saved, before and after its chat or account went away. */
    private fun TestScope.unsavedWords(
        intent: Intent,
        place: Place,
    ): Case {
        val case = case(writable = false)
        val f = case.fixture
        // Only a Send asks whether the person still belongs to the chat.
        val member = ConversationDictationTargetValidation.Available
        case.membership.complete(
            if (place == Place.Left) ConversationDictationTargetValidation.DefinitelyRemoved else member,
        )
        f.controller.requestStart(ACCOUNT, GROUP, TextFieldValue(""))
        f.platform.listener.onReady()
        if (intent == Intent.Send || place == Place.Left) f.controller.send() else f.controller.paste()
        f.platform.listener.onResult(WORDS)
        advanceUntilIdle()
        assertEquals("$intent in $place", WORDS, f.words)
        case.leave(place)
        case.writable = true
        return case
    }

    /** A controller whose chat, account, draft and membership answer the test decides about. */
    private fun TestScope.case(writable: Boolean = true): Case {
        lateinit var case: Case
        val f =
            fixture(
                draft = TextFieldValue(""),
                allowDraftWrite = { case.writable },
                targetAvailable = { case.accountAvailable },
                targetValidator = { _, _ -> case.membership.await() },
                targetValidationScope = this,
                sendTranscriptIfOriginUnchanged = { request ->
                    (request.reserveDispatch() && request.beginDispatch()).also { if (it) case.sent += 1 }
                },
            )
        case = Case(f, writable)
        f.platform.allowAudioParking = true
        f.drafts[ACCOUNT to OTHER_GROUP] = TextFieldValue("")
        return case
    }

    /** What the failed dictation still holds. */
    private val Fixture.words: String?
        get() = (controller.state as? ConversationDictationState.Failed)?.retainedTranscript

    /** One dictation, what surrounds it and how many messages left for its chat. */
    private class Case(
        val fixture: Fixture,
        var writable: Boolean,
    ) {
        val membership = CompletableDeferred<ConversationDictationTargetValidation>()
        var accountAvailable = true
        var sent = 0

        /** The text in the composer of the chat. */
        val draft: String get() = fixture.drafts.getValue(key()).text

        /** Takes the chat or its account away, as far as the app itself hears about it. */
        fun leave(place: Place) =
            when (place) {
                Place.Open, Place.Left -> Unit
                Place.Removed -> fixture.controller.onTargetRemoved(ACCOUNT, GROUP)
                Place.AccountGone -> accountAvailable = false
            }
    }

    /** What a dictation with a first recognized part does when its chat goes away. */
    private enum class Stage {
        Listening,
        Pasting,
        Sending,
        Validating,
        Waiting,
        SetAside,
        ;

        /** Brings a fresh dictation to this stage. */
        fun ConversationDictationRemovedChatCoverageTest.reach(case: Case) {
            val f = case.fixture
            if (this@Stage >= Waiting) {
                failRecognizedTail(f, send = false)
                val access = f.controller.composerAccess(ACCOUNT, GROUP)
                if (this@Stage == SetAside) assertTrue(f.controller.keepComposerAudioForLater(access))
                return
            }
            f.controller.requestStart(ACCOUNT, GROUP, TextFieldValue(""))
            f.platform.listener.onResult("first")
            f.scheduler.runDelay(500L)
            f.platform.listener.onReady()
            when (this@Stage) {
                Listening -> Unit
                Pasting -> f.controller.paste()
                else -> f.controller.send()
            }
            if (this@Stage == Validating) f.platform.listener.onResult("second")
        }
    }

    /** What was tapped before the words could not be saved. */
    private enum class Intent { Paste, Send }

    /** Whether the chat the words were spoken for still exists for this person. */
    private enum class Place { Open, Removed, Left, AccountGone }

    /** What became of the words. */
    private enum class Effect { Writes, Sends, Discards, Nothing }

    /** One command or event, and what it may do with the words while their chat is there and when it is gone. */
    private class Action(
        private val pasted: Effect,
        private val sent: Effect = pasted,
        val gone: Effect = Effect.Nothing,
        val happens: (Fixture) -> Unit,
    ) {
        /** What the action does while the chat is still there. */
        fun open(intent: Intent): Effect = if (intent == Intent.Send) sent else pasted
    }

    /** The commands in the table; the topic files' composer actions stand beside the controller's own. */
    private fun commandNames(events: Set<String>): Set<String> = actions.keys - events - composerActions.keys

    private val composerActions: Map<String, Action> =
        mapOf(
            // Paste beside a Send that was refused.
            "finishFailedToDraft" to
                Action(Effect.Writes) {
                    with(it.controller) { state.sessionId?.let { id -> finishFailedToDraft(id) } }
                },
            // Retry and Discard above a composer, which only shows them for a recording.
            "retryComposerAudio" to
                Action(Effect.Nothing) {
                    it.controller.retryComposerAudio(it.controller.composerAccess(ACCOUNT, GROUP))
                },
            "discardComposerAudio" to
                Action(Effect.Nothing) {
                    it.controller.discardComposerAudio(it.controller.composerAccess(ACCOUNT, GROUP))
                },
            // Discard on the card, which is there for a recording as well.
            "discardOfferedRecording" to Action(Effect.Nothing) { it.controller.discardOfferedRecording() },
            // Dictate settles unsaved words first and never drops them.
            "requestFreshComposerStart" to
                Action(Effect.Writes) {
                    it.controller.requestFreshComposerStart(ACCOUNT, GROUP, TextFieldValue(""), null)
                },
            "requestFreshComposerStart in another chat" to
                Action(Effect.Writes) {
                    it.controller.requestFreshComposerStart(ACCOUNT, OTHER_GROUP, TextFieldValue(""), null)
                },
        )

    /** An open composer asks for these, which proves that its chat is there. */
    private val composerStarts = setOf("requestStart", "requestProviderActivityStart", "requestFreshComposerStart")

    private val actions: Map<String, Action> =
        composerActions +
            mapOf(
                "retry" to Action(Effect.Writes, sent = Effect.Sends) { it.controller.retry() },
                "paste" to Action(Effect.Writes) { it.controller.paste() },
                "sendRecognizedText" to
                    Action(Effect.Nothing, sent = Effect.Sends) { it.controller.sendRecognizedText() },
                // These two finish a dictation that still runs.
                "send" to Action(Effect.Nothing) { it.controller.send() },
                "stop" to Action(Effect.Nothing) { it.controller.stop() },
                "requestStart" to
                    Action(Effect.Nothing) { it.controller.requestStart(ACCOUNT, GROUP, TextFieldValue("")) },
                "requestProviderActivityStart" to
                    Action(Effect.Nothing) {
                        it.controller.requestProviderActivityStart(ACCOUNT, GROUP, TextFieldValue(""))
                    },
                "acceptDisclosure" to Action(Effect.Nothing) { it.controller.acceptDisclosure() },
                "beginPermissionRequest" to Action(Effect.Nothing) { it.controller.beginPermissionRequest(0L) },
                "beginProviderActivityLaunch" to
                    Action(Effect.Nothing) { it.controller.beginProviderActivityLaunch(0L) },
                "resumeAfterMicrophoneSettings" to
                    Action(Effect.Nothing) { it.controller.resumeAfterMicrophoneSettings() },
            ) +
            dictationControllerEvents.mapValues { (name, happens) ->
                when (name) {
                    // The person's own decision, or an account that takes everything with it.
                    "cancel", "onAccountUnavailable" ->
                        Action(Effect.Discards, gone = Effect.Discards, happens = happens)
                    // Words that the draft refused before get one more try, unless their chat is gone.
                    "dismissFailure" -> Action(Effect.Writes, gone = Effect.Discards, happens = happens)
                    // The unlock and every other return try the draft again.
                    "onAppForegrounded" -> Action(Effect.Writes, happens = happens)
                    else -> Action(Effect.Nothing, happens = happens)
                }
            }

    private companion object {
        const val WORDS = "fifty two"

        /** Longer than every retry, restart and processing limit. */
        const val LATE_MILLIS = 120_000L
    }
}
