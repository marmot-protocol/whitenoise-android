package dev.ipf.whitenoise.android.core.agent

import org.json.JSONArray
import org.json.JSONObject

/** Parses an agent item's fields JSON: `{"type": ..., "body": {...}}`. Unknown fields are ignored. */
internal object AgentItemBodyParser {
    /**
     * Decodes the body for the item's `type`, treating a missing body as empty and returning [AgentItemBody.Unknown]
     * for types this app does not render.
     */
    fun parse(
        fields: JSONObject,
        harness: String = "",
    ): AgentItemBody {
        val type = fields.optString("type")
        val body = fields.optJSONObject("body") ?: JSONObject()
        return when (type) {
            "turn" -> turn(body)
            "reasoning" -> AgentItemBody.Reasoning
            "tool" -> tool(body)
            "approval" -> approval(body)
            "question" -> question(body)
            "plan" -> plan(body)
            "task" ->
                AgentItemBody.Task(
                    description =
                        AgentItemSanitizer.multilineOrNull(
                            body.stringOrNull("description"),
                            MAX_AGENT_BODY_TEXT_LENGTH,
                        ),
                    kind = AgentItemSanitizer.singleLineOrNull(body.stringOrNull("kind"), MAX_AGENT_SHORT_TEXT_LENGTH),
                )
            "notice" ->
                AgentItemBody.Notice(
                    kind = AgentNoticeKind.parse(body.stringOrNull("kind")),
                    durationMs = body.longOrNull("duration_ms"),
                    reason = AgentItemSanitizer.singleLineOrNull(body.stringOrNull("reason"), MAX_AGENT_PATH_LENGTH),
                )
            "error" ->
                AgentItemBody.Error(
                    code = body.longOrNull("code"),
                    request = AgentItemSanitizer.singleLineOrNull(body.stringOrNull("request"), MAX_AGENT_LABEL_LENGTH),
                    willRetry =
                        body.optBoolean("will_retry").takeIf { body.has("will_retry") && !body.isNull("will_retry") },
                )
            "session" -> session(body, harness)
            else -> AgentItemBody.Unknown(AgentItemSanitizer.singleLine(type, MAX_AGENT_SHORT_TEXT_LENGTH))
        }
    }

    /** Reads a turn's starter, duration and token usage; every part is optional. */
    private fun turn(body: JSONObject): AgentItemBody.Turn {
        val usage = body.optJSONObject("usage")
        return AgentItemBody.Turn(
            durationMs = body.longOrNull("duration_ms"),
            startedBy =
                AgentItemSanitizer.singleLineOrNull(
                    body.stringOrNull("started_by"),
                    MAX_AGENT_SHORT_TEXT_LENGTH,
                ),
            inputTokens = usage?.longOrNull("input_tokens"),
            outputTokens = usage?.longOrNull("output_tokens"),
        )
    }

    /**
     * Reads a tool call body, keeping raw `input` as sanitized JSON text and bounded file changes even when their
     * fields are blank.
     */
    private fun tool(body: JSONObject): AgentItemBody.Tool =
        AgentItemBody.Tool(
            kind = AgentToolKind.parse(body.stringOrNull("kind")),
            command = AgentItemSanitizer.multilineOrNull(body.stringOrNull("command"), MAX_AGENT_BODY_TEXT_LENGTH),
            cwd = AgentItemSanitizer.singleLineOrNull(body.stringOrNull("cwd"), MAX_AGENT_PATH_LENGTH),
            exitCode = body.longOrNull("exit_code"),
            durationMs = body.longOrNull("duration_ms"),
            output = AgentItemSanitizer.multilineOrNull(body.stringOrNull("output"), MAX_AGENT_OUTPUT_TEXT_LENGTH),
            changes =
                body
                    .optJSONArray("changes")
                    .objectSequence()
                    .take(MAX_AGENT_TOOL_CHANGES)
                    .map { change ->
                        AgentFileChange(
                            path = AgentItemSanitizer.singleLine(change.optString("path"), MAX_AGENT_PATH_LENGTH),
                            diff = AgentItemSanitizer.multiline(change.optString("diff"), MAX_AGENT_LARGE_TEXT_LENGTH),
                            kind =
                                AgentItemSanitizer.singleLineOrNull(
                                    change.stringOrNull("change"),
                                    MAX_AGENT_SHORT_TEXT_LENGTH,
                                ),
                        )
                    }.toList(),
            query = AgentItemSanitizer.singleLineOrNull(body.stringOrNull("query"), MAX_AGENT_PATH_LENGTH),
            path = AgentItemSanitizer.singleLineOrNull(body.stringOrNull("path"), MAX_AGENT_PATH_LENGTH),
            inputJson =
                body
                    .opt("input")
                    ?.takeUnless { it == JSONObject.NULL }
                    ?.toString()
                    ?.let { AgentItemSanitizer.multilineOrNull(it, MAX_AGENT_LARGE_TEXT_LENGTH) },
            error = AgentItemSanitizer.multilineOrNull(body.stringOrNull("error"), MAX_AGENT_BODY_TEXT_LENGTH),
        )

