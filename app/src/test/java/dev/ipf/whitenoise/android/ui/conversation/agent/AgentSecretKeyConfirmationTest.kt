package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.OutgoingSecretKind
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.core.agent.AgentQuestion
import dev.ipf.whitenoise.android.core.agent.AgentQuestionAnswer
import dev.ipf.whitenoise.android.core.agent.AgentQuestionOption
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.ui.conversation.composer.COMPOSER_SECRET_DIALOG_CANCEL_TAG
import dev.ipf.whitenoise.android.ui.conversation.composer.COMPOSER_SECRET_DIALOG_REMOVE_TAG
import dev.ipf.whitenoise.android.ui.conversation.composer.COMPOSER_SECRET_DIALOG_SEND_ANYWAY_TAG
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A private key typed as the answer to a secret question leaves the card only after the composer's confirmation. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AgentSecretKeyConfirmationTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val sent = mutableListOf<AgentRequest.Questions>()
    private val lifecycleOwner = FakeLifecycleOwner()
    private var admits = true
    private var item by mutableStateOf(secretItem())
    private var actions by mutableStateOf(
        AgentItemActions(
            agentName = "Agent",
            enabled = true,
            secretAnswers = true,
            viewerPubkeyHex = "b1".repeat(32),
            onSendSecret = { request, onAdmitted ->
                sent += request as AgentRequest.Questions
                onAdmitted(admits)
                true
            },
        ),
    )

    /** Send holds the key back and asks; Send anyway hands it over once and empties the field. */
    @Test
    fun keyIsSentOnceAfterConfirmation() {
        showCard()
        typeAndSend("Use $SAMPLE_NSEC")
        assertAsking()

        composeRule.onNodeWithTag(COMPOSER_SECRET_DIALOG_SEND_ANYWAY_TAG).performClick()

        assertNotAsking()
        assertEquals(listOf("Use $SAMPLE_NSEC"), sentTexts())
        sendButton().assertIsNotEnabled()
    }

    /** An encrypted key in a secret answer shows the answer-specific encrypted-key title rather than message copy. */
    @Test
    fun encryptedKeyAnswerShowsAnswerSpecificTitle() {
        showCard()
        typeAndSend(SAMPLE_NCRYPTSEC)
        assertAsking(titleRes = R.string.agent_secret_send_title_ncryptsec)
        composeRule.onNodeWithTag(COMPOSER_SECRET_DIALOG_CANCEL_TAG).performClick()
        assertNotAsking()
    }

    /** Cancel sends nothing and keeps the answer, so the next Send asks again. */
    @Test
    fun cancelSendsNothingAndKeepsTheAnswer() {
        showCard()
        typeAndSend(SAMPLE_NSEC)
        composeRule.onNodeWithTag(COMPOSER_SECRET_DIALOG_CANCEL_TAG).performClick()
        assertNotAsking()
        assertEquals(emptyList<String>(), sentTexts())

        sendButton().performClick()
        assertAsking()
    }

    /** Remove key sends nothing; what is left of the answer then goes out without a question. */
    @Test
    fun removeKeyKeepsTheRestOfTheAnswer() {
        showCard()
        typeAndSend("staging $SAMPLE_NSEC")
        composeRule.onNodeWithTag(COMPOSER_SECRET_DIALOG_REMOVE_TAG).performClick()
        assertNotAsking()
        assertEquals(emptyList<String>(), sentTexts())

        sendButton().performClick()
        assertNotAsking()
        assertEquals(listOf("staging"), sentTexts())
    }

    /** An attempt that was not admitted keeps the key in the field, and trying again asks again. */
    @Test
    fun retryAfterAFailedSendAsksAgain() {
        admits = false
        showCard()
        typeAndSend(SAMPLE_NSEC)
        composeRule.onNodeWithTag(COMPOSER_SECRET_DIALOG_SEND_ANYWAY_TAG).performClick()
        composeRule.runOnIdle { assertEquals(1, sent.size) }

        sendButton().performClick()
        assertAsking(alreadySent = 1)
    }

    /** Passwords, public keys and chosen options are answered as before, without a confirmation. */
    @Test
    fun answersWithoutAKeyAreSentAtOnce() {
        val option = AgentQuestionOption("o1", "Use the saved one", null)
        item = secretItem(options = listOf(option))
        showCard()
        val npub = "npub1" + "q".repeat(58)
        listOf("correct horse battery", npub).forEach { typeAndSend(it) }
        composeRule.onNodeWithText(option.label).performClick()
        sendButton().performClick()

        assertNotAsking()
        assertEquals(listOf("correct horse battery", npub, null), sentTexts())
        val chosen = sent.last().answers.single()
        assertEquals(listOf("o1"), chosen.optionIds)
    }

    /** Another account, a revised question or a chat that can no longer send each take the dialog away unsent. */
    @Test
    fun changedOwnerWithdrawsTheDialog() {
        val open = actions
        val changes =
            listOf(
                { actions = open.copy(viewerPubkeyHex = "b2".repeat(32)) },
                { item = item.copy(version = item.version + 1) },
                { actions = open.copy(enabled = false) },
            )
        showCard()
        composeRule.onNode(hasSetTextAction()).performTextInput(SAMPLE_NSEC)
        changes.forEach { change ->
            sendButton().performClick()
            assertAsking()
            composeRule.runOnIdle(change)
            assertNotAsking()
            composeRule.runOnIdle { actions = open }
            assertNotAsking()
        }
        assertEquals(emptyList<String>(), sentTexts())
    }

    /** Leaving the app takes the dialog away along with the typed key. */
    @Test
    fun backgroundWithdrawsTheDialog() {
        showCard()
        typeAndSend(SAMPLE_NSEC)
        assertAsking()
        composeRule.runOnUiThread { lifecycleOwner.stop() }

        assertNotAsking()
        sendButton().assertIsNotEnabled()
        assertEquals(emptyList<String>(), sentTexts())
    }

    /** Only secret answers are confirmed, and never when the send is refused for a key in an ordinary answer. */
    @Test
    fun onlyAnAnswerThatCanBeSentIsConfirmed() {
        val question =
            AgentItemBody.Question(
                answerViaMessage = false,
                questions = listOf(asked("s1"), asked("s2"), asked("open").copy(secret = false)),
                answers = null,
            )
        val encrypted = "ncryptsec1" + "q".repeat(152)

        /** The kind found when the two secret answers and the ordinary one hold these texts. */
        fun kind(
            first: String,
            second: String,
            open: String,
        ) = secretAnswerKeyKind(
            question,
            listOf("s1" to first, "s2" to second, "open" to open).map { (id, text) ->
                AgentQuestionAnswer(id, emptyList(), text)
            },
        )
        assertNull(kind("one", "two", "three"))
        assertEquals(OutgoingSecretKind.EncryptedPrivateKey, kind(encrypted, "two", "three"))
        assertEquals(OutgoingSecretKind.PrivateKey, kind(encrypted, SAMPLE_NSEC, "three"))
        assertNull("the ordinary answer is refused", kind(SAMPLE_NSEC, "two", SAMPLE_NSEC))
        assertNull("the ordinary answer is refused", kind("one", "two", SAMPLE_NSEC))
    }

    /** Shows the card of [item] with [actions], in a lifecycle the test controls. */
    private fun showCard() =
        composeRule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
                    AgentQuestionCard(item = item, actions = actions)
                }
            }
        }

    /** Types [text] into the open answer and presses Send answer. */
    private fun typeAndSend(text: String) {
        composeRule.onNode(hasSetTextAction()).performTextInput(text)
        sendButton().performClick()
    }

    /** The button that sends the answer. */
    private fun sendButton() = composeRule.onNodeWithText(composeRule.activity.getString(R.string.agent_question_send))

    /** The confirmation is shown with [titleRes], and no more than [alreadySent] answers have left. */
    private fun assertAsking(
        alreadySent: Int = 0,
        titleRes: Int = R.string.agent_secret_send_title_nsec,
    ) {
        val title = composeRule.activity.getString(titleRes)
        composeRule.onNodeWithText(title).assertIsDisplayed()
        composeRule.runOnIdle { assertEquals("nothing leaves before the answer", alreadySent, sent.size) }
    }

    /** The confirmation is not shown. */
    private fun assertNotAsking() {
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(COMPOSER_SECRET_DIALOG_SEND_ANYWAY_TAG).assertDoesNotExist()
    }

    /** The typed text of each answer sent so far. */
    private fun sentTexts(): List<String?> = composeRule.runOnIdle { sent.map { it.answers.single().text } }

    private class FakeLifecycleOwner : LifecycleOwner {
        private val registry = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
        override val lifecycle: Lifecycle get() = registry

        /** Sends the app to the background. */
        fun stop() = registry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
    }

    private companion object {
        val SAMPLE_NSEC = "nsec1" + "q".repeat(58)
        val SAMPLE_NCRYPTSEC = "ncryptsec1" + "q".repeat(152)

        /** A secret question that takes typed text, and [options] if there are any. */
        fun asked(
            id: String,
            options: List<AgentQuestionOption> = emptyList(),
        ) = AgentQuestion(
            id = id,
            header = null,
            text = "Which key should I use?",
            options = options,
            multiple = false,
            allowText = true,
            secret = true,
        )

        /** A waiting agent item that asks one secret question. */
        fun secretItem(options: List<AgentQuestionOption> = emptyList()) =
            AgentItem(
                rowId = "row-secret-key",
                agentPubkeyHex = "aa".repeat(32),
                version = 1L,
                state = AgentItemState.Waiting,
                title = "Key",
                text = "Which key should I use?",
                itemId = "item-1",
                session = "sess-1",
                turn = "turn-1",
                body =
                    AgentItemBody.Question(
                        answerViaMessage = false,
                        questions = listOf(asked("q", options)),
                        answers = null,
                    ),
            )
    }
}
