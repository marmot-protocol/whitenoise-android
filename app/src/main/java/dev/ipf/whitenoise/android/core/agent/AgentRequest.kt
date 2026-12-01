package dev.ipf.whitenoise.android.core.agent

import org.json.JSONArray
import org.json.JSONObject

/**
 * An answer or a control a person sends to one agent as a kind 1202 event.
 *
 * [words] is the plain rendering a client that knows nothing about agents shows.
 */
sealed interface AgentRequest {
    val words: String

    /** Answers an approval with one of the choices it offered. */
    data class Choice(
        val choiceId: String,
        override val words: String,
    ) : AgentRequest

    /**
     * Answers a question item, one entry per question. [secret] marks an answer to a secret question, which may go
     * only to a chat of the viewer and the asking agent. The send checks the controller's cached roster again under
     * the group's commit lock, which narrows the window but cannot see a commit that has not reached that roster yet;
     * a member-restricted send in MDK closes it.
     */
    data class Questions(
        val answers: List<AgentQuestionAnswer>,
        override val words: String,
        val secret: Boolean = false,
    ) : AgentRequest

    /** Stops the agent's running turn in this chat. */
    data class Interrupt(
        override val words: String,
    ) : AgentRequest

    data class NewSession(
        override val words: String,
    ) : AgentRequest

    data class Set(
        val setting: String,
        val value: String,
        override val words: String,
    ) : AgentRequest

    data class Own(
        val id: String,
        override val words: String,
    ) : AgentRequest
}

/** One event ready for MDK to send. */
data class AgentRequestEvent(
    val kind: ULong,
    val content: String,
    val tags: List<List<String>>,
)

/** Writes requests in the shape MDK validates and agents read: `p`, `e` and a `details` JSON object. */
object AgentRequestEncoder {
    /**
     * Encodes [request] for the agent [agentPubkeyHex]. [targetRowId] is the timeline row of the item it
     * answers or stops: the item's first event, which MDK keeps as the row's id.
     */
    fun encode(
        agentPubkeyHex: String,
        targetRowId: String?,
        request: AgentRequest,
    ): AgentRequestEvent {
        val tags =
            buildList {
                add(listOf("p", agentPubkeyHex))
                add(listOf("details", details(request).toString()))
                targetRowId?.let { add(listOf("e", it)) }
            }
        return AgentRequestEvent(kind = AgentItemReader.REQUEST_KIND, content = request.words, tags = tags)
    }

    /** Builds the `details` tag JSON, naming the request's action and the fields that action carries. */
    private fun details(request: AgentRequest): JSONObject =
        when (request) {
            is AgentRequest.Choice -> JSONObject().put("action", "choice").put("choice", request.choiceId)
            is AgentRequest.Questions ->
                JSONObject().put("action", "questions").put(
                    "questions",
                    JSONArray(
                        request.answers.map { answer ->
                            JSONObject()
                                .put("question", answer.questionId)
                                .put("options", JSONArray(answer.optionIds))
                                .apply { answer.text?.let { put("text", it) } }
                        },
                    ),
                )
            is AgentRequest.Interrupt -> JSONObject().put("action", "interrupt")
            is AgentRequest.NewSession -> JSONObject().put("action", "new_session")
            is AgentRequest.Set ->
                JSONObject().put("action", "set").put("setting", request.setting).put("value", request.value)
            is AgentRequest.Own -> JSONObject().put("action", "own").put("id", request.id)
        }
}
