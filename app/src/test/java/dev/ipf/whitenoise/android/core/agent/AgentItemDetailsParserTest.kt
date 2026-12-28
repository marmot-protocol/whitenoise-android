package dev.ipf.whitenoise.android.core.agent

import dev.ipf.marmotkit.AgentItemFfi
import dev.ipf.marmotkit.AgentItemStateFfi
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.DeletionSourceFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelineReactionSummaryFfi
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Turn usage, who started a turn, error retries and cut marks are read from the item without losing older fields. */
class AgentItemDetailsParserTest {
    private fun parse(
        type: String,
        body: String,
    ) = AgentItemBodyParser.parse(JSONObject("""{"type":"$type","body":$body}"""))

    /** Each documented files_in wire value maps to its capability. */

    @Test
    fun sessionReadsExactFilesInWireValues() {
        val cases = mapOf("none" to AgentFilesIn.None, "images" to AgentFilesIn.Images, "any" to AgentFilesIn.Any)
        for ((wire, expected) in cases) {
            val body = """{"capabilities":{"interrupt":true,"mid_turn":"queue","files_in":"$wire"}}"""
            val session = parse("session", body) as AgentItemBody.Session
            assertEquals(expected, session.filesIn)
            assertFalse(session.foldsPromptsIntoActiveTurn)
        }
    }

    /** Reads the active-turn behavior and attachment limits from the same session. */
    @Test
    fun sessionReadsFoldAndFilesInTogether() {
        val body = """{"capabilities":{"mid_turn":"fold","files_in":"images"}}"""
        val session = parse("session", body) as AgentItemBody.Session
        assertTrue(session.foldsPromptsIntoActiveTurn)
        assertEquals(AgentFilesIn.Images, session.filesIn)
    }

    /** Missing, null, non-string and unknown files_in values stay unknown. */

    @Test
    fun absentAndUnknownFilesInDoNotInventACapability() {
        val bodies =
            listOf(
                "{}",
                """{"capabilities":null}""",
                """{"capabilities":[]}""",
                """{"capabilities":{"interrupt":true}}""",
                """{"capabilities":{"files_in":null}}""",
                """{"capabilities":{"files_in":false}}""",
                """{"capabilities":{"files_in":"documents"}}""",
            )
        for (body in bodies) {
            val session = parse("session", body) as AgentItemBody.Session
            assertNull(body, session.filesIn)
        }
    }

    /** A finished turn keeps its duration beside the starter and both token counts. */
    @Test
    fun turnReadsStarterDurationAndUsage() {
        val turn =
            parse(
                "turn",
                """{"started_by":"user","duration_ms":9000,"usage":{"input_tokens":12345,"output_tokens":340}}""",
            )
        assertEquals(AgentItemBody.Turn(9000L, "user", 12345L, 340L), turn)
    }

    /** A turn that reports no usage or starter still reads, with nothing invented. */
    @Test
    fun turnWithoutUsageHasNoCounts() {
        assertEquals(AgentItemBody.Turn(null), parse("turn", "{}"))
        assertEquals(
            AgentItemBody.Turn(null, null, null, 7L),
            parse("turn", """{"usage":{"output_tokens":7,"input_tokens":"x"}}"""),
        )
    }

    /** The retry flag separates an error the agent retries from a final one, and absence stays unknown. */
    @Test
    fun errorReadsRetryFlagAndRequest() {
        assertEquals(
            AgentItemBody.Error(429L, "req-1", true),
            parse("error", """{"code":429,"request":"req-1","will_retry":true}"""),
        )
        assertEquals(AgentItemBody.Error(null, null, false), parse("error", """{"will_retry":false}"""))
        assertNull((parse("error", """{"code":1}""") as AgentItemBody.Error).willRetry)
        assertNull((parse("error", """{"will_retry":null}""") as AgentItemBody.Error).willRetry)
    }