    /**
     * Reads approval choices, dropping choices without an id, labelling unlabelled ones by id and treating only
     * `effect: allow` as allowing.
     */
    private fun approval(body: JSONObject): AgentItemBody.Approval =
        AgentItemBody.Approval(
            choices =
                body
                    .optJSONArray("choices")
                    .objectSequence()
                    .mapNotNull { choice ->
                        val rawId = choice.stringOrNull("id")
                        val id = AgentItemSanitizer.identifierOrNull(rawId) ?: return@mapNotNull null
                        val parsedLabel =
                            choice
                                .stringOrNull("label")
                                ?.let { AgentItemSanitizer.singleLineResult(it, MAX_AGENT_LABEL_LENGTH) }
                                ?.takeIf { it.text.isNotEmpty() }
                        val label = parsedLabel ?: AgentItemSanitizer.singleLineResult(id, MAX_AGENT_LABEL_LENGTH)
                        val fallbackTruncated =
                            parsedLabel == null &&
                                rawId != null &&
                                AgentItemSanitizer.singleLineResult(rawId, MAX_AGENT_LABEL_LENGTH).truncated
                        AgentApprovalChoice(
                            id = id,
                            label = label.text,
                            allows = choice.optString("effect") == "allow",
                            labelTruncated = label.truncated || fallbackTruncated,
                        )
                    }.take(MAX_AGENT_APPROVAL_CHOICES)
                    .toList(),
            answeredChoiceId =
                AgentItemSanitizer.identifierOrNull(body.optJSONObject("answer")?.stringOrNull("choice")),
        )

    /**
     * Reads the asked questions and their options, dropping entries without an id, and leaves `answers` null until the
     * item carries an `answer` array.
     */
    private fun question(body: JSONObject): AgentItemBody.Question =
        AgentItemBody.Question(
            answerViaMessage = body.optString("answer_via") == "message",
            questions =
                body
                    .optJSONArray("questions")
                    .objectSequence()
                    .mapNotNull(::parseAskedQuestion)
                    .take(MAX_AGENT_QUESTIONS)
                    .toList(),
            answers =
                body.optJSONArray("answer")?.let { array ->
                    array
                        .objectSequence()
                        .take(MAX_AGENT_QUESTIONS)
                        .map { answer ->
                            AgentQuestionAnswer(
                                questionId =
                                    AgentItemSanitizer.identifierOrNull(answer.optString("question")).orEmpty(),
                                optionIds =
                                    answer
                                        .optJSONArray("options")
                                        .stringSequence()
                                        .mapNotNull(AgentItemSanitizer::identifierOrNull)
                                        .take(MAX_AGENT_QUESTION_OPTIONS)
                                        .toList(),
                                text =
                                    AgentItemSanitizer.multilineOrNull(
                                        answer.stringOrNull("text"),
                                        MAX_AGENT_BODY_TEXT_LENGTH,
                                    ),
                            )
                        }.toList()
                },
        )

    private fun parseAskedQuestion(asked: JSONObject): AgentQuestion? {
        val id = AgentItemSanitizer.identifierOrNull(asked.stringOrNull("id")) ?: return null
        return AgentQuestion(
            id = id,
            header = AgentItemSanitizer.singleLineOrNull(asked.stringOrNull("header"), MAX_AGENT_LABEL_LENGTH),
            text = AgentItemSanitizer.multiline(asked.optString("text"), MAX_AGENT_BODY_TEXT_LENGTH),
            options =
                asked
                    .optJSONArray("options")
                    .objectSequence()
                    .mapNotNull { option ->
                        val optionId =
                            AgentItemSanitizer.identifierOrNull(option.stringOrNull("id"))
                                ?: return@mapNotNull null
                        val label =
                            AgentItemSanitizer.singleLineOrNull(
                                option.stringOrNull("label"),
                                MAX_AGENT_LABEL_LENGTH,
                            ) ?: AgentItemSanitizer.singleLine(optionId, MAX_AGENT_LABEL_LENGTH)
                        AgentQuestionOption(
                            id = optionId,
                            label = label,
                            description =
                                AgentItemSanitizer.multilineOrNull(
                                    option.stringOrNull("description"),
                                    MAX_AGENT_BODY_TEXT_LENGTH,
                                ),
                        )
                    }.take(MAX_AGENT_QUESTION_OPTIONS)
                    .toList(),
            multiple = asked.optBoolean("multiple"),
            allowText = asked.optBoolean("allow_text"),
            secret = asked.optBoolean("secret"),
        )
    }

