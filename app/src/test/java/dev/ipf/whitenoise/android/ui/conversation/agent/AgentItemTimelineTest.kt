package dev.ipf.whitenoise.android.ui.conversation.agent

import dev.ipf.marmotkit.AgentItemStateFfi
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.core.agent.AgentQuestionAnswer
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.core.agent.AgentRequestEncoder
import dev.ipf.whitenoise.android.core.agent.AgentToolKind
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.ui.conversation.conversationTimelineRowVisible
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Reads real recorded sessions the way the transcript does: MDK's rows, with background work in activity. */
class AgentItemTimelineTest {
    /** A finished Codex turn reads each item at its final version: done turn, command output and chosen approval. */
    @Test
    fun finishedCodexTurnReadsEveryItemAtItsLatestVersion() {
        val rows = AgentRecordingFixtures.load("codex_approval_allowed", prompt = "Run greet.py")

        val items = rows.mapNotNull(::read)
        assertEquals(listOf("session", "turn", "tool", "approval"), items.map { it.body.typeName() })
        val turn = items.first { it.body is AgentItemBody.Turn }
        assertEquals(AgentItemState.Done, turn.state)
        assertEquals(9341L, (turn.body as AgentItemBody.Turn).durationMs)
        val tool = items.first { it.body is AgentItemBody.Tool }.body as AgentItemBody.Tool
        assertEquals(AgentToolKind.Command, tool.kind)
        assertEquals(0L, tool.exitCode)
        assertEquals("Hello, world\n", tool.output)
        val approval = items.first { it.body is AgentItemBody.Approval }
        assertEquals(AgentItemState.Done, approval.state)
        assertEquals("c0", (approval.body as AgentItemBody.Approval).answeredChoiceId)
        assertEquals(rows.single { it.record.messageIdHex == approval.rowId }.record.sender, approval.agentPubkeyHex)
    }

    /** Mid-turn, the open approval and question render as action cards with their recorded choices. */
    @Test
    fun openApprovalAndQuestionStayWaitingMidTurn() {
        val approval =
            AgentRecordingFixtures
                .load("codex_approval_allowed", events = 6)
                .mapNotNull(::read)
                .single { it.body is AgentItemBody.Approval }
        assertEquals(AgentItemLayout.ApprovalCard, agentItemLayout(approval))
        assertEquals(
            listOf("Allow once", "Allow, and don't ask again for this command", "Deny and stop", "Deny"),
            (approval.body as AgentItemBody.Approval).choices.map { it.label },
        )

        val question = question(events = 3)
        assertEquals(AgentItemLayout.QuestionCard, agentItemLayout(question))
        val body = question.body as AgentItemBody.Question
        assertEquals(
            listOf("Hello", "Hi"),
            body.questions
                .single()
                .options
                .map { it.label },
        )
        assertTrue(body.questions.single().allowText)
    }

    /** Once answered, a question moves to activity and summarises the chosen option. */
    @Test
    fun answeredQuestionSummarisesTheChosenOption() {
        val question = question()
        val body = question.body as AgentItemBody.Question
        assertEquals(AgentItemLayout.Activity, agentItemLayout(question))
        assertEquals("Hello", agentAnswerSummary(body.questions, body.answers!!))
    }

    /** A row whose agent item is missing, malformed or deleted reads as no item, so it keeps the generic row. */
    @Test
    fun rowsWithoutAReadableItemKeepTheGenericRow() {
        val row = AgentRecordingFixtures.load("claude_reasoning").first { it.projected?.agentItem != null }
        val retiredShape = row.copy(projected = row.projected?.copy(agentItem = null))
        assertNull(AgentItemReader.read(retiredShape.record, retiredShape.projected))

        val malformedItem = row.projected?.agentItem?.copy(fieldsJson = "{")
        val malformed = row.copy(projected = row.projected?.copy(agentItem = malformedItem))
        assertNull(AgentItemReader.read(malformed.record, malformed.projected))

        val deleted = row.copy(projected = row.projected?.copy(deleted = true))
        assertNull(AgentItemReader.read(deleted.record, deleted.projected))
    }