    /** Every cut and left_out mark other than output and diffs is kept; unreadable amounts are skipped. */
    @Test
    fun otherCutsKeepsEveryMarkExceptTheHandledOnes() {
        val record =
            record(
                listOf("cut", "output", "70000"),
                listOf("cut", "diffs", "2"),
                listOf("cut", "text", "90000"),
                listOf("cut", "entries", "40"),
                listOf("cut", "item", "70000"),
                listOf("cut", "mystery_field", "5"),
                listOf("cut", "text", "many"),
                listOf("left_out", "native", "65000"),
                listOf("left_out", "input", "65000"),
                listOf("p", "abc"),
            )
        assertEquals(
            listOf(
                AgentItemCut("text", 90000L),
                AgentItemCut("entries", 40L),
                AgentItemCut("item", 70000L),
                AgentItemCut("mystery_field", 5L),
                AgentItemCut("input", 65000L, leftOut = true),
            ),
            record.otherCuts(),
        )
    }

    /** Session slash commands drop invalid tokens, sanitize metadata, and enforce the per-session cap. */
    @Test
    fun sessionCommandsRejectMalformedNamesSanitizeMetadataAndEnforceCap() {
        val exactMaxName = "a" + "b0._:-".repeat(10) + "cde" // 64 chars
        val overMaxName = exactMaxName + "x" // 65 chars
        val commands =
            JSONArray()
                .put(commandJson("compact", "  --fast\n\tnow\u0007\u202E  ", "Line 1\n\rLine 2\u200B\t"))
                .put(commandJson("git.status", "x".repeat(200), "d".repeat(300)))
                .put(commandJson("mcp:tools_1-a", "  \n\t ", "\u0007\u202E   "))
                .put(JSONObject().put("name", exactMaxName))
                .put(JSONObject().put("name", overMaxName))
                .put(JSONObject().put("name", "run rm -rf"))
                .put(JSONObject().put("name", "cmd\n/other"))
                .put(JSONObject().put("name", "@npub1victim"))
                .put(JSONObject().put("name", "cmd@npub1victim"))
                .put(JSONObject().put("name", "/leading-slash"))
                .put(JSONObject().put("name", "sub/path"))
                .put(JSONObject().put("name", "cmd\u0007bell"))
                .put(JSONObject().put("name", "cmd\u202Ebidi"))
                .put(JSONObject().put("name", ".leading-dot"))
                .put(JSONObject().put("name", "-leading-dash"))
                .put(JSONObject().put("name", ""))
        val session =
            AgentItemBodyParser.parse(
                JSONObject().put("type", "session").put("body", JSONObject().put("commands", commands)),
            ) as AgentItemBody.Session

        assertEquals(
            listOf(
                AgentSessionCommand("compact", "--fast now", "Line 1 Line 2"),
                AgentSessionCommand(
                    "git.status",
                    "x".repeat(MAX_AGENT_COMMAND_HINT_LENGTH),
                    "d".repeat(MAX_AGENT_COMMAND_DESCRIPTION_LENGTH),
                ),
                AgentSessionCommand("mcp:tools_1-a", "", null),
                AgentSessionCommand(exactMaxName, "", null),
            ),
            session.commands,
        )

        val oversized = JSONArray()
        repeat(MAX_AGENT_SESSION_COMMANDS + 25) { index ->
            oversized.put(JSONObject().put("name", "cmd$index"))
        }
        val capped =
            AgentItemBodyParser.parse(
                JSONObject().put("type", "session").put("body", JSONObject().put("commands", oversized)),
            ) as AgentItemBody.Session
        assertEquals(MAX_AGENT_SESSION_COMMANDS, capped.commands.size)
        assertEquals("cmd0", capped.commands.first().name)
        assertEquals("cmd${MAX_AGENT_SESSION_COMMANDS - 1}", capped.commands.last().name)
    }

