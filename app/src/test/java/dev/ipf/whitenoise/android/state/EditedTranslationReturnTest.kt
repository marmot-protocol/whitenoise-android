package dev.ipf.whitenoise.android.state

import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.state.SendScenarioFixtures.ACCOUNT_REF
import dev.ipf.whitenoise.android.state.SendScenarioFixtures.GROUP_ID
import dev.ipf.whitenoise.android.state.SendScenarioFixtures.OTHER_GROUP_ID
import dev.ipf.whitenoise.android.state.SendScenarioFixtures.appState
import dev.ipf.whitenoise.android.state.SendScenarioFixtures.sentSummary
import dev.ipf.whitenoise.android.state.SendScenarioFixtures.textController
import dev.ipf.whitenoise.android.translation.ComposerTranslationEdit
import dev.ipf.whitenoise.android.translation.ComposerTranslationPreview
import dev.ipf.whitenoise.android.translation.ComposerTranslationState
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerDraftTranslationSync
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerTextState
import dev.ipf.whitenoise.android.ui.conversation.composer.rememberConversationComposerTextState
import dev.ipf.whitenoise.android.ui.conversation.composer.rememberTranslation
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** An original that comes back to the composer brings the translation the person edited for it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class EditedTranslationReturnTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    /** Counts the times the chat was opened. */
    private var shown by mutableStateOf(0)

    /** Advances as the app does when a stored draft is ready to show again in the open chat. */
    private var draftRevision by mutableStateOf(0)
    private lateinit var composer: ComposerTextState
    private lateinit var translation: ComposerTranslationState

    /** A refused message returns with its edit. A newer edit, made while it was sent, is not replaced. */
    @Test
    fun aRefusedMessageReturnsWithItsEditedTranslation() =
        runTest {
            lateinit var controller: ConversationController
            for (newer in listOf(null, EDIT.copy(text = "Moin moin"))) {
                val state = appState()
                state.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue(DRAFT))
                controller =
                    refusingController(state) {
                        assertNull("the accepted message left the composer", controller.unsavedEdits.translation)
                        newer?.let(controller.unsavedEdits::changeTranslation)
                    }
                try {
                    show(controller)
                    controller.unsavedEdits.changeTranslation(EDIT)
                    sendFromComposer(state, controller)
                    show(controller)

                    if (newer == null) assertEquals(DRAFT, composer.valueState.value.text)
                    assertEquals(newer ?: EDIT, controller.unsavedEdits.translation)
                } finally {
                    controller.onCleared()
                }
            }
        }

    /**
     * An edit kept after its original was emptied has no text to return with, so the refusal itself returns it. It
     * stays away while the message is pending, from newer text, and from a newer edit.
     */
    @Test
    fun aRefusedMessageWithAnEmptyOriginalReturnsItsEditedTranslation() =
        runTest {
            lateinit var controller: ConversationController
            val kept = EDIT.copy(source = "")
            val newerEdit = kept.copy(text = "Moin moin")
            for ((typed, newer) in listOf("" to null, "" to newerEdit, "Bye" to null)) {
                val state = appState()
                controller =
                    refusingController(state) {
                        show(controller)
                        assertNull("a pending message stays out of the composer", controller.unsavedEdits.translation)
                        newer?.let(controller.unsavedEdits::changeTranslation)
                        if (typed.isNotEmpty()) state.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue(typed))
                    }
                try {
                    show(controller)
                    controller.unsavedEdits.changeTranslation(kept)
                    sendFromComposer(state, controller, original = "")
                    show(controller)

                    assertEquals(typed, composer.valueState.value.text)
                    assertEquals(newer ?: kept.takeIf { typed.isEmpty() }, controller.unsavedEdits.translation)
                } finally {
                    controller.onCleared()
                }
            }
        }

    /**
     * A chat opened again while its message is still being sent starts with Translate off. The refusal shows the edit
     * there, unless the person turned Translate off themselves, which only sets it aside.
     */
    @Test
    fun aChatReopenedWhileSendingShowsTheEditOnceTheMessageIsRefused() =
        runTest {
            lateinit var controller: ConversationController
            for ((original, turnedOff) in listOf(DRAFT to false, "" to false, DRAFT to true, "" to true)) {
                val state = appState()
                state.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue(original))
                controller =
                    refusingController(state) {
                        show(controller)
                        composeRule.onNodeWithTag(TRANSLATION_TAG).assertDoesNotExist()
                        if (turnedOff) turnTranslateOnAndOff()
                    }
                try {
                    show(controller)
                    composeRule.runOnIdle {
                        controller.unsavedEdits.changeTranslation(EDIT.copy(source = original))
                    }
                    composeRule.onNodeWithTag(TRANSLATION_TAG).assertExists()
                    sendFromComposer(state, controller, original)
                    draftRevision += 1
                    composeRule.waitForIdle()

                    assertEquals(original, composer.valueState.value.text)
                    assertEquals(EDIT.copy(source = original, open = !turnedOff), controller.unsavedEdits.translation)
                    assertEquals(!turnedOff, translation.active)
                    if (turnedOff) {
                        composeRule.onNodeWithTag(TRANSLATION_TAG).assertDoesNotExist()
                    } else {
                        composeRule.onNode(hasTestTag(TRANSLATION_TAG) and hasText(EDIT.text)).assertExists()
                        assertEquals(EDIT.text, translation.outgoingFor(original))
                    }
                } finally {
                    controller.onCleared()
                }
            }
        }

    /**
     * Editing a sent message turns Translate off and keeps the refused draft out of the composer until that edit ends.
     * The field is then empty for a moment, which must not drop the edit that came back.
     */
    @Test
    fun aRefusalWhileEditingAnotherMessageKeepsTheEditedTranslation() =
        runTest {
            for (original in listOf(DRAFT, "")) {
                val state = appState()
                state.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue(original))
                val controller =
                    refusingController(state) {
                        composer.beginEdit("sent-message", "Sent earlier")
                        translation.close()
                        composeRule.waitForIdle()
                    }
                try {
                    show(controller)
                    composeRule.runOnIdle { controller.unsavedEdits.changeTranslation(EDIT.copy(source = original)) }
                    composeRule.waitForIdle()
                    sendFromComposer(state, controller, original)
                    composer.finishEdit()
                    composeRule.waitForIdle()
                    assertEquals("", composer.valueState.value.text)
                    draftRevision += 1
                    composeRule.waitForIdle()

                    assertEquals(original, composer.valueState.value.text)
                    assertEquals(EDIT.copy(source = original, open = false), controller.unsavedEdits.translation)
                    turnTranslateOn()
                    assertEquals(EDIT.text, translation.outgoingFor(original))
                } finally {
                    controller.onCleared()
                }
            }
        }

    /** Turning Translate off while Send still looks up its agent does not lose the edit when the message is refused. */
    @Test
    fun turningTranslateOffBeforeTheMessageIsAcceptedKeepsTheEdit() =
        runTest {
            for (original in listOf(DRAFT, "")) {
                val state = appState()
                state.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue(original))
                lateinit var controller: ConversationController
                controller =
                    refusingController(state) {
                        assertNull("the accepted message left the composer", controller.unsavedEdits.translation)
                    }
                try {
                    show(controller)
                    composeRule.runOnIdle { controller.unsavedEdits.changeTranslation(EDIT.copy(source = original)) }
                    composeRule.waitForIdle()
                    sendFromComposer(state, controller, original) { translation.toggle() }
                    draftRevision += 1
                    composeRule.waitForIdle()

                    assertEquals(original, composer.valueState.value.text)
                    assertEquals(EDIT.copy(source = original, open = false), controller.unsavedEdits.translation)
                    turnTranslateOn()
                    assertEquals(EDIT.text, translation.outgoingFor(original))
                } finally {
                    controller.onCleared()
                }
            }
        }

    /**
     * With Translate off, a keyboard can change the text and send it before the composer drops the translation set
     * aside for the earlier text. When that message is refused, the old translation must not pass for the new text's.
     */
    @Test
    fun aTranslationSetAsideForEarlierTextIsNotReturnedForTheTextThatWasSent() =
        runTest {
            val changed = "$DRAFT there"
            val setAside = EDIT.copy(open = false)
            val state = appState()
            state.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue(DRAFT))
            val controller = refusingController(state) {}
            try {
                show(controller)
                controller.unsavedEdits.changeTranslation(setAside)
                composeRule.waitForIdle()
                composer.updateValueFromUser(TextFieldValue(changed))
                state.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue(changed))
                assertEquals("the composer has not reacted yet", setAside, controller.unsavedEdits.translation)
                sendFromComposer(state, controller, original = changed, delivered = changed)
                assertEquals(setAside, controller.unsavedEdits.translation)
                draftRevision += 1
                composeRule.waitForIdle()

                assertEquals(changed, composer.valueState.value.text)
                turnTranslateOn()
                assertNull(translation.edit)
                assertNull(translation.outgoingFor(changed))
            } finally {
                controller.onCleared()
            }
        }

    /** A message MDK took over is gone with its edit, also for the same words typed again or an emptied original. */
    @Test
    fun aSentMessageLeavesNoEditedTranslation() =
        runTest {
            for (original in listOf(DRAFT, "")) {
                val state = appState()
                state.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue(original))
                val controller = textController(state) { _, _, _, _ -> sentSummary() }
                try {
                    show(controller)
                    controller.unsavedEdits.changeTranslation(EDIT.copy(source = original))
                    sendFromComposer(state, controller, original)
                    state.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue(original))
                    show(controller)

                    assertEquals(original, composer.valueState.value.text)
                    assertNull(controller.unsavedEdits.translation)
                } finally {
                    controller.onCleared()
                }
            }
        }

    /** The edit belongs to the draft of its own chat, so a new controller finds it and signing out drops it. */
    @Test
    fun anEditedTranslationStaysWithItsChatUntilTheAccountIsRemoved() {
        val state = appState()
        val closed = textController(state) { _, _, _, _ -> sentSummary() }
        closed.unsavedEdits.changeTranslation(EDIT)
        closed.onCleared()
        val reopened = textController(state) { _, _, _, _ -> sentSummary() }
        val otherGroup = SendScenarioFixtures.group().copy(groupIdHex = OTHER_GROUP_ID)
        val other = textController(state, otherGroup) { _, _, _, _ -> sentSummary() }
        assertEquals(EDIT, reopened.unsavedEdits.translation)
        assertNull(other.unsavedEdits.translation)

        state.composerDraftExpansionBridge.removeAccount(ACCOUNT_REF)
        assertNull(reopened.unsavedEdits.translation)
        reopened.onCleared()
        other.onCleared()
    }

    /**
     * A controller whose sends are refused after [whileSending] ran. A send reports whatever is thrown there as its
     * own failure, so [sendFromComposer] rethrows it to the test.
     */
    private fun refusingController(
        state: WhiteNoiseAppState,
        whileSending: () -> Unit,
    ): ConversationController =
        textController(state) { _, _, _, _ ->
            whilePending = runCatching(whileSending)
            throw MarmotKitException.Publish("relay rejected event")
        }

    /** Turns Translate on in the shown composer, past its one-time notice. */
    private fun turnTranslateOn() =
        composeRule.runOnIdle {
            translation.toggle()
            if (translation.consenting) translation.acceptNotice()
            assertTrue(translation.active)
        }

    /** Turns Translate on in the shown composer and off again. */
    private fun turnTranslateOnAndOff() {
        turnTranslateOn()
        composeRule.runOnIdle { translation.toggle() }
        composeRule.waitForIdle()
    }

    /**
     * Sends [delivered] from the shown composer and clears that composer as the message appears. [whilePreparing] runs
     * between the tap on Send and that moment.
     */
    private suspend fun sendFromComposer(
        state: WhiteNoiseAppState,
        controller: ConversationController,
        original: String = DRAFT,
        delivered: String = EDIT.text,
        whilePreparing: () -> Unit = {},
    ) {
        val token = composer.acceptanceToken()
        whilePreparing()
        state.sendConversationText(
            controller,
            delivered,
            composerPrompt = ComposerAgentPrompt(delivered, draftText = original, exactText = true),
            onAccepted = { assertTrue(composer.clearAccepted(token)) },
        )
        whilePending.getOrThrow()
    }

    /** Shows a new composer over the stored draft of [controller]'s chat, as opening that chat does. */
    private fun show(controller: ConversationController) {
        if (shown == 0) composeRule.setContent { shownController?.let { key(shown) { Compose(it) } } }
        shownController = controller
        shown += 1
        composeRule.waitForIdle()
    }

    private var whilePending = Result.success(Unit)
    private var shownController by mutableStateOf<ConversationController?>(null)

    /** The production composer and translation owners over the draft as it is stored now. */
    @Composable
    @Suppress("FunctionNaming")
    private fun Compose(controller: ConversationController) {
        val draft = controller.appState.draftFor(ACCOUNT_REF, GROUP_ID).orEmpty()
        composer = controller.rememberConversationComposerTextState(TextFieldValue(draft), draftRevision)
        translation = checkNotNull(composer.rememberTranslation(controller.appState, ACCOUNT_REF, GROUP_ID, null))
        ComposerDraftTranslationSync(translation, composer, dictating = false)
        if (translation.active) ComposerTranslationPreview(translation, composer.valueState.value.text)
    }

    private companion object {
        const val DRAFT = "Hello"
        const val TRANSLATION_TAG = "composer.translation.text"
        val EDIT = ComposerTranslationEdit(DRAFT, "de", "Moin")
    }
}
