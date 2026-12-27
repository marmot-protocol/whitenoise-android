package dev.ipf.whitenoise.android.state

import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.state.SendScenarioFixtures.ACCOUNT_REF
import dev.ipf.whitenoise.android.state.SendScenarioFixtures.GROUP_ID
import dev.ipf.whitenoise.android.state.SendScenarioFixtures.OTHER_GROUP_ID
import dev.ipf.whitenoise.android.state.SendScenarioFixtures.appState
import dev.ipf.whitenoise.android.state.SendScenarioFixtures.sentSummary
import dev.ipf.whitenoise.android.state.SendScenarioFixtures.textController
import dev.ipf.whitenoise.android.translation.ComposerTranslationEdit
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerTextState
import dev.ipf.whitenoise.android.ui.conversation.composer.rememberConversationComposerTextState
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

    /** Advances as the app does when a stored draft is ready to show again. */
    private var shown by mutableStateOf(0)
    private lateinit var composer: ComposerTextState

    /** A refused message returns with its edit. A newer edit, made while it was sent, is not replaced. */
    @Test
    fun aRefusedMessageReturnsWithItsEditedTranslation() =
        runTest {
            lateinit var controller: ConversationController
            for (newer in listOf(null, EDIT.copy(text = "Moin moin"))) {
                val state = appState()
                state.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue(DRAFT))
                controller =
                    textController(state) { _, _, _, _ ->
                        assertNull("the accepted message left the composer", controller.unsavedEdits.translation)
                        newer?.let(controller.unsavedEdits::changeTranslation)
                        throw MarmotKitException.Publish("relay rejected event")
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
                    textController(state) { _, _, _, _ ->
                        show(controller)
                        assertNull("a pending message stays out of the composer", controller.unsavedEdits.translation)
                        newer?.let(controller.unsavedEdits::changeTranslation)
                        if (typed.isNotEmpty()) state.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue(typed))
                        throw MarmotKitException.Publish("relay rejected event")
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

    /** Sends the edited translation from the shown composer and clears that composer as the message appears. */
    private suspend fun sendFromComposer(
        state: WhiteNoiseAppState,
        controller: ConversationController,
        original: String = DRAFT,
    ) {
        val token = composer.acceptanceToken()
        state.sendConversationText(
            controller,
            EDIT.text,
            composerPrompt = ComposerAgentPrompt(EDIT.text, draftText = original, exactText = true),
            onAccepted = { assertTrue(composer.clearAccepted(token)) },
        )
    }

    /** Shows a new composer over the stored draft of [controller]'s chat. */
    private fun show(controller: ConversationController) {
        if (shown == 0) composeRule.setContent { shownController?.let { Compose(it) } }
        shownController = controller
        shown += 1
        composeRule.waitForIdle()
    }

    private var shownController by mutableStateOf<ConversationController?>(null)

    /** The production composer owner over the draft as it is stored now. */
    @Composable
    @Suppress("FunctionNaming")
    private fun Compose(controller: ConversationController) {
        val draft = controller.appState.draftFor(ACCOUNT_REF, GROUP_ID).orEmpty()
        composer = controller.rememberConversationComposerTextState(TextFieldValue(draft), shown)
    }

    private companion object {
        const val DRAFT = "Hello"
        val EDIT = ComposerTranslationEdit(DRAFT, "de", "Moin")
    }
}