    /** Approval Kind-1201 fields strip bidi/format/control/zalgo chars and flatten single-line button labels. */
    @Test
    fun untrustedApprovalFieldsSanitizeUnsafeChars() {
        val zalgo = "A" + "\u0301".repeat(20)
        val expectedZalgo = "A" + "\u0301".repeat(4)
        val poison = "\u202E\u200B\u0007\uDB40\uDC01"
        val approval =
            AgentItemBodyParser.parse(
                JSONObject()
                    .put("type", "approval")
                    .put(
                        "body",
                        JSONObject()
                            .put(
                                "choices",
                                JSONArray()
                                    .put(
                                        JSONObject()
                                            .put("id", "allow${poison}1")
                                            .put("label", "Allow${poison}\nonce $zalgo")
                                            .put("effect", "allow"),
                                    ).put(JSONObject().put("id", "deny${poison}2")),
                            ).put("answer", JSONObject().put("choice", "allow${poison}1")),
                    ),
            ) as AgentItemBody.Approval
        assertEquals("allow1", approval.choices[0].id)
        assertEquals("Allow once $expectedZalgo", approval.choices[0].label)
        assertEquals("deny2", approval.choices[1].label)
        assertEquals("allow1", approval.answeredChoiceId)
    }

    /** Question Kind-1201 fields strip unsafe chars while preserving safe newlines in prompts and descriptions. */
    @Test
    fun untrustedQuestionFieldsSanitizeUnsafeChars() {
        val zalgo = "A" + "\u0301".repeat(20)
        val expectedZalgo = "A" + "\u0301".repeat(4)
        val poison = "\u202E\u200B\u0007\uDB40\uDC01"
        val option =
            JSONObject()
                .put("id", "opt${poison}1")
                .put("label", "Yes${poison}\nplease")
                .put("description", "Desc 1${poison}\nDesc 2")
        val asked =
            JSONObject()
                .put("id", "q${poison}1")
                .put("header", "Secret${poison}\nHeader")
                .put("text", "Line 1${poison}\r\nLine 2\t$zalgo")
                .put("options", JSONArray().put(option))
        val answer =
            JSONObject()
                .put("question", "q${poison}1")
                .put("options", JSONArray().put("opt${poison}1"))
                .put("text", "Ans${poison}\nline2")
        val body =
            JSONObject()
                .put("questions", JSONArray().put(asked))
                .put("answer", JSONArray().put(answer))
        val question =
            AgentItemBodyParser.parse(JSONObject().put("type", "question").put("body", body)) as AgentItemBody.Question
        assertEquals("Secret Header", question.questions[0].header)
        assertEquals("Line 1\nLine 2\t$expectedZalgo", question.questions[0].text)
        assertEquals("Yes please", question.questions[0].options[0].label)
        assertEquals("Desc 1\nDesc 2", question.questions[0].options[0].description)
        assertEquals("Ans\nline2", question.answers?.single()?.text)
    }

    /** Tool Kind-1201 fields strip unsafe bidi/format/control chars while preserving safe newlines in diffs/output. */
    @Test
    fun untrustedToolFieldsSanitizeUnsafeChars() {
        val poison = "\u202E\u200B\u0007\uDB40\uDC01"
        val change =
            JSONObject()
                .put("path", "a/${poison}\nb.kt")
                .put("diff", "+ok${poison}\n-bad")
                .put("change", "edit$poison")
        val body =
            JSONObject()
                .put("kind", "command")
                .put("command", "echo hi${poison}\nline2")
                .put("cwd", "/tmp/${poison}\nwork")
                .put("output", "out1${poison}\r\nout2")
                .put("path", "src/${poison}Main.kt")
                .put("query", "find${poison}me")
                .put("error", "boom${poison}\ndetail")
                .put("input", JSONObject().put("cmd", "ls$poison"))
                .put("changes", JSONArray().put(change))
        val tool = AgentItemBodyParser.parse(JSONObject().put("type", "tool").put("body", body)) as AgentItemBody.Tool
        assertEquals("echo hi\nline2", tool.command)
        assertEquals("/tmp/ work", tool.cwd)
        assertEquals("out1\nout2", tool.output)
        assertEquals("src/Main.kt", tool.path)
        assertEquals("findme", tool.query)
        assertEquals("boom\ndetail", tool.error)
        assertFalse(tool.inputJson!!.contains('\u202E'))
        assertEquals("a/ b.kt", tool.changes.single().path)
        assertEquals("+ok\n-bad", tool.changes.single().diff)
        assertEquals("edit", tool.changes.single().kind)
    }

