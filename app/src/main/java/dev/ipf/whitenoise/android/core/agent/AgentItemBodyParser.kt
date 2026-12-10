package dev.ipf.whitenoise.android.core.agent

import org.json.JSONArray
import org.json.JSONObject

/** Parses an agent item's fields JSON: `{"type": ..., "body": {...}}`. Unknown fields are ignored. */
internal object AgentItemBodyParser {
    /**
     * Decodes the body for the item's `type`, treating a missing body as empty and returning [AgentItemBody.Unknown]
     * for types this app does not render.
     */
    fun parse(fields: JSONObject): AgentItemBody {
        val type = fields.optString("type")
        val body = fields.optJSONObject("body") ?: JSONObject()
        return when (type) {
            "turn" -> turn(body)
            "reasoning" -> AgentItemBody.Reasoning
            "tool" -> tool(body)
            "approval" -> approval(body)
            "question" -> question(body)
            "plan" -> plan(body)
            "task" -> AgentItemBody.Task(body.stringOrNull("description"), body.stringOrNull("kind"))
            "notice" ->
                AgentItemBody.Notice(
                    kind = AgentNoticeKind.parse(body.stringOrNull("kind")),
                    durationMs = body.longOrNull("duration_ms"),
                    reason = body.stringOrNull("reason"),
                )
            "error" ->
                AgentItemBody.Error(
                    code = body.longOrNull("code"),
                    request = body.stringOrNull("request"),
                    willRetry =
                        body.optBoolean("will_retry").takeIf { body.has("will_retry") && !body.isNull("will_retry") },
                )
            "session" -> session(body)
            else -> AgentItemBody.Unknown(type)
        }
    }

    /** Reads a turn's starter, duration and token usage; every part is optional. */
    private fun turn(body: JSONObject): AgentItemBody.Turn {
        val usage = body.optJSONObject("usage")
        return AgentItemBody.Turn(
            durationMs = body.longOrNull("duration_ms"),
            startedBy = body.stringOrNull("started_by"),
            inputTokens = usage?.longOrNull("input_tokens"),
            outputTokens = usage?.longOrNull("output_tokens"),
        )
    }

    /**
     * Reads a tool call body, keeping raw `input` as JSON text and every file change even when its fields are blank.
     */
    private fun tool(body: JSONObject): AgentItemBody.Tool =
        AgentItemBody.Tool(
            kind = AgentToolKind.parse(body.stringOrNull("kind")),
            command = body.stringOrNull("command"),
            cwd = body.stringOrNull("cwd"),
            exitCode = body.longOrNull("exit_code"),
            durationMs = body.longOrNull("duration_ms"),
            output = body.stringOrNull("output"),
            changes =
                body.optJSONArray("changes").objects().map { change ->
                    AgentFileChange(
                        path = change.optString("path"),
                        diff = change.optString("diff"),
                        kind = change.stringOrNull("change"),
                    )
                },
            query = body.stringOrNull("query"),
            path = body.stringOrNull("path"),
            inputJson = body.opt("input")?.takeUnless { it == JSONObject.NULL }?.toString(),
            error = body.stringOrNull("error"),
        )

    /**
     * Reads approval choices, dropping choices without an id, labelling unlabelled ones by id and treating only
     * `effect: allow` as allowing.
     */
    private fun approval(body: JSONObject): AgentItemBody.Approval =
        AgentItemBody.Approval(
            choices =
                body.optJSONArray("choices").objects().mapNotNull { choice ->
                    val id = choice.stringOrNull("id") ?: return@mapNotNull null
                    AgentApprovalChoice(
                        id = id,
                        label = choice.stringOrNull("label") ?: id,
                        allows = choice.optString("effect") == "allow",
                    )
                },
            answeredChoiceId = body.optJSONObject("answer")?.stringOrNull("choice"),
        )

