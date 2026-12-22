package dev.ipf.whitenoise.android.ui.conversation.agent

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import dev.ipf.marmotkit.AgentItemStateFfi
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.ChatListUpdateTriggerFfi
import dev.ipf.marmotkit.LocalSendAcceptanceFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.RuntimeProjectionUpdateFfi
import dev.ipf.marmotkit.TimelineMessageChangeFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelineProjectionUpdateFfi
import dev.ipf.marmotkit.TimelineRemoveReasonFfi
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.state.AgentRequestStatus
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.forgetAccountRuntimeMirrors
import dev.ipf.whitenoise.android.state.nativeBoundary
import dev.ipf.whitenoise.android.state.removeComposerExpansionForGroup
import dev.ipf.whitenoise.android.state.removeDeletedMessageMedia
import dev.ipf.whitenoise.android.state.removedNotificationMessages
import dev.ipf.whitenoise.android.state.retainedAgentRequestProgress
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/** An unfinished ordinary answer outlives its card, while a secret one never leaves it (#5976). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h1000dp-mdpi")
class AgentQuestionDraftCoverageTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val harness = AgentTranscriptHarness()

    /** Scrolling the card far away and back keeps the typed text and the ticked option. */
    @Test
    fun scrollingTheCardAwayKeepsTheAnswer() {
        val chat = Chat()
        show(chat)
        answer()

        scrollTo(chat, FILLER_ROWS)
        composeRule.onNodeWithText(KITCHEN).assertDoesNotExist()
        scrollTo(chat, 0)

        assertAnswerKept()
    }

    /** Leaving the chat drops its list and controller; opening it again brings the answer back. */
    @Test
    fun leavingAndReopeningTheChatKeepsTheAnswer() {
        val chat = Chat()
        show(chat)
        answer()

        chat.reopen()

        assertAnswerKept()
    }

    /** Once no card shows the answer its undo history goes, since that can hold far more text than the bound allows. */
    @OptIn(ExperimentalFoundationApi::class)
    @Test
    fun undoHistoryGoesWithTheCard() {
        val chat = Chat()
        show(chat)
        answer()
        val drafts = chat.appState.retainedConversationStates.questionDrafts
        val key = AgentQuestionKey(ACCOUNT, chat.controller.group.groupIdHex, chat.row.messageIdHex)
        val field = drafts.draftFor(key).field("note")
        assertTrue(composeRule.runOnIdle { field.undoState.canUndo })

        chat.close()

        assertFalse(composeRule.runOnIdle { field.undoState.canUndo })
        assertEquals(NOTE, field.text.toString())
    }

    /** A recreated Activity shows the answer again. */
    @Test
    fun recreatingTheActivityKeepsTheAnswer() {
        val chat = Chat()
        show(chat)
        answer()

        composeRule.activityRule.scenario.recreate()
        show(chat)

        assertAnswerKept()
    }

    /** Switching to another account and back keeps the answer, and the other account never sees it in the same chat. */
    @Test
    fun anotherAccountInTheSameChatStartsEmpty() {
        val chat = Chat()
        show(chat)
        answer()

        chat.reopenAs(OTHER_ACCOUNT)
        assertAnswerEmpty()

        chat.reopenAs(ACCOUNT)
        assertAnswerKept()
    }

    /** A send that fails leaves the answer on the card, ready to send again. */
    @Test
    fun failedSendKeepsTheAnswer() {
        val chat = Chat()
        show(chat)
        answer()

        composeRule.onNodeWithText(SEND).assertIsEnabled().performClick()
        awaitMain { chat.appState.toast != null && chat.status() == AgentRequestStatus.Idle }

        assertAnswerKept()
        composeRule.onNodeWithText(SEND).assertIsEnabled()
    }

    /** An admitted answer can still fail to arrive, so it stays until the agent closes the question. */
    @Test
    fun sentAnswerIsClearedOnceTheAgentClosesTheQuestion() {
        val sent = CopyOnWriteArrayList<String>()
        val chat = Chat(acceptingNative(sent))
        show(chat)
        answer()

        composeRule.onNodeWithText(SEND).performClick()
        awaitMain { chat.status() == AgentRequestStatus.AwaitingAgent }
        assertEquals(1, sent.size)
        chat.reopen()
        composeRule.onNodeWithText(NOTE).assertExists()
        composeRule.onNodeWithText(KITCHEN).assertIsOn()
        composeRule.onNodeWithText(SEND).assertIsNotEnabled()

        chat.update(questionRow(state = AgentItemStateFfi.DONE))
        composeRule.onNodeWithText(KITCHEN).assertDoesNotExist()
        chat.update(questionRow())
        assertAnswerEmpty()
    }

    /** A question answered elsewhere or deleted while its card is out of view loses its unfinished answer. */
    @Test
    fun questionClosedOutOfViewLosesTheAnswer() {
        val chat = Chat()
        show(chat)
        val closings = listOf(questionRow(state = AgentItemStateFfi.DONE), questionRow().copy(deleted = true))
        closings.forEach { closed ->
            answer()
            scrollTo(chat, FILLER_ROWS)

            chat.update(closed)
            chat.update(questionRow())

            scrollTo(chat, 0)
            assertAnswerEmpty()
        }
    }

    /** Secret text and options go with the card, never reach saved state, and leave the ordinary answer in place. */
    @Test
    fun secretAnswersNeverOutliveTheCard() {
        val chat = Chat()
        chat.row = mixedRow()
        show(chat)
        answer()
        answerSecrets()
        val saved = composeRule.runOnIdle { chat.registry.performSave().toString() }
        assertFalse(saved, TOKEN in saved || NOTE in saved)

        chat.reopen()
        assertAnswerKept()
        assertSecretsEmpty()

        answerSecrets()
        scrollTo(chat, FILLER_ROWS)
        scrollTo(chat, 0)
        assertAnswerKept()
        assertSecretsEmpty()

        answerSecrets()
        composeRule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        composeRule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        composeRule.waitForIdle()
        assertAnswerKept()
        assertSecretsEmpty()
    }

    /** An id asked both as secret and as ordinary counts as secret, on the card as well as after it. */
    @Test
    fun duplicateIdWithASecretQuestionIsNotKept() {
        val chat = Chat()
        chat.row = questionRow(listOf(note(secret = true), note()))
        show(chat)
        composeRule.onAllNodes(hasSetTextAction())[0].performTextInput(TOKEN)
        composeRule.onAllNodes(hasSetTextAction() and !isPassword).assertCountEquals(0)

        chat.reopen()
        chat.update(questionRow(listOf(note())))

        composeRule.onNodeWithText(TOKEN).assertDoesNotExist()
    }

    /** A question that turned secret and back while the chat was closed starts empty both times. */
    @Test
    fun secrecyChangeWhileAwayStartsEmpty() {
        val chat = Chat()
        show(chat)
        answer()

        chat.close()
        chat.row = questionRow(listOf(note(secret = true), rooms()))
        chat.reopen()
        composeRule.onNodeWithText(NOTE).assertDoesNotExist()
        composeRule.onNodeWithText(SEND).assertIsNotEnabled()

        chat.close()
        chat.row = questionRow()
        chat.reopen()
        composeRule.onNodeWithText(NOTE).assertDoesNotExist()
        composeRule.onNodeWithText(KITCHEN).assertIsOn()
    }

    /** An option the agent withdrew while the chat was closed is unticked, and stays so if it is offered again. */
    @Test
    fun optionWithdrawnWhileAwayIsPruned() {
        val chat = Chat()
        show(chat)
        answer()

        chat.close()
        chat.row = questionRow(listOf(note(), rooms(HALL)))
        chat.reopen()
        noteField().assertTextContains(NOTE)
        composeRule.onNodeWithText(HALL).assertIsOff()
        composeRule.onNodeWithText(SEND).assertIsNotEnabled()

        chat.update(questionRow())
        composeRule.onNodeWithText(KITCHEN).assertIsOff()
    }

    /** A version of the question that came and went while its card was out of view still counts. */
    @Test
    fun changesOutOfViewReachTheAnswer() {
        val chat = Chat()
        show(chat)
        answer()
        scrollTo(chat, FILLER_ROWS)

        chat.update(questionRow(listOf(note(secret = true), rooms(HALL))))
        chat.update(questionRow())

        scrollTo(chat, 0)
        assertAnswerEmpty()
    }

    /** A question MDK pruned takes its answer along. One that only left the loaded window keeps it. */
    @Test
    fun removedQuestionLosesTheAnswer() {
        val chat = Chat()
        show(chat)
        answer()
        chat.close()

        remove(chat, TimelineRemoveReasonFfi.NO_LONGER_MATCHES_QUERY)
        chat.reopen()
        assertAnswerKept()

        chat.close()
        remove(chat, TimelineRemoveReasonFfi.PRUNED)
        chat.reopen()
        assertAnswerEmpty()
    }

    /** The transcript and the activity sheet edit one answer, which outlives whichever closes first. */
    @Test
    fun twoCardsForOneQuestionShareTheAnswer() {
        val chat = Chat()
        chat.sheetOpen = true
        show(chat)
        noteField().performTextInput(NOTE)
        composeRule.onAllNodesWithText(KITCHEN)[0].performClick()

        composeRule.runOnIdle { chat.sheetOpen = false }
        composeRule.waitForIdle()
        assertAnswerKept()

        scrollTo(chat, FILLER_ROWS)
        scrollTo(chat, 0)
        assertAnswerKept()
    }

    /** The transcript and the activity sheet load rows separately, so only the newer version may drop answers. */
    @Test
    fun anOlderCardKeepsAnswersToTheNewerQuestion() {
        val chat = Chat()
        val offered = arrayOf(KITCHEN, HALL, ATTIC)
        val extra = note().put("id", "extra")
        chat.sheetRow = questionRow(listOf(note(), rooms(*offered), extra), newer = 1)
        chat.sheetOpen = true
        show(chat)
        composeRule.onNodeWithText(ATTIC).performClick()
        composeRule.onAllNodes(hasSetTextAction())[1].performTextInput(NOTE)

        chat.update(questionRow().copy(timelineAt = 7uL))
        composeRule.onNodeWithText(ATTIC).assertIsOn()
        composeRule.onNodeWithText(NOTE).assertExists()
        chat.update(questionRow(state = AgentItemStateFfi.DONE))
        composeRule.onNodeWithText(ATTIC).assertIsOn()

        chat.update(questionRow(newer = 2))
        composeRule.onNodeWithText(ATTIC).assertIsOff()
        composeRule.onNodeWithText(NOTE).assertDoesNotExist()
    }

    /** Closing an untouched second card does not detach the one that stays, whose later typing is kept. */
    @Test
    fun closingAnEmptySecondCardKeepsLaterTyping() {
        val chat = Chat()
        chat.sheetOpen = true
        show(chat)
        composeRule.runOnIdle { chat.sheetOpen = false }
        composeRule.waitForIdle()

        answer()
        chat.reopen()

        assertAnswerKept()
    }

    /** Sign-out and wipe forget that account's answers only; removing a chat forgets the answers in it. */
    @Test
    fun endedAccountsAndRemovedChatsForgetTheirAnswers() {
        val chat = Chat()
        show(chat)
        answer()
        chat.reopenAs(OTHER_ACCOUNT)
        answer()
        chat.close()

        chat.appState.forgetAccountRuntimeMirrors(OTHER_ACCOUNT)
        chat.reopen()
        assertAnswerEmpty()
        chat.reopenAs(ACCOUNT)
        assertAnswerKept()

        chat.close()
        chat.appState.removeComposerExpansionForGroup(ACCOUNT, AgentRecordingFixtures.GROUP_ID)
        chat.reopen()
        assertAnswerEmpty()
    }

    /** Both ways an account leaves the device reach the owner's cleanup. */
    @Test
    fun signOutAndWipeForgetAnswers() {
        val appState = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AppState.kt")
        assertTrue("forgetAccountRuntimeMirrors(account)" in appState.functionBody("clearSignedOutAccountMemory"))
        assertTrue("forgetAccountRuntimeMirrors(wipedRef)" in appState.functionBody("finishRevokedAccountWipe"))
    }

    /** Shows [chat] in the current Activity, which may be a recreated one. */
    private fun show(chat: Chat) {
        composeRule.activityRule.scenario.onActivity { it.setContent { chat.Content() } }
        composeRule.waitForIdle()
    }

    /** Types a note and ticks one of the two rooms. */
    private fun answer() {
        noteField().performTextInput(NOTE)
        composeRule.onNodeWithText(KITCHEN).performClick()
        assertAnswerKept()
    }

    /** Runs the cleanup the notification loop starts when MDK removes the question's row for [reason]. */
    private fun remove(
        chat: Chat,
        reason: TimelineRemoveReasonFfi,
    ) {
        val change = TimelineMessageChangeFfi.Remove(chat.row.messageIdHex, reason)
        val trigger = ChatListUpdateTriggerFfi.SNAPSHOT_REFRESH
        val group = AgentRecordingFixtures.GROUP_ID
        val update = TimelineProjectionUpdateFfi(group, emptyList(), listOf(change), null, trigger)
        val event = MarmotEventFfi.ProjectionUpdated(RuntimeProjectionUpdateFfi(ACCOUNT, ACCOUNT, update))
        val cleanup =
            CoroutineScope(Dispatchers.Default).launch {
                removedNotificationMessages(event).forEach {
                    chat.appState.removeDeletedMessageMedia(it.accountRef, it.groupIdHex, it.messageIdHex)
                }
            }
        awaitMain { cleanup.isCompleted }
    }

    /** The note and the ticked room are both on the card, ready to send. */
    private fun assertAnswerKept() {
        noteField().assertTextContains(NOTE)
        composeRule.onNodeWithText(KITCHEN).assertIsOn()
        composeRule.onNodeWithText(HALL).assertIsOff()
    }

    /** The card shows no typed text and no ticked room. */
    private fun assertAnswerEmpty() {
        composeRule.onNodeWithText(NOTE).assertDoesNotExist()
        composeRule.onNodeWithText(KITCHEN).assertIsOff()
        composeRule.onNodeWithText(HALL).assertIsOff()
    }

    /** Types a token and ticks an option in the secret questions of [mixedRow]. */
    private fun answerSecrets() {
        composeRule.onAllNodes(hasSetTextAction())[1].performTextInput(TOKEN)
        composeRule.onNodeWithText(VAULT).performClick()
        composeRule.onNodeWithText(VAULT).assertIsOn()
        composeRule.onNodeWithText(SEND).assertIsEnabled()
    }

    /** The secret questions lost their text, so nothing can be sent, and their options. */
    private fun assertSecretsEmpty() {
        composeRule.onNodeWithText(VAULT).assertIsOff()
        composeRule.onNodeWithText(VAULT).performClick()
        composeRule.onNodeWithText(SEND).assertIsNotEnabled()
        composeRule.onNodeWithText(VAULT).performClick()
    }

    /** Runs main-looper work until [done]. */
    private fun awaitMain(done: () -> Boolean) {
        composeRule.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            done()
        }
        composeRule.waitForIdle()
    }

    /** A masked field. */
    private val isPassword = SemanticsMatcher.keyIsDefined(SemanticsProperties.Password)

    /** The first text field on the card, which is the ordinary note. */
    private fun noteField(): SemanticsNodeInteraction = composeRule.onAllNodes(hasSetTextAction())[0]

    /** Moves the transcript so the row at [index] is on top. A focused field would pin its row, so focus goes first. */
    private fun scrollTo(
        chat: Chat,
        index: Int,
    ) {
        composeRule.runOnIdle { chat.focus.clearFocus() }
        composeRule.runOnIdle { runBlocking { chat.list.scrollToItem(index) } }
        composeRule.waitForIdle()
    }

    /** One conversation screen over an app state that outlives it, as the process does. */
    private inner class Chat(
        marmot: MarmotInterface? = null,
    ) {
        val appState: WhiteNoiseAppState = harness.appState("Claude", marmot)
        var controller: ConversationController by mutableStateOf(harness.controller(appState, group = false))
            private set
        var row by mutableStateOf(questionRow())
        var open by mutableStateOf(true)
        var sheetOpen by mutableStateOf(false)

        /** The version the activity sheet has loaded, when it differs from the transcript's. */
        var sheetRow by mutableStateOf<TimelineMessageRecordFfi?>(null)
        var list = LazyListState()
            private set
        lateinit var focus: FocusManager
            private set
        val registry = SaveableStateRegistry(emptyMap()) { true }

        /** Where the row's request stands. */
        fun status(): AgentRequestStatus = controller.retainedAgentRequestProgress().status(row.messageIdHex)

        /** Publishes [next] as the question's latest version, or its deletion. */
        fun update(next: TimelineMessageRecordFfi) {
            composeRule.runOnIdle { row = next }
            composeRule.waitForIdle()
        }

        /** Closes the screen, then opens it with a new controller and list. */
        fun reopen() {
            close()
            composeRule.runOnIdle {
                controller = harness.controller(appState, group = false)
                list = LazyListState()
                open = true
            }
            composeRule.waitForIdle()
        }

        /** Closes the screen, switches the active account to [account] and opens the same chat there. */
        fun reopenAs(account: String) {
            close()
            composeRule.runOnIdle {
                appState.switchMediaSessionForTest(account)
                appState.runtimeMirrors.blocks.install(BlockListSnapshotFfi(0uL, emptyList()), accountRef = account)
            }
            reopen()
        }

        /** Takes the screen out of composition. */
        fun close() {
            composeRule.runOnIdle { open = false }
            composeRule.waitForIdle()
        }

        /** The transcript with the question on top of enough rows to push it far off screen. */
        @Composable
        fun Content() {
            if (!open) return
            focus = LocalFocusManager.current
            val progress = rememberAgentRequestProgress(controller)
            WhiteNoiseTheme {
                CompositionLocalProvider(
                    LocalAgentRequestProgress provides progress,
                    LocalSaveableStateRegistry provides registry,
                ) {
                    ObserveAgentSettlements(controller, progress, listOf(row))
                    Column {
                        if (sheetOpen) Question(sheetRow ?: row)
                        LazyColumn(state = list) {
                            item(key = "question") { Question(row) }
                            items(FILLER_ROWS + 10) { Box(Modifier.height(200.dp)) }
                        }
                    }
                }
            }
        }

        /** The production row for the version of the question in [row]. */
        @Composable
        private fun Question(row: TimelineMessageRecordFfi) {
            val item = AgentItemReader.input(row)?.let(AgentItemReader::read) ?: return
            AgentItemTimelineRow(
                item,
                controller,
                appState,
                AgentItemRowContext(showSenderName = false, readOnly = false),
            )
        }
    }

    /** A native runtime that admits every request into [sent] and has no message history. */
    private fun acceptingNative(sent: MutableList<String>): MarmotInterface {
        val boundary =
            nativeBoundary { name, _ ->
                when (name) {
                    "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                    "messages" -> emptyList<AppMessageRecordFfi>()
                    else -> error("Unexpected call $name")
                }
            }
        return object : MarmotInterface by boundary {
            /** Accepts the request under one fixed event id. */
            override suspend fun sendCustomEventWithClientToken(
                accountRef: String,
                groupIdHex: String,
                kind: ULong,
                tags: List<List<String>>,
                content: String,
                clientToken: String,
            ): LocalSendAcceptanceFfi {
                sent += content
                return LocalSendAcceptanceFfi(clientToken, "accepted")
            }
        }
    }

    /** Ordinary and secret questions on one card. */
    private fun mixedRow(): TimelineMessageRecordFfi {
        val token = note(secret = true).put("id", "token")
        val places = rooms(VAULT).put("id", "places").put("secret", true)
        return questionRow(listOf(note(), rooms(), token, places))
    }

    /** The recorded question row carrying [questions] in [state], [newer] versions after the recorded one. */
    private fun questionRow(
        questions: List<JSONObject> = listOf(note(), rooms()),
        state: AgentItemStateFfi = AgentItemStateFfi.WAITING,
        newer: Int = 0,
    ): TimelineMessageRecordFfi {
        val recorded = checkNotNull(AgentRecordingFixtures.load("claude_question", events = 3).last().projected)
        val body = JSONObject().put("answer_via", "request").put("questions", JSONArray(questions))
        val fields = JSONObject().put("type", "question").put("body", body)
        val item = checkNotNull(recorded.agentItem)
        val version = item.version + newer.toULong()
        return recorded.copy(agentItem = item.copy(state = state, fieldsJson = fields.toString(), version = version))
    }

    /** A question answered with typed text. */
    private fun note(secret: Boolean = false): JSONObject =
        JSONObject()
            .put("id", "note")
            .put("text", "Anything to add?")
            .put("allow_text", true)
            .put("secret", secret)

    /** A question answered by ticking any of [names]. */
    private fun rooms(vararg names: String = arrayOf(KITCHEN, HALL)): JSONObject =
        JSONObject()
            .put("id", "rooms")
            .put("text", "Which rooms?")
            .put("multiple", true)
            .put("options", JSONArray(names.map { JSONObject().put("id", it.lowercase()).put("label", it) }))

    private companion object {
        const val ACCOUNT = "alice"
        const val OTHER_ACCOUNT = "bob"
        const val NOTE = "Paint the window frames too"
        const val KITCHEN = "Kitchen"
        const val HALL = "Hall"
        const val ATTIC = "Attic"
        const val VAULT = "Vault"
        const val TOKEN = "hunter2"
        const val SEND = "Send answer"
        const val FILLER_ROWS = 40
    }
}