    /** Session Kind-1201 fields strip unsafe bidi/format/control chars across titles, settings, and actions. */
    @Test
    fun untrustedSessionFieldsSanitizeUnsafeChars() {
        val poison = "\u202E\u200B\u0007\uDB40\uDC01"
        val setting =
            JSONObject()
                .put("id", "model$poison")
                .put("label", "Model${poison}\nChoice")
                .put("value", "gpt$poison")
                .put("options", JSONArray().put("gpt$poison"))
        val action =
            JSONObject()
                .put("id", "act$poison")
                .put("label", "Reset${poison}\nNow")
                .put("description", "Help${poison}\nLine 2")
        val body =
            JSONObject()
                .put("title", "Session${poison}\nTitle")
                .put("label", "Laptop$poison")
                .put("harness_version", "1.0$poison")
                .put("settings", JSONArray().put(setting))
                .put("actions", JSONArray().put(action))
        val session =
            AgentItemBodyParser.parse(JSONObject().put("type", "session").put("body", body)) as AgentItemBody.Session
        assertEquals("Session Title", session.title)
        assertEquals("Laptop", session.label)
        assertEquals("1.0", session.harnessVersion)
        assertEquals("Model Choice", session.settings.single().label)
        assertEquals("gpt", session.settings.single().value)
        assertEquals(listOf("gpt"), session.settings.single().options)
        assertEquals("Reset Now", session.actions.single().label)
        assertEquals("Help\nLine 2", session.actions.single().description)
    }

    /** Oversized approval, question, and tool arrays/strings are capped with a visible ellipsis before rendering. */
    @Test
    fun untrustedApprovalQuestionAndToolArraysAreBounded() {
        val longLabel = "L".repeat(MAX_AGENT_LABEL_LENGTH + 50)
        val manyChoices = JSONArray()
        repeat(MAX_AGENT_APPROVAL_CHOICES + 20) { i ->
            manyChoices.put(JSONObject().put("id", "c$i").put("label", longLabel))
        }
        val approval =
            AgentItemBodyParser.parse(
                JSONObject().put("type", "approval").put("body", JSONObject().put("choices", manyChoices)),
            ) as AgentItemBody.Approval
        assertEquals(MAX_AGENT_APPROVAL_CHOICES, approval.choices.size)
        assertEquals(MAX_AGENT_LABEL_LENGTH, approval.choices[0].label.length)
        assertTrue(approval.choices[0].label.endsWith("…"))
        assertTrue(approval.choices[0].labelTruncated)

        val manyOptions = JSONArray()
        repeat(MAX_AGENT_QUESTION_OPTIONS + 15) { i ->
            manyOptions.put(JSONObject().put("id", "o$i").put("label", longLabel))
        }
        val longQuestionText = "T".repeat(MAX_AGENT_BODY_TEXT_LENGTH + 100)
        val manyQuestions = JSONArray()
        repeat(MAX_AGENT_QUESTIONS + 10) { i ->
            manyQuestions.put(
                JSONObject()
                    .put("id", "q$i")
                    .put("text", longQuestionText)
                    .put("options", manyOptions),
            )
        }
        val question =
            AgentItemBodyParser.parse(
                JSONObject().put("type", "question").put("body", JSONObject().put("questions", manyQuestions)),
            ) as AgentItemBody.Question
        assertEquals(MAX_AGENT_QUESTIONS, question.questions.size)
        assertEquals(MAX_AGENT_QUESTION_OPTIONS, question.questions[0].options.size)
        assertEquals(MAX_AGENT_BODY_TEXT_LENGTH, question.questions[0].text.length)
        assertTrue(question.questions[0].text.endsWith("…"))

        val longDiff = "D".repeat(MAX_AGENT_LARGE_TEXT_LENGTH + 50)
        val manyChanges = JSONArray()
        repeat(MAX_AGENT_TOOL_CHANGES + 30) { i ->
            manyChanges.put(JSONObject().put("path", "f$i.kt").put("diff", longDiff))
        }
        val tool =
            AgentItemBodyParser.parse(
                JSONObject().put("type", "tool").put("body", JSONObject().put("changes", manyChanges)),
            ) as AgentItemBody.Tool
        assertEquals(MAX_AGENT_TOOL_CHANGES, tool.changes.size)
        assertEquals(MAX_AGENT_LARGE_TEXT_LENGTH, tool.changes[0].diff.length)
        assertTrue(tool.changes[0].diff.endsWith("…"))
    }