    /** Reads plan entries, treating any state other than `running` or `done` as pending. */
    private fun plan(body: JSONObject): AgentItemBody.Plan =
        AgentItemBody.Plan(
            text = AgentItemSanitizer.multilineOrNull(body.stringOrNull("text"), MAX_AGENT_LARGE_TEXT_LENGTH),
            entries =
                body
                    .optJSONArray("entries")
                    .objectSequence()
                    .take(MAX_AGENT_PLAN_ENTRIES)
                    .map { entry ->
                        AgentPlanEntry(
                            text = AgentItemSanitizer.multiline(entry.optString("text"), MAX_AGENT_BODY_TEXT_LENGTH),
                            state =
                                when (entry.optString("state")) {
                                    "running" -> AgentPlanEntryState.Running
                                    "done" -> AgentPlanEntryState.Done
                                    else -> AgentPlanEntryState.Pending
                                },
                        )
                    }.toList(),
        )

    /**
     * Reads session settings, actions, commands, version, title and rights, dropping entries that lack their id or
     * name.
     */
    private fun session(
        body: JSONObject,
        harness: String,
    ): AgentItemBody.Session {
        val raw = body.optJSONArray("settings").objectSequence().toList()
        val model = raw.firstOrNull { it.optString("id") == "model" }?.stringOrNull("value")
        val owner = body.stringOrNull("owner")
        val capabilities = body.optJSONObject("capabilities")
        return AgentItemBody.Session(
            settings =
                raw
                    .mapNotNull { parseAgentSetting(it, harness, owner, model) }
                    .take(MAX_AGENT_SESSION_SETTINGS)
                    .sortedBy { settingPriority(it.id) },
            actions =
                body
                    .optJSONArray("actions")
                    .objectSequence()
                    .mapNotNull(::parseSessionAction)
                    .take(MAX_AGENT_SESSION_ACTIONS)
                    .toList(),
            commands =
                body
                    .optJSONArray("commands")
                    .objectSequence()
                    .mapNotNull(::parseSessionCommand)
                    .take(MAX_AGENT_SESSION_COMMANDS)
                    .toList(),
            harnessVersion =
                AgentItemSanitizer.singleLineOrNull(
                    body.stringOrNull("harness_version"),
                    MAX_AGENT_SHORT_TEXT_LENGTH,
                ),
            title = AgentItemSanitizer.singleLineOrNull(body.stringOrNull("title"), MAX_AGENT_LABEL_LENGTH),
            rights = AgentRightsParser.parse(body.optJSONObject("rights")),
            label = AgentItemSanitizer.singleLineOrNull(body.stringOrNull("label"), MAX_AGENT_SHORT_TEXT_LENGTH),
            filesIn = AgentFilesIn.parse(capabilities?.stringOrNull("files_in")),
            foldsPromptsIntoActiveTurn = capabilities?.optString("mid_turn") == "fold",
        )
    }

    private fun parseSessionAction(action: JSONObject): AgentSessionAction? {
        val id = AgentItemSanitizer.identifierOrNull(action.stringOrNull("id")) ?: return null
        val label =
            AgentItemSanitizer.singleLineOrNull(action.stringOrNull("label"), MAX_AGENT_LABEL_LENGTH)
                ?: AgentItemSanitizer.singleLine(id, MAX_AGENT_LABEL_LENGTH)
        return AgentSessionAction(
            id = id,
            label = label,
            description =
                AgentItemSanitizer.multilineOrNull(action.stringOrNull("description"), MAX_AGENT_BODY_TEXT_LENGTH),
        )
    }

    private fun parseSessionCommand(command: JSONObject): AgentSessionCommand? {
        val name =
            command
                .stringOrNull("name")
                ?.takeIf(AgentCommandComposer::isValidCommandName)
                ?: return null
        return AgentSessionCommand(
            name = name,
            hint = AgentCommandComposer.sanitizeHint(command.stringOrNull("hint")),
            description = AgentCommandComposer.sanitizeDescription(command.stringOrNull("description")),
        )
    }
}

/** Parses a session item's `rights` object: `{"prompt": holders, "approve": holders}`. */
internal object AgentRightsParser {
    /** Reads both rights, or null when either is missing or neither `everyone` nor a list of keys. */
    fun parse(rights: JSONObject?): AgentSessionRights? {
        val prompt = holders(rights?.opt("prompt"))
        val approve = holders(rights?.opt("approve"))
        return if (prompt != null && approve != null) AgentSessionRights(prompt, approve) else null
    }

    private fun holders(value: Any?): AgentRightHolders? =
        when (value) {
            "everyone" -> AgentRightHolders.Everyone
            is JSONArray ->
                AgentRightHolders.Members(
                    (0 until value.length())
                        .asSequence()
                        .mapNotNull { index -> AgentItemSanitizer.identifierOrNull(value.optString(index)) }
                        .take(MAX_AGENT_RIGHT_MEMBERS)
                        .toList(),
                )
            else -> null
        }
}