    /**
     * Reads the asked questions and their options, dropping entries without an id, and leaves `answers` null until the
     * item carries an `answer` array.
     */
    private fun question(body: JSONObject): AgentItemBody.Question =
        AgentItemBody.Question(
            answerViaMessage = body.optString("answer_via") == "message",
            questions =
                body.optJSONArray("questions").objects().mapNotNull { asked ->
                    AgentQuestion(
                        id = asked.stringOrNull("id") ?: return@mapNotNull null,
                        header = asked.stringOrNull("header"),
                        text = asked.optString("text"),
                        options =
                            asked.optJSONArray("options").objects().mapNotNull { option ->
                                val id = option.stringOrNull("id") ?: return@mapNotNull null
                                AgentQuestionOption(
                                    id = id,
                                    label = option.stringOrNull("label") ?: id,
                                    description = option.stringOrNull("description"),
                                )
                            },
                        multiple = asked.optBoolean("multiple"),
                        allowText = asked.optBoolean("allow_text"),
                        secret = asked.optBoolean("secret"),
                    )
                },
            answers =
                body.optJSONArray("answer")?.objects()?.map { answer ->
                    AgentQuestionAnswer(
                        questionId = answer.optString("question"),
                        optionIds = answer.optJSONArray("options").strings(),
                        text = answer.stringOrNull("text"),
                    )
                },
        )

    /** Reads plan entries, treating any state other than `running` or `done` as pending. */
    private fun plan(body: JSONObject): AgentItemBody.Plan =
        AgentItemBody.Plan(
            text = body.stringOrNull("text"),
            entries =
                body.optJSONArray("entries").objects().map { entry ->
                    AgentPlanEntry(
                        text = entry.optString("text"),
                        state =
                            when (entry.optString("state")) {
                                "running" -> AgentPlanEntryState.Running
                                "done" -> AgentPlanEntryState.Done
                                else -> AgentPlanEntryState.Pending
                            },
                    )
                },
        )

    /**
     * Reads session settings, actions, commands, version, title and rights, dropping entries that lack their id or
     * name.
     */
    private fun session(body: JSONObject): AgentItemBody.Session =
        AgentItemBody.Session(
            settings =
                body.optJSONArray("settings").objects().mapNotNull { setting ->
                    AgentSessionSetting(
                        id = setting.stringOrNull("id") ?: return@mapNotNull null,
                        label = setting.optString("label"),
                        value = setting.stringOrNull("value"),
                        options = setting.optJSONArray("options").strings(),
                        approve = setting.optBoolean("approve"),
                    )
                },
            actions =
                body.optJSONArray("actions").objects().mapNotNull { action ->
                    val id = action.stringOrNull("id") ?: return@mapNotNull null
                    AgentSessionAction(id, action.stringOrNull("label") ?: id, action.stringOrNull("description"))
                },
            commands =
                body
                    .optJSONArray("commands")
                    ?.let { array ->
                        (0 until array.length())
                            .asSequence()
                            .mapNotNull(array::optJSONObject)
                            .mapNotNull { command ->
                                val name =
                                    command
                                        .stringOrNull("name")
                                        ?.takeIf(AgentCommandComposer::isValidCommandName)
                                        ?: return@mapNotNull null
                                AgentSessionCommand(
                                    name = name,
                                    hint = AgentCommandComposer.sanitizeHint(command.stringOrNull("hint")),
                                    description =
                                        AgentCommandComposer.sanitizeDescription(command.stringOrNull("description")),
                                )
                            }.take(MAX_AGENT_SESSION_COMMANDS)
                            .toList()
                    }.orEmpty(),
            harnessVersion = body.stringOrNull("harness_version"),
            title = body.stringOrNull("title"),
            rights = AgentRightsParser.parse(body.optJSONObject("rights")),
            label = body.stringOrNull("label"),
        )

    /** Returns the array's object elements, skipping non-objects, or an empty list for a missing array. */
    private fun JSONArray?.objects(): List<JSONObject> {
        val array = this ?: return emptyList()
        return (0 until array.length()).mapNotNull { array.optJSONObject(it) }
    }

    /** Returns the array's non-empty string elements, or an empty list for a missing array. */
    private fun JSONArray?.strings(): List<String> {
        val array = this ?: return emptyList()
        return (0 until array.length()).mapNotNull { index -> array.optString(index).takeIf(String::isNotEmpty) }
    }

    /** Returns the field's string value, or null when it is absent, JSON null or empty. */
    private fun JSONObject.stringOrNull(name: String): String? {
        val present = has(name) && !isNull(name)
        return optString(name).takeIf { present && it.isNotEmpty() }
    }

    /** Returns the field as a Long when it is a JSON number, otherwise null. */
    private fun JSONObject.longOrNull(name: String): Long? {
        val present = has(name) && !isNull(name)
        return (opt(name) as? Number)?.toLong()?.takeIf { present }
    }
}