    /** A secret question past the limit is not shown, but still makes the shown question with its id secret. */
    @Test
    fun secretQuestionPastTheLimitStillMarksItsId() {
        val questions = JSONArray()
        repeat(MAX_AGENT_QUESTIONS) { i -> questions.put(JSONObject().put("id", "q$i").put("text", "Question $i")) }
        questions.put(JSONObject().put("id", "q0").put("text", "Token").put("secret", true))

        val question =
            AgentItemBodyParser.parse(
                JSONObject().put("type", "question").put("body", JSONObject().put("questions", questions)),
            ) as AgentItemBody.Question

        assertEquals(MAX_AGENT_QUESTIONS, question.questions.size)
        assertEquals(listOf("q0"), question.questions.filter { it.secret }.map { it.id })
    }

    /** Questions past the limit are only checked for a secret id, so a huge list does not decode texts and options. */
    @Test
    fun questionsPastTheLimitAreNotDecoded() {
        val decoded = mutableListOf<String>()

        /** Records its id when its options are read, which only a full decode does. */
        class RecordingQuestion(
            private val id: String,
        ) : JSONObject() {
            /** Notes the read, then answers as usual. */
            override fun optJSONArray(name: String): JSONArray? {
                decoded += id
                return super.optJSONArray(name)
            }
        }
        val questions = JSONArray()
        repeat(MAX_AGENT_QUESTIONS + 5) { i ->
            questions.put(
                RecordingQuestion("q$i")
                    .put("id", "q$i")
                    .put("text", "Question $i")
                    .put("secret", true),
            )
        }

        AgentItemBodyParser.parse(
            JSONObject().put("type", "question").put("body", JSONObject().put("questions", questions)),
        )

        assertEquals(List(MAX_AGENT_QUESTIONS) { "q$it" }, decoded)
    }

    /** Approval choices mark labelTruncated only when the rendered label or fallback id exceeded the cap. */
    @Test
    fun approvalChoicesRecordLabelTruncationBoundaries() {
        val exactLimit = "A".repeat(MAX_AGENT_LABEL_LENGTH)
        val overLimit = "A".repeat(MAX_AGENT_LABEL_LENGTH + 1)
        val overLimitId = "id_" + "x".repeat(MAX_AGENT_ID_LENGTH + 10)
        val choices =
            JSONArray()
                .put(JSONObject().put("id", "short").put("label", "Allow once").put("effect", "allow"))
                .put(JSONObject().put("id", "exact").put("label", exactLimit).put("effect", "allow"))
                .put(JSONObject().put("id", "over").put("label", overLimit).put("effect", "allow"))
                .put(JSONObject().put("id", "fallback_short").put("effect", "deny"))
                .put(JSONObject().put("id", overLimitId).put("effect", "allow"))
        val approval =
            AgentItemBodyParser.parse(
                JSONObject().put("type", "approval").put("body", JSONObject().put("choices", choices)),
            ) as AgentItemBody.Approval

        assertEquals(5, approval.choices.size)
        assertFalse(approval.choices[0].labelTruncated)
        assertEquals("Allow once", approval.choices[0].label)
        assertFalse(approval.choices[1].labelTruncated)
        assertEquals(exactLimit, approval.choices[1].label)
        assertTrue(approval.choices[2].labelTruncated)
        assertTrue(approval.choices[2].label.endsWith("…"))
        assertFalse(approval.choices[3].labelTruncated)
        assertEquals("fallback_short", approval.choices[3].label)
        assertTrue(approval.choices[4].labelTruncated)
    }

