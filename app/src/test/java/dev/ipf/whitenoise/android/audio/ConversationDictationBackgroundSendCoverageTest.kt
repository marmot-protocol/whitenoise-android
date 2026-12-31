package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.translation.ComposerTranslationState
import dev.ipf.whitenoise.android.translation.TranslationEngine
import dev.ipf.whitenoise.android.translation.TranslationEngineIdentity
import dev.ipf.whitenoise.android.translation.TranslationTrust
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Registered gate for Send on the dictation card while its chat stays open behind another app.
 *
 * Android keeps that composer in memory, but it may no longer translate. The dictation is then translated without
 * the composer, sends once, and still sends nothing when the choice, the lock or the running engine changed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationBackgroundSendCoverageTest : ConversationDictationControllerHarness() {
    /** The replacement notice owns the words. A false transport result must not also write them to the draft. */
    @Test
    fun separateNoticeEndsDispatchWithoutRestoringTheOldDraft() =
        runTest {
            var retained = false
            var reclaimed = false
            val f =
                fixture(
                    draft = TextFieldValue("Old"),
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { request ->
                        assertTrue(request.reserveDispatch())
                        retained = request.takeForNotice()
                        reclaimed = request.takeForNotice()
                        false
                    },
                )
            f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
            f.controller.send()
            f.platform.listener.onResult("words")
            advanceUntilIdle()
            assertTrue(retained)
            assertEquals(false, reclaimed)
            f.controller.paste()
            advanceUntilIdle()
            assertEquals("", f.drafts.getValue(key()).text)
            assertEquals(ConversationDictationState.Idle, f.controller.state)
        }

    /** Send on the card translates and sends once although the paused composer refuses to translate. */
    @Test
    fun sendFromTheCardTranslatesAndSendsOnce() =
        runTest {
            val case = BackgroundCase(this)
            case.leaveForAnotherApp()

            case.f.controller.send()
            case.recognize("dictated")
            advanceUntilIdle()

            assertEquals(listOf("detached de: dictated"), case.sent)
            case.assertDelivered()
        }

    /** Leaving while the composer already translates keeps that translation and sends it once. */
    @Test
    fun leavingDuringTheTranslationStillSendsOnce() =
        runTest {
            val case = BackgroundCase(this)
            case.f.controller.send()
            case.recognize("dictated")
            runCurrent()

            case.leaveForAnotherApp()
            case.composerAnswer.complete("de: dictated")
            advanceUntilIdle()

            assertEquals(listOf("de: dictated"), case.sent)
            case.assertDelivered()
        }

    /** Coming back before the translation is ready changes nothing about the one message that goes out. */
    @Test
    fun returningDuringTheTranslationStillSendsOnce() =
        runTest {
            val answer = CompletableDeferred<String>()
            val case = BackgroundCase(this, detachedAnswer = answer)
            case.leaveForAnotherApp()
            case.f.controller.send()
            case.recognize("dictated")
            runCurrent()

            case.returnToTheChat()
            answer.complete("de: dictated")
            advanceUntilIdle()

            assertEquals(listOf("de: dictated"), case.sent)
            case.assertDelivered()
        }

    /**
     * The request that carries a translation also carries the words as dictated. A send that is refused after the
     * handover gives those back, so the draft never holds a translation that the next send would translate again.
     */
    @Test
    fun aTranslatedSendKeepsTheWordsAsDictatedForTheDraft() =
        runTest {
            for (away in listOf(true, false)) {
                val case = BackgroundCase(this)
                if (away) case.leaveForAnotherApp()
                case.f.controller.send()
                case.recognize("dictated")
                runCurrent()
                case.composerAnswer.complete("de: dictated")
                advanceUntilIdle()

                assertEquals(listOf(if (away) "detached de: dictated" else "de: dictated"), case.sent)
                assertEquals(listOf("dictated"), case.forTheDraft)
            }
        }

    /** Turning translation off or choosing another language keeps the words in the draft and says so. */
    @Test
    fun aChangedChoiceSendsNothingAndKeepsTheWords() =
        runTest {
            val changes =
                listOf<(ComposerTranslationState) -> Unit>(
                    { it.close(userInitiated = true) },
                    { it.selectTarget("fr") },
                )
            for (change in changes) {
                val answer = CompletableDeferred<String>()
                val case = BackgroundCase(this, detachedAnswer = answer)
                case.leaveForAnotherApp()
                case.f.controller.send()
                case.recognize("dictated")
                runCurrent()

                case.returnToTheChat()
                change(case.composer)
                answer.complete("de: dictated")
                advanceUntilIdle()

                case.assertKeptInTheDraft()
            }
        }

    /** App Lock, a restarted engine or a signed-out account end the permission to translate, so nothing is sent. */
    @Test
    fun aLockOrRestartWhileAwaySendsNothingAndKeepsTheWords() =
        runTest {
            for (duringTranslation in listOf(false, true)) {
                val answer = CompletableDeferred<String>()
                val case = BackgroundCase(this, detachedAnswer = answer)
                case.leaveForAnotherApp()
                if (!duringTranslation) case.detachedAllowed = false
                case.f.controller.send()
                case.recognize("dictated")
                runCurrent()
                case.detachedAllowed = false
                answer.complete("de: dictated")
                advanceUntilIdle()

                case.assertKeptInTheDraft()
            }
        }

    /** With an edited translation, Send keeps the words in the open draft even while membership cannot be checked. */
    @Test
    fun anEditedTranslationNeedsNoMembershipCheckToKeepTheWords() =
        runTest {
            val case = BackgroundCase(this, ConversationDictationTargetValidation.Indeterminate, edited = true)
            case.f.controller.send()
            case.recognize("dictated")
            advanceUntilIdle()

            assertTrue(case.sent.isEmpty())
            assertEquals(
                "dictated",
                case.f.drafts
                    .getValue(key())
                    .text,
            )
            assertTrue(case.f.controller.state is ConversationDictationState.Idle)
        }

    /** One translated dictation whose real composer state stays mounted while the app is in front or not. */
    private inner class BackgroundCase(
        scope: TestScope,
        membership: ConversationDictationTargetValidation = ConversationDictationTargetValidation.Available,
        edited: Boolean = false,
        private val detachedAnswer: CompletableDeferred<String>? = null,
    ) {
        val composerAnswer = CompletableDeferred<String>()
        val sent = mutableListOf<String>()

        /** What each handed-over request would give back to the draft, were its send refused later. */
        val forTheDraft = mutableListOf<String>()
        var detachedAllowed = true
        private var resumed = true
        private var blocked = 0
        val f =
            fixture(
                draft = TextFieldValue(""),
                targetValidator = { _, _ -> membership },
                targetValidationScope = scope,
                sendTranscriptIfOriginUnchanged = { request ->
                    request.beginDispatch().also {
                        if (it) {
                            sent += request.payload
                            forTheDraft += request.recoveryText
                        }
                    }
                },
                detachedTranslation = { _, choice ->
                    ConversationDictationTranslation(choice, { 1L.takeIf { detachedAllowed } }) { source ->
                        detachedAnswer?.await() ?: "detached ${choice.target}: $source"
                    }.takeIf { detachedAllowed }
                },
                onSendBlocked = { blocked += 1 },
            )
        val composer = mountedComposer(scope)

        init {
            f.controller.composerTranslationBinding =
                ConversationDictationTranslationBinding(ConversationDictationKey.from(ACCOUNT, GROUP)) {
                    composer.dictationTranslation { resumed }
                }
            val choice = checkNotNull(composer.dictationTranslation { true }).choice.copy(edited = edited)
            assertTrue(f.controller.requestStart(ACCOUNT, GROUP, TextFieldValue(""), outgoingTranslation = choice))
        }

        /** Another app comes to the front: the composer stays mounted, and its pause drops translation work. */
        fun leaveForAnotherApp() {
            resumed = false
            composer.invalidate()
        }

        /** The chat is in front again, which resets translation work once more. */
        fun returnToTheChat() {
            resumed = true
            composer.invalidate()
        }

        /** The speech app returns [words] as the result. */
        fun recognize(words: String) = f.platform.listener.onResult(words)

        /** The message left the draft and nothing was reported as blocked. */
        fun assertDelivered() {
            assertEquals("", f.drafts.getValue(key()).text)
            assertTrue(f.controller.state is ConversationDictationState.Idle)
            assertEquals(0, blocked)
        }

        /** Nothing left the phone, the words are in the draft and the person is told once. */
        fun assertKeptInTheDraft() {
            assertTrue(sent.isEmpty())
            assertEquals("dictated", f.drafts.getValue(key()).text)
            assertEquals(1, blocked)
        }

        /** The production composer translation state, translating into German. */
        private fun mountedComposer(scope: CoroutineScope): ComposerTranslationState {
            val engine =
                object : TranslationEngine {
                    override val identity = TranslationEngineIdentity("dev.test.translator", "sig", 1L)
                    override val trust = TranslationTrust.LOCAL

                    /** Answers when the test lets it. */
                    override suspend fun translate(
                        text: String,
                        source: String,
                        target: String,
                    ): String = composerAnswer.await()
                }
            return ComposerTranslationState(
                scope = scope,
                engine = { engine },
                ownerCurrent = { resumed },
                initialTarget = "de",
                onChoiceInvalidated = { f.controller.noteOriginTranslationChoiceInvalidated(ACCOUNT, GROUP) },
            ).apply { toggle() }
        }
    }
}