    /** Completed tools, settled questions and the plan leave the chat and appear only in activity. */
    @Test
    fun completedWorkAndSettledQuestionsStayInActivity() {
        val rows = AgentRecordingFixtures.load("codex_plan_mode", prompt = "Plan it")
        assertEquals(
            rows.filter { it.projected?.agentItem == null },
            rows.filter(::conversationTimelineRowVisible),
        )
        assertEquals(
            listOf("session", "turn", "tool", "tool", "question", "plan"),
            AgentRecordingFixtures.activityRows(rows).map { read(it)!!.body.typeName() },
        )
    }

    /** Only a waiting approval or a terminal failure stays in chat, and the failed run's tools stay in activity. */
    @Test
    fun waitingApprovalAndFailedTurnStayInChatWithoutToolRows() {
        val waiting = AgentRecordingFixtures.load("codex_approval_allowed", events = 6)
        val failed = AgentRecordingFixtures.load("claude_failing_command")

        val turn = failed.single { read(it)?.body is AgentItemBody.Turn }
        val projected = requireNotNull(turn.projected)
        val terminalFailure =
            turn.copy(
                projected = projected.copy(agentItem = projected.agentItem?.copy(state = AgentItemStateFfi.FAILED)),
            )

        assertEquals(
            listOf("approval"),
            waiting.filter(::conversationTimelineRowVisible).mapNotNull(::read).map { it.body.typeName() },
        )
        assertTrue(failed.filter(::conversationTimelineRowVisible).all { read(it) == null })
        assertTrue(conversationTimelineRowVisible(terminalFailure))
        assertTrue(AgentRecordingFixtures.activityRows(failed).mapNotNull(::read).any { it.body is AgentItemBody.Tool })
    }

    /** Activity lists tool steps without their turn and drops items the viewer deleted. */
    @Test
    fun activityKeepsStepsWithoutTheTurnAndSkipsDeletedItems() {
        val rows = AgentRecordingFixtures.load("claude_file_edit").filter { read(it)?.body is AgentItemBody.Tool }
        val deleted = rows.first().record.messageIdHex
        assertTrue(rows.none(::conversationTimelineRowVisible))
        assertEquals(
            rows.drop(1).map { it.record.messageIdHex },
            AgentRecordingFixtures.activityRows(rows, setOf(deleted)).map { it.record.messageIdHex },
        )
    }

    /** An explicit agent error item stays visible in the chat. */
    @Test
    fun explicitAgentErrorStaysInChat() {
        val turn = AgentRecordingFixtures.load("claude_failing_command").single { read(it)?.body is AgentItemBody.Turn }
        val projected = requireNotNull(turn.projected)
        val item = requireNotNull(projected.agentItem)
        val error = item.copy(itemType = "error", state = AgentItemStateFfi.FAILED)
        assertTrue(conversationTimelineRowVisible(turn.copy(projected = projected.copy(agentItem = error))))
    }

    /** Choice, answer and interrupt requests carry the kind, content and single p, e and details tags MDK validates. */
    @Test
    fun requestsEncodeTheShapeMdkValidates() {
        val choice =
            AgentRequestEncoder.encode("ab".repeat(32), "cd".repeat(32), AgentRequest.Choice("c0", "Allow once"))
        assertEquals(1202uL, choice.kind)
        assertEquals("Allow once", choice.content)
        assertEquals(listOf("p", "ab".repeat(32)), choice.tags[0])
        assertEquals(listOf("e", "cd".repeat(32)), choice.tags.last())
        val details = JSONObject(choice.tags.single { it[0] == "details" }[1])
        assertEquals("choice", details.getString("action"))
        assertEquals("c0", details.getString("choice"))

        val answer =
            AgentRequestEncoder.encode(
                "ab".repeat(32),
                "cd".repeat(32),
                AgentRequest.Questions(listOf(AgentQuestionAnswer("q0", listOf("o1"), "Hi there")), "Hi"),
            )
        val asked = JSONObject(answer.tags.single { it[0] == "details" }[1]).getJSONArray("questions").getJSONObject(0)
        assertEquals("q0", asked.getString("question"))
        assertEquals("o1", asked.getJSONArray("options").getString(0))
        assertEquals("Hi there", asked.getString("text"))

        val stop = AgentRequestEncoder.encode("ab".repeat(32), "ef".repeat(32), AgentRequest.Interrupt("Stop"))
        assertEquals("interrupt", JSONObject(stop.tags.single { it[0] == "details" }[1]).getString("action"))
        assertEquals(listOf("e", "ef".repeat(32)), stop.tags.single { it[0] == "e" })
        // MDK refuses a request with more than one of p, e or details.
        listOf(choice, answer, stop).forEach { event ->
            assertEquals(listOf("details", "e", "p"), event.tags.map { it[0] }.sorted())
        }
    }

