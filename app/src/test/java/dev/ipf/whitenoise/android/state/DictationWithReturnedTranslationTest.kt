package dev.ipf.whitenoise.android.state

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.audio.ConversationDictationController
import dev.ipf.whitenoise.android.audio.ConversationDictationState
import dev.ipf.whitenoise.android.audio.DictationForegroundTestPlatform
import dev.ipf.whitenoise.android.translation.ComposerTranslationEdit
import dev.ipf.whitenoise.android.translation.ComposerTranslationState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A refused message can bring its edited translation back while the person already dictates in that chat (#6450). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
internal class DictationWithReturnedTranslationTest : ComposerExpansionDestructiveLifecycleFixture() {
    /**
     * Send keeps the dictated words in the draft beside the returned edit, with the chat open or closed. A composer
     * opened after that shows the edit as not matching, for the person to keep or replace. An edit whose Translate was
     * turned off meanwhile stays set aside, so the words go out as they were spoken.
     */
    @Test
    fun sendWaitsForAnEditThatReturnedWhileRecording() =
        runWithMainLoop {
            for (chatOpen in listOf(true, false)) {
                for ((original, translateOn) in listOf("" to true, "Hello" to true, "" to false, "Hello" to false)) {
                    val fixture = if (chatOpen) mountedFixture() else fixture(attachConversationController = false)
                    val app = fixture.appState
                    val token = sendEditedTranslation(app, original)
                    val platform = DictationForegroundTestPlatform()
                    val dictation = record(app, platform)
                    if (!translateOn) app.translation().setOpen(false)
                    app.composerDraftExpansionBridge.restoreAfterTerminalFailure(token)

                    dictation.send()
                    platform.listener.onResult("dictated")
                    withTimeout(WAIT_MS) {
                        while (dictation.state !is ConversationDictationState.Idle) delay(1L)
                        while (!translateOn && fixture.calls.send.get() == 0) delay(1L)
                    }

                    val case = "chat open: $chatOpen, original: '$original', Translate on: $translateOn"
                    val together = "$original dictated".trim()
                    val draft = app.draftFor(ACCOUNT_REF, GROUP_ID).orEmpty()
                    assertEquals(case, if (translateOn) 0 else 1, fixture.calls.tokenSend.get())
                    assertEquals(case, if (translateOn) together else "", draft)
                    if (translateOn) assertEditWaitsBeside(draft, app, case)
                }
            }
        }

    /** An edit that returns after Send was tapped, while the send is still being prepared, stops that send too. */
    @Test
    fun aPreparedSendIsRefusedOnceTheEditReturned() =
        runBlocking {
            val fixture = fixture()
            val app = fixture.appState
            val token = sendEditedTranslation(app, original = "")
            app.composerDraftExpansionBridge.restoreAfterTerminalFailure(token)

            assertFalse(app.sendDictationTranscriptIfOriginUnchanged(dictationRequest(app, "")))
            assertEquals(0, fixture.calls.tokenSend.get())
        }

    /** A composer opened over [draft] still has the edit, with Translate on, and does not offer to send it. */
    private fun CoroutineScope.assertEditWaitsBeside(
        draft: String,
        app: WhiteNoiseAppState,
        case: String,
    ) {
        app.translation().open(opened = Any(), original = draft)
        val composer =
            ComposerTranslationState(
                scope = this,
                engine = { error("an edit needs no engine") },
                ownerCurrent = { true },
                initialTarget = "de",
                edits = ConversationUnsavedEdits({ app.translation() }),
            )
        composer.update(draft)
        assertEquals(case, "Moin", composer.edit?.text)
        assertTrue(case, composer.editOutdated(draft))
        assertNull(case, composer.outgoingFor(draft))
    }

    /** Takes an edited translation of [original] out of the draft, as an accepted send that is still pending does. */
    private fun sendEditedTranslation(
        app: WhiteNoiseAppState,
        original: String,
    ): DraftSendClearToken {
        app.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue(original, TextRange(original.length)))
        val edit = ComposerTranslationEdit(original, "de", "Moin")
        app.translation().change(edit)
        val bridge = app.composerDraftExpansionBridge
        val token = checkNotNull(bridge.captureForSend(ACCOUNT_REF, GROUP_ID))
        app.translation().accept(edit, from = this)
        bridge.hideForPendingSend(token)
        return token
    }

    /** The edited translation of the fixture's chat. */
    private fun WhiteNoiseAppState.translation() = composerDraftExpansionBridge.translations.of(ACCOUNT_REF, GROUP_ID)

    /** Starts a dictation in the emptied composer over the app's own draft and send path. */
    private fun CoroutineScope.record(
        app: WhiteNoiseAppState,
        platform: DictationForegroundTestPlatform,
    ): ConversationDictationController {
        val dictation =
            ConversationDictationController(
                platform = platform,
                readDraft = app.dictation::conversationDictationDraftSnapshot,
                writeDraft = app.composerDraftExpansionBridge::writeDraftIfCurrent,
                providerDisclosureAccepted = { true },
                markProviderDisclosureAccepted = {},
                targetValidationScope = this,
                sendTranscriptIfOriginUnchanged = app::sendDictationTranscriptIfOriginUnchanged,
            )
        dictation.requestStart(ACCOUNT_REF, GROUP_ID, TextFieldValue(""))
        return dictation
    }

    private companion object {
        const val WAIT_MS = 15_000L
    }
}
