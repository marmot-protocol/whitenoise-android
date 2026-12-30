package dev.ipf.whitenoise.android.state

import android.os.SystemClock
import dev.ipf.marmotkit.AgentItemStateFfi
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.marmotkit.ReceivedMessageFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.agent.AGENT_MODEL_SETTING_ID
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemBodyParser
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.core.agent.AgentItemSanitizer
import dev.ipf.whitenoise.android.core.agent.AgentNoticeKind
import dev.ipf.whitenoise.android.core.agent.MAX_AGENT_PATH_LENGTH
import org.json.JSONObject
import java.util.Locale

internal enum class AgentModelChangeStatus {
    Pending,
    Confirmed,
    Unconfirmed,
}

/** The model a person selected for an agent's next fresh prompt. */
internal data class AgentModelChange(
    val target: AgentRequestTarget,
    val session: String,
    val value: String,
    val token: String,
    val eventId: String? = null,
    val expiresAt: Long = SystemClock.elapsedRealtime() + AGENT_MODEL_TIMEOUT_MILLIS,
    val status: AgentModelChangeStatus = AgentModelChangeStatus.Pending,
    val followUpTurnRowId: String? = null,
    val confirmedVersion: Long? = null,
    val displayValue: String = value,
) {
    /** Checks whether a pending choice outlived its confirmation window. */
    fun timedOut(now: Long): Boolean = status == AgentModelChangeStatus.Pending && now >= expiresAt

    /** True when this confirmed choice lets a fresh prompt go out against the reported session. */
    fun allowsPrompt(
        current: AgentModelSession?,
        allowFollowUp: Boolean,
    ): Boolean {
        if (status != AgentModelChangeStatus.Confirmed || current == null || !current.reports(this)) return false
        val activeTurn = current.activeTurnRowId.takeIf { current.foldsPromptsIntoActiveTurn }
        return if (activeTurn == null) followUpTurnRowId == null else allowFollowUp && followUpTurnRowId == activeTurn
    }

    /** True when [other] is the same choice, so a revalidated send still owns it. */
    fun samePromptChoice(other: AgentModelChange): Boolean =
        token == other.token &&
            target == other.target &&
            session == other.session &&
            value == other.value &&
            followUpTurnRowId == other.followUpTurnRowId
}

/** The model and prompt behavior the agent currently reports for its open session. */
internal data class AgentModelSession(
    val rowId: String,
    val session: String,
    val model: String?,
    val foldsPromptsIntoActiveTurn: Boolean,
    val activeTurnRowId: String?,
    val version: Long,
    /** Whether this session may receive unaddressed group prompts. */
    val answersUnaddressed: Boolean = false,
    /** Human-readable display label for [model] when published via `option_labels`. */
    val modelLabel: String? = model,
) {
    /** Display label for [model], falling back to the raw wire model id. */
    val displayModel: String? get() = modelLabel ?: model

    /** True when this session is the one the choice targets and reports its model. */
    fun reports(change: AgentModelChange): Boolean =
        rowId == change.target.rowId &&
            session == change.session &&
            agentModelMatches(change.value, model) &&
            change.confirmedVersion?.let { it <= version } != false
}

/**
 * How to name this choice beside the model of [current], as when the notice offers one in place of the other: by their
 * labels, or by their exact ids when one label would stand for two different models.
 */
internal fun AgentModelChange.namesBeside(current: AgentModelSession?): Pair<String, String?> {
    val model = current?.model
    val label = current?.displayModel
    val looksAlike = displayValue.trim().equals(label?.trim(), ignoreCase = true)
    return if (model == null || agentModelMatches(value, model) || !looksAlike) {
        displayValue to label
    } else {
        exactModelText(value) to exactModelText(model)
    }
}