    /** Answers exist only when every question has a chosen option or non-blank trimmed text. */
    @Test
    fun questionAnswersNeedEveryQuestionAnswered() {
        val question = question(events = 3).body as AgentItemBody.Question
        val asked = question.questions.single()
        assertNull(agentQuestionAnswers(question.questions, emptyMap(), emptyMap()))
        assertNull(agentQuestionAnswers(question.questions, emptyMap(), mapOf(asked.id to "   ")))
        assertEquals(
            listOf(AgentQuestionAnswer(asked.id, listOf("o1"), null)),
            agentQuestionAnswers(question.questions, mapOf(asked.id to setOf("o1")), emptyMap()),
        )
        assertEquals(
            listOf(AgentQuestionAnswer(asked.id, emptyList(), "Hey")),
            agentQuestionAnswers(question.questions, emptyMap(), mapOf(asked.id to " Hey ")),
        )
    }

    /** Chat details offers Agent activity only once the chat has shown agent activity, as on iOS and Mac. */
    @Test
    fun chatDetailsOffersAgentActivityOnlyAfterAgentActivity() {
        var opened = 0
        assertNull(agentActivityDetailsEntry(hasActivity = false) { opened++ })
        requireNotNull(agentActivityDetailsEntry(hasActivity = true) { opened++ }).invoke()
        assertEquals(1, opened)
    }

    /** A waiting question with nothing parsed keeps Send disabled instead of posting `"questions":[]`. */
    @Test
    fun questionWithoutParsedQuestionsHasNoAnswer() {
        assertNull(agentQuestionAnswers(emptyList(), emptyMap(), emptyMap()))
    }

    /** Helpers unwrap shell commands, format durations, flatten plan Markdown and classify diff lines. */
    @Test
    fun presentationHelpersReadLikeAPerson() {
        assertEquals("python3 greet.py", agentDisplayCommand("/usr/bin/zsh -lc 'python3 greet.py'"))
        assertEquals("echo 'hi'", agentDisplayCommand("/bin/bash -lc 'echo '\\''hi'\\'''"))
        assertEquals("git status", agentDisplayCommand("git status"))
        // A wrapper is removed only when the whole command is its single quoted argument.
        val compound = "/bin/sh -c 'printf ok'; printf 'extra'"
        assertEquals(compound, agentDisplayCommand(compound))
        val prefixed = "true;/bin/sh -c 'echo ok'"
        assertEquals(prefixed, agentDisplayCommand(prefixed))
        assertEquals("/bin/bash -lc \"echo \$HOME\"", agentDisplayCommand("/bin/bash -lc \"echo \$HOME\""))
        assertEquals("say \"hi\"", agentDisplayCommand("/bin/zsh -lc \"say \\\"hi\\\"\""))
        assertEquals(AgentDuration(0, 1, 12), agentDuration(72_400))
        assertEquals(AgentDuration(0, 0, 9), agentDuration(9_341))
        assertEquals("Add farewell(name)\n• Add a test", agentPlainPlanText("## Add `farewell(name)`\n- Add a test"))
        assertEquals(AgentDiffLine.Added, agentDiffLine("+  return x"))
        assertEquals(AgentDiffLine.Context, agentDiffLine("+++ b/greet.py"))
        assertEquals(AgentDiffLine.Removed, agentDiffLine("-  return y"))
    }

    /** Reads a timeline row's agent item the way the transcript does. */
    private fun read(row: TimelineMessage): AgentItem? = AgentItemReader.read(row.record, row.projected)

    /** Loads the recorded Claude question, cut to its first [events], and returns its question item. */
    private fun question(events: Int = Int.MAX_VALUE): AgentItem =
        AgentRecordingFixtures
            .load("claude_question", events = events)
            .mapNotNull(::read)
            .single { it.body is AgentItemBody.Question }

    /** Names an item body by its lowercase class, for compact type assertions. */
    private fun AgentItemBody.typeName(): String = javaClass.simpleName.lowercase()
}