    /** Legitimate diffs, commands, questions, and tool input JSON below the 64 KB item limit are never truncated. */
    @Test
    fun largeBodyFieldsBelowItemLimitAreNotTruncated() {
        val largeDiff = "+".repeat(20_000)
        val largeCommand = "echo " + "a".repeat(8_000)
        val largeInput = JSONObject().put("payload", "j".repeat(20_000))
        val toolBody =
            JSONObject()
                .put("kind", "command")
                .put("command", largeCommand)
                .put("input", largeInput)
                .put("changes", JSONArray().put(JSONObject().put("path", "src/Main.kt").put("diff", largeDiff)))
        val tool =
            AgentItemBodyParser.parse(JSONObject().put("type", "tool").put("body", toolBody)) as AgentItemBody.Tool
        assertEquals(largeCommand, tool.command)
        assertEquals(largeDiff, tool.changes.single().diff)
        assertEquals(largeInput.toString(), tool.inputJson)

        val largePrompt = "Q".repeat(8_000)
        val largeOptionDesc = "D".repeat(4_096)
        val option = JSONObject().put("id", "o1").put("label", "Yes").put("description", largeOptionDesc)
        val asked =
            JSONObject()
                .put("id", "q1")
                .put("text", largePrompt)
                .put("options", JSONArray().put(option))
        val question =
            AgentItemBodyParser.parse(
                JSONObject().put("type", "question").put("body", JSONObject().put("questions", JSONArray().put(asked))),
            ) as AgentItemBody.Question
        val parsedQuestion = question.questions.single()
        assertEquals(largePrompt, parsedQuestion.text)
        assertEquals(largeOptionDesc, parsedQuestion.options.single().description)
    }

    /** Oversized plan, session, and rights arrays are capped before eager Compose rendering. */
    @Test
    fun untrustedPlanAndSessionArraysAreBounded() {
        val manyEntries = JSONArray()
        repeat(MAX_AGENT_PLAN_ENTRIES + 40) { i -> manyEntries.put(JSONObject().put("text", "step $i")) }
        val plan =
            AgentItemBodyParser.parse(
                JSONObject().put("type", "plan").put("body", JSONObject().put("entries", manyEntries)),
            ) as AgentItemBody.Plan
        assertEquals(MAX_AGENT_PLAN_ENTRIES, plan.entries.size)

        val manySettingOptions = JSONArray()
        repeat(MAX_AGENT_SETTING_OPTIONS + 10) { i -> manySettingOptions.put("opt-$i") }
        val manySettings = JSONArray()
        repeat(MAX_AGENT_SESSION_SETTINGS + 10) { i ->
            manySettings.put(JSONObject().put("id", "s$i").put("label", "S$i").put("options", manySettingOptions))
        }
        val manyActions = JSONArray()
        repeat(MAX_AGENT_SESSION_ACTIONS + 10) { i -> manyActions.put(JSONObject().put("id", "a$i")) }
        val manyMembers = JSONArray()
        repeat(MAX_AGENT_RIGHT_MEMBERS + 20) { i -> manyMembers.put("pk$i") }
        val session =
            AgentItemBodyParser.parse(
                JSONObject()
                    .put("type", "session")
                    .put(
                        "body",
                        JSONObject()
                            .put("settings", manySettings)
                            .put("actions", manyActions)
                            .put("rights", JSONObject().put("prompt", manyMembers).put("approve", manyMembers)),
                    ),
            ) as AgentItemBody.Session
        assertEquals(MAX_AGENT_SESSION_SETTINGS, session.settings.size)
        assertEquals(MAX_AGENT_SETTING_OPTIONS, session.settings[0].options.size)
        assertEquals(MAX_AGENT_SESSION_ACTIONS, session.actions.size)
        assertEquals(MAX_AGENT_RIGHT_MEMBERS, (session.rights?.prompt as AgentRightHolders.Members).keys.size)
    }