/** [model] for display, with spaces around it, which would not show, written as their codes. */
private fun exactModelText(model: String): String {
    fun codes(spaces: String) = spaces.map { "\\u%04x".format(Locale.ROOT, it.code) }.joinToString("")
    val name = AgentItemSanitizer.singleLine(model, MAX_AGENT_PATH_LENGTH)
    return codes(model.takeWhile(Char::isWhitespace)) + name + codes(model.takeLastWhile(Char::isWhitespace))
}

/** A settlement must name the request and itself report the selected model in the targeted session. */
internal data class AgentModelSettlement(
    val sender: String,
    val requestId: String,
    val rowId: String?,
    val session: String?,
    val model: String?,
    val refused: Boolean,
    val version: Long?,
) {
    /** True when the receipt confirms exactly this choice. */
    fun matches(change: AgentModelChange): Boolean =
        rowId == change.target.rowId &&
            session == change.session &&
            agentModelMatches(change.value, model) &&
            version != null
}

/**
 * True when the model an agent reports is the one a person chose. An agent can confirm a short name such as "sonnet"
 * and report the full id it resolved, such as "claude-sonnet-4-5" or "claude-3-5-sonnet-20241022", once the next turn
 * starts. A chosen name without a separator therefore also matches a reported id that holds it as a whole part
 * followed only by version numbers, so "o3" does not match "o3-mini". "default" names no model and only matches
 * itself.
 */
internal fun agentModelMatches(
    chosen: String,
    reported: String?,
): Boolean =
    when {
        reported == null -> false
        reported == chosen -> true
        chosen.isEmpty() || chosen.equals(AGENT_DEFAULT_MODEL, ignoreCase = true) -> false
        chosen.any { it in MODEL_ID_SEPARATORS } -> false
        else -> {
            val parts = reported.split(*MODEL_ID_SEPARATORS)
            val at = parts.indexOfFirst { it.equals(chosen, ignoreCase = true) }
            at >= 0 && parts.drop(at + 1).all { part -> part.isNotEmpty() && part.all(Char::isDigit) }
        }
    }

private const val AGENT_DEFAULT_MODEL = "default"
private val MODEL_ID_SEPARATORS = charArrayOf('-', '.', '_', ':', '/', '@', ' ')

/** Reads model receipts from valid native history records. */
internal fun AppMessageRecordFfi.agentModelSettlements(): Sequence<AgentModelSettlement> =
    if (invalidated) emptySequence() else rawAgentModelSettlements(kind, sender, messageIdHex, tags)

/** Reads model receipts from freshly received native messages. */
internal fun ReceivedMessageFfi.agentModelSettlements(): Sequence<AgentModelSettlement> =
    rawAgentModelSettlements(
        kind,
        sender,
        messageIdHex,
        tags,
    )

/** Reads receipts from agent items and their subsequent edits. */
@Suppress("ReturnCount") // Validate the event and the required tags before decoding its body.
private fun rawAgentModelSettlements(
    kind: ULong,
    sender: String,
    messageId: String,
    tags: List<MessageTagFfi>,
): Sequence<AgentModelSettlement> {
    if (kind != AgentItemReader.ITEM_KIND && kind != MESSAGE_EDIT_EVENT_KIND) return emptySequence()
    val requestIds = tags.agentSettlementIds().toList()
    if (requestIds.isEmpty()) return emptySequence()
    val fields = tags.singleTagValue("fields") ?: return emptySequence()
    val session = tags.singleTagValue("session")
    val rowId = tags.singleTagValue("e") ?: messageId
    val version = tags.singleTagValue("v")?.toLongOrNull()
    return agentModelSettlements(sender, rowId, session, fields, version, requestIds.asSequence())
}

/** Reads receipts from authoritative timeline rows while skipping deleted or invalidated rows. */
internal fun TimelineMessageRecordFfi.projectedAgentModelSettlements(): Sequence<AgentModelSettlement> {
    val item = agentItem?.takeUnless { deleted || invalidationStatus != null } ?: return emptySequence()
    return agentModelSettlements(
        sender,
        messageIdHex,
        item.session,
        item.fieldsJson,
        item.version.toLong(),
        item.settles.asSequence(),
    )
}

