package dev.ipf.whitenoise.android.translation

import dev.ipf.whitenoise.android.state.ConversationUnsavedEdits
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposerTranslationStateTest {
    @Test
    fun suggestionStaysFixedUntilToggleAndExplicitChoiceIsSaved() =
        runTest {
            var candidate = "fr"
            val saved = mutableListOf<String>()
            val state =
                ComposerTranslationState(
                    scope = backgroundScope,
                    engine = { error("Opening an empty draft does not call the engine") },
                    ownerCurrent = { true },
                    initialTarget = null,
                    onTargetSaved = { saved += it },
                    suggestedTarget = { candidate },
                )
            state.toggle()
            assertEquals("fr", state.target)
            assertTrue(saved.isEmpty())
            candidate = "es"
            assertEquals("fr", state.target)
            state.toggle()
            state.toggle()
            assertEquals("es", state.target)
            state.selectTarget("es")
            candidate = "de"
            state.toggle()
            state.toggle()
            assertEquals(listOf("es"), saved)
            assertEquals("es", state.target)
        }

    /**
     * A reply in two languages opens Translate without a language although another recent message has one. The chat's
     * own saved language still comes first.
     */
    @Test
    fun aReplyInTwoLanguagesOpensWithoutTheLanguageOfAnotherMessage() =
        runTest {
            val now = 100_000uL
            val session =
                translationTestSession(backgroundScope, detectIncoming = { it.substringBefore(' ') }) { "English" }
            val caption = TranslationSource("mixed", "fr text", "en", incomingRecordedAt = now)
            val transcript = caption.copy(text = "de spoken", recording = "mixed#0#1")
            val another = caption.copy(messageId = "another", text = "it text")
            var reply: String? = "mixed"

            /** Opens Translate in a composer whose chat has [saved] as its language. */
            fun openedWith(saved: String?): String? =
                ComposerTranslationState(
                    scope = backgroundScope,
                    engine = { error("Opening an empty draft does not call the engine") },
                    ownerCurrent = { true },
                    initialTarget = saved,
                    suggestedTarget = { session.suggestedTarget(reply, now) },
                ).apply { toggle() }.target

            session.replyLanguage.select(reply)
            session.translateMessage(listOf(another))
            runCurrent()
            assertEquals("it", openedWith(saved = null))
            session.translateMessage(listOf(caption, transcript))
            runCurrent()
            assertNull(openedWith(saved = null))
            assertEquals("es", openedWith(saved = "es"))
            session.rowExited(caption)
            session.rowExited(transcript)
            assertNull(openedWith(saved = null))

            reply = "another"
            session.replyLanguage.select(reply)
            assertEquals("it", openedWith(saved = null))
        }

    /** A reply can suggest Georgian for Offline Translator, but Perfect needs the language picker. */
    @Test
    fun anUnsupportedReplySuggestionOpensWithoutATargetForPerfect() =
        runTest {
            val now = 100_000uL
            val session = translationTestSession(backgroundScope, detectIncoming = { "ka" }) { "English" }
            val reply = TranslationSource("reply", "გამარჯობა", "en", incomingRecordedAt = now)
            session.replyLanguage.select(reply.messageId)
            session.translateMessage(listOf(reply))
            runCurrent()
            assertEquals("ka", session.suggestedTarget(reply.messageId, now))

            var provider = TranslationProvider.OFFLINE_TRANSLATOR
            val state =
                ComposerTranslationState(
                    scope = backgroundScope,
                    engine = { error("No draft should reach the engine without a supported target") },
                    ownerCurrent = { true },
                    initialTarget = null,
                    suggestedTarget = { session.suggestedTarget(reply.messageId, now, provider) },
                    selectedProvider = { provider },
                )
            state.toggle()
            assertEquals("ka", state.target)
            provider = TranslationProvider.PERFECT_OFFLINE_TRANSLATOR
            state.providerChanged()
            state.update("Hello")
            advanceTimeBy(1_000L)
            runCurrent()
            assertTrue(state.active)
            assertNull(state.target)
            assertNull(state.failure)
            assertNull(state.outgoingFor("Hello"))
        }

    @Test fun consentCannotApproveAReplacementOrRetiredOwner() =
        runTest {
            var current = true
            var accepted = 0
            val state =
                ComposerTranslationState(
                    scope = backgroundScope,
                    engine = { error("Consent must not contact the engine") },
                    ownerCurrent = { current },
                    initialTarget = "de",
                    noticeAccepted = { false },
                    onNoticeAccepted = { accepted += 1 },
                )
            state.toggle()
            val old = state.consentRequestId
            state.declineNotice(old)
            state.toggle()
            state.acceptNotice(old)
            assertTrue(state.consenting)
            assertEquals(0, accepted)
            current = false
            state.acceptNotice(state.consentRequestId)
            assertFalse(state.consenting)
            assertFalse(state.active)
            assertEquals(0, accepted)
            current = true
            state.toggle()
            state.acceptNotice(state.consentRequestId)
            state.acceptNotice(state.consentRequestId)
            assertEquals(1, accepted)
            assertTrue(state.active)
        }

    /** Typing settles into one request, and Send uses only the translation of the exact current text. */
    @Test
    fun typingSettlesBeforeOneRequestAndSendUsesTheTranslation() =
        runTest {
            val requests = mutableListOf<String>()
            val state =
                state(backgroundScope) { text, target ->
                    requests.add(text)
                    "$target:$text"
                }
            state.toggle()
            state.update("h")
            advanceTimeBy(SETTLE / 2)
            state.update("hi")
            assertTrue(state.pending)
            assertNull(state.outgoingFor("hi"))
            advanceTimeBy(SETTLE + 1)
            runCurrent()
            assertEquals(listOf("hi"), requests)
            assertFalse(state.pending)
            assertEquals("de:hi", state.outgoingFor("hi"))
            // A translation of earlier text is never sent for newer text.
            assertNull(state.outgoingFor("hi there"))
        }

    /** Blank text never reaches the engine and passes through, so attachments can go without a caption. */
    @Test
    fun blankTextPassesThroughSoAttachmentsCanSendWithoutCaption() =
        runTest {
            val state = state(backgroundScope) { _, _ -> error("blank text must not reach the engine") }
            state.toggle()
            state.update("")
            advanceTimeBy(SETTLE + 1)
            runCurrent()
            assertEquals("", state.outgoingFor(""))
        }

    /** A result that arrives after the text changed is discarded. */
    @Test
    fun lateResultForReplacedTextIsRejected() =
        runTest {
            val first = CompletableDeferred<String>()
            val state =
                state(backgroundScope) { text, _ ->
                    if (text == "first") withContext(NonCancellable) { first.await() } else "second translated"
                }
            state.toggle()
            state.update("first")
            advanceTimeBy(SETTLE + 1)
            runCurrent()
            state.update("second")
            advanceTimeBy(SETTLE + 1)
            runCurrent()
            first.complete("first translated")
            runCurrent()
            assertEquals("second translated", state.result?.text)
            assertNull(state.outgoingFor("first"))
        }

    /** A result is dropped when its chat no longer owns the composer. */
    @Test
    fun resultIsDroppedWhenTheOwnerIsNoLongerCurrent() =
        runTest {
            var current = true
            val response = CompletableDeferred<String>()
            val state = state(backgroundScope, { current }) { _, _ -> response.await() }
            state.toggle()
            state.update("hello")
            advanceTimeBy(SETTLE + 1)
            runCurrent()
            current = false
            response.complete("hallo")
            runCurrent()
            assertNull(state.result)
            assertNull(state.outgoingFor("hello"))
        }

    /** An engine failure leaves nothing to send. */
    @Test
    fun engineFailureBlocksSend() =
        runTest {
            val state =
                state(backgroundScope) { _, _ -> throw TranslationException(TranslationFailure.MISSING_ENGINE) }
            state.toggle()
            state.update("hello")
            advanceTimeBy(SETTLE + 1)
            runCurrent()
            assertEquals(TranslationFailure.MISSING_ENGINE, state.failure)
            assertNull(state.outgoingFor("hello"))
        }

    /** Choosing another language saves it and retranslates instead of sending the old translation. */
    @Test
    fun changingTargetSavesItAndInvalidatesTheShownTranslation() =
        runTest {
            val saved = mutableListOf<String>()
            val state =
                ComposerTranslationState(
                    backgroundScope,
                    { engine { text, target -> "$target:$text" } },
                    { true },
                    "de",
                    onTargetSaved = { saved.add(it) },
                    settleMillis = SETTLE,
                )
            state.toggle()
            state.update("hello")
            advanceTimeBy(SETTLE + 1)
            runCurrent()
            val epoch = state.epoch
            state.selectTarget("fr")
            assertEquals(listOf("fr"), saved)
            assertTrue(state.epoch > epoch)
            assertNull(state.outgoingFor("hello"))
            state.update("hello")
            advanceTimeBy(SETTLE + 1)
            runCurrent()
            assertEquals("fr:hello", state.outgoingFor("hello"))
        }

    /** Leaving translate mode makes Send use the typed text again. */
    @Test
    fun closingStopsSendingTranslations() =
        runTest {
            val state = state(backgroundScope) { text, _ -> "t:$text" }
            state.toggle()
            state.update("hello")
            advanceTimeBy(SETTLE + 1)
            runCurrent()
            state.close()
            assertFalse(state.active)
            assertNull(state.result)
        }

    /** Typing back to already translated text cancels the newer request and reuses the shown translation. */
    @Test
    fun typingBackToTheTranslatedTextCancelsTheNewerRequest() =
        runTest {
            val requests = mutableListOf<String>()
            val state =
                state(backgroundScope) { text, target ->
                    requests.add(text)
                    "$target:$text"
                }
            state.toggle()
            state.update("hi")
            advanceTimeBy(SETTLE + 1)
            runCurrent()
            state.update("hi!")
            assertTrue(state.pending)
            state.update("hi")
            assertFalse(state.pending)
            advanceTimeBy(SETTLE + 1)
            runCurrent()
            assertEquals(listOf("hi"), requests)
            assertEquals("de:hi", state.outgoingFor("hi"))
        }

    /** Typing back after a failed edit clears the failure and restores the earlier translation. */
    @Test
    fun typingBackAfterAFailureRestoresTheEarlierTranslation() =
        runTest {
            val state =
                state(backgroundScope) { text, target ->
                    if (text == "hello") "$target:$text" else throw TranslationException(TranslationFailure.CONNECTION)
                }
            state.toggle()
            state.update("hello")
            advanceTimeBy(SETTLE + 1)
            runCurrent()
            state.update("hellox")
            advanceTimeBy(SETTLE + 1)
            runCurrent()
            assertEquals(TranslationFailure.CONNECTION, state.failure)
            assertNull(state.outgoingFor("hellox"))
            state.update("hello")
            assertNull(state.failure)
            assertEquals("de:hello", state.outgoingFor("hello"))
        }

    /** The first toggle asks for the notice; accepting records it and opens translate mode. */
    @Test
    fun firstToggleAsksForTheNoticeAndAcceptingOpensTranslateMode() =
        runTest {
            var accepted = false
            val state = noticeState(backgroundScope, { accepted }) { accepted = true }
            state.toggle()
            assertTrue(state.consenting)
            assertFalse(state.active)
            state.acceptNotice()
            assertTrue(accepted)
            assertFalse(state.consenting)
            assertTrue(state.active)
            state.toggle()
            state.toggle()
            assertFalse(state.consenting)
            assertTrue(state.active)
        }

    /** Declining the notice keeps translate mode off and asks again next time. */
    @Test
    fun decliningTheNoticeLeavesTranslateModeOffAndAsksAgainNextTime() =
        runTest {
            var saved = 0
            val state = noticeState(backgroundScope, { false }) { saved += 1 }
            state.toggle()
            state.declineNotice()
            assertFalse(state.consenting)
            assertFalse(state.active)
            state.acceptNotice()
            assertFalse(state.active)
            assertEquals(0, saved)
            state.toggle()
            assertTrue(state.consenting)
            state.close()
            assertFalse(state.consenting)
        }

    /** Closing for dictation makes Send use the typed text instead of the translation. */
    @Test
    fun closingForDictationSendsTheTypedTextInsteadOfTheTranslation() =
        runTest {
            val state = state(backgroundScope) { text, _ -> "t:$text" }
            state.toggle()
            state.update("hello")
            advanceTimeBy(SETTLE + 1)
            runCurrent()
            assertEquals("t:hello", state.outgoingFor("hello"))
            state.close()
            assertFalse(state.active)
            assertEquals("hello", state.outgoingFor("hello"))
            assertEquals("", state.outgoingFor(""))
        }

    /** An edit is sent exactly as typed, and changing the original or the language never replaces it. */
    @Test
    fun anEditIsSentAsTypedAndNothingReplacesItUnasked() =
        runTest {
            val requests = mutableListOf<String>()
            val state =
                state(backgroundScope) { text, target ->
                    requests.add(text)
                    "$target:$text"
                }
            translated(state, "hello")
            state.changeTranslation("moin ")
            assertEquals("moin ", state.outgoingFor("hello"))

            state.update("hello there")
            assertTrue(state.editOutdated("hello there"))
            assertNull(state.outgoingFor("hello there"))
            state.update("")
            assertNull("an empty original does not release the edit either", state.outgoingFor(""))
            state.update("hello")
            assertEquals("typing back makes it match again", "moin ", state.outgoingFor("hello"))

            state.selectTarget("fr")
            state.update("hello")
            settle()
            assertNull(state.outgoingFor("hello"))
            assertEquals("moin ", state.edit?.text)
            assertEquals("the engine is not asked again", listOf("hello"), requests)
        }

    /** Keeping accepts the edit for the changed original and language, until either changes again. */
    @Test
    fun keepingAnOutdatedEditSendsItUntilTheOriginalChangesAgain() =
        runTest {
            val state = state(backgroundScope) { text, target -> "$target:$text" }
            translated(state, "hello")
            state.changeTranslation("moin")
            state.selectTarget("fr")
            state.update("hello there")
            state.keepEdit("hello there")
            assertEquals("moin", state.outgoingFor("hello there"))
            assertNull(state.outgoingFor("hello"))
            state.keepEdit("")
            assertEquals("the edit can go out without an original", "moin", state.outgoingFor(""))
        }

    /** Translate again replaces the edit only once the new text is there. A failure keeps it and sends nothing. */
    @Test
    fun translatingAgainKeepsTheEditUntilItSucceeds() =
        runTest {
            var fails = true
            val state =
                state(backgroundScope) { text, target ->
                    if (fails && text != "hello") throw TranslationException(TranslationFailure.CONNECTION)
                    "$target:$text"
                }
            translated(state, "hello")
            state.changeTranslation("moin")
            state.update("bye")
            state.translateAgain("bye")
            assertTrue(state.pending)
            assertNull(state.outgoingFor("bye"))
            runCurrent()
            assertEquals(TranslationFailure.CONNECTION, state.failure)
            assertEquals("moin", state.edit?.text)
            assertNull(state.outgoingFor("bye"))

            fails = false
            state.translateAgain("bye")
            runCurrent()
            assertNull(state.edit)
            assertEquals("de:bye", state.outgoingFor("bye"))
        }

    @Test
    fun aFailedRetryKeepsAMatchingEditButBlocksSendUntilTheUserKeepsIt() =
        runTest {
            val edits = ConversationUnsavedEdits()
            var installed = true
            val state =
                state(backgroundScope, edits = edits) { _, _ ->
                    if (!installed) throw TranslationException(TranslationFailure.MODEL_MISSING)
                    "guten Tag"
                }
            translated(state, "hello")
            state.changeTranslation("moin")
            installed = false
            state.translateAgain("hello")
            runCurrent()
            assertEquals(TranslationFailure.MODEL_MISSING, state.failure)
            assertEquals("moin", state.edit?.text)
            assertNull(state.outgoingFor("hello"))

            state.invalidate()
            state.update("hello")
            assertNull(state.failure)
            assertNull(state.outgoingFor("hello"))

            state.close(userInitiated = false)
            val returned = state(backgroundScope, edits = edits) { _, _ -> error("the edit is retained") }
            returned.update("hello")
            assertEquals("moin", returned.edit?.text)
            assertEquals(TranslationFailure.MODEL_MISSING, returned.edit?.retryFailure?.cause)
            assertNull(returned.outgoingFor("hello"))
            returned.keepEdit("hello")
            assertNull(returned.edit?.retryFailure)
            assertEquals("moin", returned.outgoingFor("hello"))
        }

    /** Recovery instructions belong to the failed attempt, while every retained edit still requires confirmation. */
    @Test
    fun failedRetryRecoveryTracksTargetAndInstallationAcrossReopen() =
        runTest {
            val edits = ConversationUnsavedEdits()
            var installation = TranslationProviderInstallation(1L, 1L, 30L, enabled = true)
            var missingModel = false

            fun composer(target: String) =
                ComposerTranslationState(
                    scope = backgroundScope,
                    engine = {
                        engine { _, _ ->
                            if (missingModel) throw TranslationException(TranslationFailure.MODEL_MISSING)
                            "guten Tag"
                        }
                    },
                    ownerCurrent = { true },
                    initialTarget = target,
                    settleMillis = SETTLE,
                    edits = edits,
                    providerInstallation = { installation },
                )

            val state = composer("de")
            translated(state, "hello")
            state.changeTranslation("moin")
            missingModel = true
            state.translateAgain("hello")
            runCurrent()
            assertEquals(TranslationFailure.MODEL_MISSING, state.visibleFailure)

            state.selectTarget("es")
            assertNull(state.visibleFailure)
            assertNull(state.outgoingFor("hello"))
            state.selectTarget("de")
            assertEquals(TranslationFailure.MODEL_MISSING, state.visibleFailure)
            state.close(userInitiated = false)

            installation = installation.copy(lastUpdateTime = 2L)
            val returned = composer("de")
            runCurrent()
            assertNull(returned.visibleFailure)
            assertEquals("moin", returned.edit?.text)
            assertNull(returned.outgoingFor("hello"))
            returned.keepEdit("hello")
            assertEquals("moin", returned.outgoingFor("hello"))
        }

    /** A request still running when the person edits, or edits further, cannot replace what they typed. */
    @Test
    fun aLateTranslationDoesNotReplaceAnEdit() =
        runTest {
            val late = CompletableDeferred<String>()
            val state =
                state(backgroundScope) { text, _ ->
                    if (text == "hello") "hallo" else withContext(NonCancellable) { late.await() }
                }
            translated(state, "hello")
            state.changeTranslation("moin")
            state.update("bye")
            state.translateAgain("bye")
            runCurrent()
            state.changeTranslation("moin moin")
            late.complete("tschüss")
            runCurrent()
            assertEquals("moin moin", state.edit?.text)
            assertNull(state.result)
            assertNull(state.outgoingFor("bye"))
        }

    /** Clearing the translation sends nothing, neither the original nor an empty text. */
    @Test
    fun aClearedTranslationSendsNothingUntilTranslatedAgain() =
        runTest {
            val state = state(backgroundScope) { text, target -> "$target:$text" }
            translated(state, "hello")
            state.changeTranslation("")
            assertNull(state.outgoingFor("hello"))
            state.translateAgain("hello")
            runCurrent()
            assertEquals("de:hello", state.outgoingFor("hello"))
        }

    /** Pausing keeps the edit, and so does a new composer of the same chat after the lock took the old one away. */
    @Test
    fun anEditOutlastsPauseAndANewComposerOfTheSameChatOnly() =
        runTest {
            val edits = ConversationUnsavedEdits()
            val state = state(backgroundScope, edits = edits) { text, target -> "$target:$text" }
            translated(state, "hello")
            state.changeTranslation("moin")
            state.invalidate()
            state.update("hello")
            assertEquals("moin", state.outgoingFor("hello"))

            state.close(userInitiated = false)
            val returned = state(backgroundScope, edits = edits) { _, _ -> error("the edit needs no engine") }
            assertTrue(returned.active)
            returned.update("hello")
            settle()
            assertEquals("moin", returned.outgoingFor("hello"))

            val otherChat = state(backgroundScope) { _, _ -> error("another chat has its own edits") }
            assertFalse(otherChat.active)
            assertNull(otherChat.edit)
            assertEquals("hello", otherChat.outgoingFor("hello"))
        }

    /** Turning Translate off sets the edit aside for its own draft. Another draft never gets it back. */
    @Test
    fun turningTranslateOffSetsTheEditAsideForItsDraftOnly() =
        runTest {
            val state = state(backgroundScope) { text, target -> "$target:$text" }
            translated(state, "hello")
            state.changeTranslation("moin")
            state.toggle()
            state.update("hello")
            assertEquals("hello", state.outgoingFor("hello"))
            state.toggle()
            assertEquals("moin", state.outgoingFor("hello"))

            state.toggle()
            state.update("bye")
            state.toggle()
            assertNull(state.edit)
        }

    /** Opens translate mode in [state] and waits for the translation of [text]. */
    private fun TestScope.translated(
        state: ComposerTranslationState,
        text: String,
    ) {
        state.toggle()
        state.update(text)
        settle()
    }

    /** Lets typing settle and the engine answer. */
    private fun TestScope.settle() {
        advanceTimeBy(SETTLE + 1)
        runCurrent()
    }

    /** A state whose notice acceptance is supplied by the test. */
    private fun noticeState(
        scope: CoroutineScope,
        accepted: () -> Boolean,
        onAccepted: () -> Unit,
    ) = ComposerTranslationState(
        scope,
        { engine { text, _ -> text } },
        { true },
        "de",
        settleMillis = SETTLE,
        noticeAccepted = accepted,
        onNoticeAccepted = onAccepted,
    )

    /** A state translating into German with the test's [translate] and owner check. */
    private fun state(
        scope: CoroutineScope,
        current: () -> Boolean = { true },
        edits: ConversationUnsavedEdits = ConversationUnsavedEdits(),
        translate: suspend (String, String) -> String,
    ) = ComposerTranslationState(scope, { engine(translate) }, current, "de", settleMillis = SETTLE, edits = edits)

    /** A local engine that delegates to [translate]. */
    private fun engine(translate: suspend (String, String) -> String) =
        object : TranslationEngine {
            override val identity = TranslationEngineIdentity("local", "verified", 1)
            override val trust = TranslationTrust.LOCAL

            /** Delegates to the test's translate function. */
            override suspend fun translate(
                text: String,
                source: String,
                target: String,
            ): String = translate(text, target)
        }

    private companion object {
        const val SETTLE = 400L
    }
}

class ComposerTranslationInstallationTest {
    /** Mount and lifecycle refresh leave an inactive composer's package manager untouched. */
    @Test
    fun translateOffNeverQueriesTheInstalledProviderOnMountOrRefresh() =
        runTest {
            val edits = ConversationUnsavedEdits()
            val provider = TranslationProvider.OFFLINE_TRANSLATOR
            val failure = ComposerTranslationRetryFailure(TranslationFailure.MODEL_MISSING, provider, "de", null)
            edits.translation = ComposerTranslationEdit("hello", "de", "moin", retryFailure = failure)
            edits.translations.setOpen(false)
            var queries = 0
            val state =
                ComposerTranslationState(
                    scope = backgroundScope,
                    engine = { error("Translate is off") },
                    ownerCurrent = { true },
                    initialTarget = "de",
                    edits = edits,
                    providerInstallation = {
                        queries += 1
                        null
                    },
                )
            state.refreshProviderInstallation()
            state.providerChanged()
            runCurrent()
            assertEquals(0, queries)
            assertEquals("hello", state.outgoingFor("hello"))
        }
}