    /** AgentItemReader sanitizes top-level title, plaintext, harness, and cut marks and caps cut count. */
    @Test
    fun agentItemReaderSanitizesTopLevelTextAndCapsCuts() {
        val cutTags =
            (0 until MAX_AGENT_ITEM_CUTS + 10)
                .map { i -> listOf("cut", "field_\u202E$i", "100") }
                .toTypedArray()
        val rawRecord = record(*cutTags).copy(plaintext = "Line 1\u202E\u0007\r\nLine 2\u200B")
        val approvalFieldsJson =
            """{"type":"approval","body":{"choices":[{"id":"ok","label":"Allow\u202E","effect":"allow"}]}}"""
        val projected =
            projectedAgentRecord(
                rawRecord = rawRecord,
                title = "Run\u202E\ncommand\u0007",
                harness = "codex\u202E\u0007",
                fieldsJson = approvalFieldsJson,
            )
        val item = AgentItemReader.read(rawRecord, projected)
        assertNotNull(item)
        assertEquals("Run command", item!!.title)
        assertEquals("Line 1\nLine 2", item.text)
        assertEquals("codex", item.harness)
        assertEquals(MAX_AGENT_ITEM_CUTS, item.cuts.size)
        assertTrue(item.cuts.all { '\u202E' !in it.field })
        assertEquals("Allow", (item.body as AgentItemBody.Approval).choices.single().label)
    }

    private fun projectedAgentRecord(
        rawRecord: AppMessageRecordFfi,
        title: String,
        harness: String,
        fieldsJson: String,
    ) = TimelineMessageRecordFfi(
        agentItem =
            AgentItemFfi(
                version = 1uL,
                state = AgentItemStateFfi.WAITING,
                title = title,
                harness = harness,
                itemId = "item-1",
                seq = 1uL,
                itemType = "approval",
                fieldsJson = fieldsJson,
                session = "sess-1",
                turn = "turn-1",
                startedByMessageIdHex = null,
                settles = emptyList(),
                alerts = false,
            ),
        agentItemFirstEventMissing = false,
        clientToken = null,
        hasReports = false,
        poll = null,
        messageIdHex = rawRecord.messageIdHex,
        sourceMessageIdHex = null,
        sourceEpoch = null,
        retentionSeconds = null,
        retentionExpiresAt = null,
        direction = rawRecord.direction,
        groupIdHex = rawRecord.groupIdHex,
        sender = rawRecord.sender,
        plaintext = rawRecord.plaintext,
        contentTokens = rawRecord.contentTokens,
        kind = rawRecord.kind,
        tags = rawRecord.tags,
        sticker = null,
        timelineAt = 1uL,
        receivedAt = 1uL,
        replyToMessageIdHex = null,
        replyPreview = null,
        mediaJson = null,
        media = emptyList(),
        thread = null,
        groupSystem = null,
        reactions = TimelineReactionSummaryFfi(byEmoji = emptyList(), userReactions = emptyList()),
        edit = null,
        deleted = false,
        deletionSource = DeletionSourceFfi.UNKNOWN,
        deletedByMessageIdHex = null,
        invalidationStatus = null,
        recipientConfirmed = false,
        importedFrom = null,
        historyImportProvenance = null,
    )

    private fun commandJson(
        name: String,
        hint: String,
        description: String,
    ) = JSONObject().put("name", name).put("hint", hint).put("description", description)

    private fun record(vararg tags: List<String>) =
        AppMessageRecordFfi(
            invalidated = false,
            messageIdHex = "id",
            direction = "received",
            groupIdHex = "group",
            sender = "agent",
            plaintext = "",
            contentTokens =
                MarkdownDocumentFfi(truncated = false, blocks = emptyList(), blankLinesBefore = ByteArray(0)),
            kind = 1201uL,
            tags = tags.map { MessageTagFfi(it) },
            sourceEpoch = null,
            retentionSeconds = null,
            retentionExpiresAt = null,
            recordedAt = 1uL,
            receivedAt = 1uL,
            sticker = null,
        )
}