/** Decodes a model-bearing session or refusal as a receipt for each named request. */
@Suppress("LongParameterList") // Raw and projected message types each supply these wire fields.
private fun agentModelSettlements(
    sender: String,
    rowId: String,
    session: String?,
    fields: String,
    version: Long?,
    requestIds: Sequence<String>,
): Sequence<AgentModelSettlement> {
    val body = parseAgentModelBody(fields)
    val refused = (body as? AgentItemBody.Notice)?.kind == AgentNoticeKind.Refused
    val model = (body as? AgentItemBody.Session)?.reportedModel
    if (!refused && model == null) return emptySequence()
    return requestIds.map { AgentModelSettlement(sender, it, rowId, session, model, refused, version) }
}

/** Reads the open session and its active turn from timeline rows, or null when none is open. */
@Suppress("ReturnCount") // Each missing or unusable session field closes the send gate.
internal fun TimelineMessageRecordFfi.currentAgentModelSession(turn: TimelineMessageRecordFfi?): AgentModelSession? {
    val item = agentItem ?: return null
    val session = item.session?.takeIf(String::isNotBlank) ?: return null
    if (!item.state.isOpen()) return null
    val body = parseAgentModelBody(item.fieldsJson) as? AgentItemBody.Session ?: return null
    val activeTurnRowId =
        turn?.messageIdHex?.takeIf {
            val current = turn.agentItem
            current != null && current.session == session && current.state.isOpen()
        }
    return AgentModelSession(
        messageIdHex,
        session,
        body.reportedModel,
        body.foldsPromptsIntoActiveTurn,
        activeTurnRowId,
        item.version.toLong(),
        body.answersUnaddressed,
        body.reportedModelLabel,
    )
}

/**
 * Explicit `mentions` and an absent setting leave unaddressed group text available.
 * A reported `default` can mean every message, so keep the hold in that case.
 */
internal val AgentItemBody.Session.answersUnaddressed: Boolean
    get() = settings.firstOrNull { it.id == AGENT_ANSWERS_SETTING_ID }?.let { it.value != "mentions" } ?: false

internal const val AGENT_ANSWERS_SETTING_ID = "answers"

internal val AgentItemBody.Session.reportedModel: String?
    get() = settings.firstOrNull { it.id == AGENT_MODEL_SETTING_ID }?.value

internal val AgentItemBody.Session.reportedModelLabel: String?
    get() = settings.firstOrNull { it.id == AGENT_MODEL_SETTING_ID }?.displayValue

/** Ignores malformed or unsupported model receipt bodies. */
private fun parseAgentModelBody(fields: String): AgentItemBody? =
    runCatching {
        AgentItemBodyParser.parse(JSONObject(fields))
    }.getOrNull()

/** A running or waiting item still belongs to the live model-control session. */
private fun AgentItemStateFfi.isOpen(): Boolean = this == AgentItemStateFfi.RUNNING || this == AgentItemStateFfi.WAITING

internal const val AGENT_MODEL_TIMEOUT_MILLIS = 45_000L

/**
 * Carries an explicit Send through UI consent and authoritative model admission. [exactText] is true for a translation
 * the person edited, which goes out with the spaces and line breaks they left at its ends.
 */
internal data class ComposerAgentPrompt(
    val text: String,
    val recipientPreviewIsCurrent: (() -> Boolean)? = null,
    val draftText: String = text,
    val exactText: Boolean = false,
) {
    /** Checks that the recipient preview the Send was checked against still describes the route. */
    fun isCurrent(): Boolean = recipientPreviewIsCurrent?.invoke() != false
}

/** The exact addressed text and model choices admitted together by the composer. */
internal data class AgentAddressedComposerPrompt(
    val text: String,
    val modelChoices: List<AgentModelChange>,
)

/** Retry keeps the staged media and caption when a newer model choice has not been confirmed. */
internal class AgentModelPromptHeld : IllegalStateException("Agent model choice has not settled")
