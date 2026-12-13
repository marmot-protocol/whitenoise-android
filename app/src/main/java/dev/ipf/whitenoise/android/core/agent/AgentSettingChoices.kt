package dev.ipf.whitenoise.android.core.agent

import org.json.JSONObject

/**
 * A published list, including an empty one, always wins. Older sessions omit lists or send null.
 * Suggestions are scoped to the reporting harness and only to settings it actually exposes.
 * The connector still validates a change and reports the resulting value. An owner-only setting is held to the
 * session's named owner; when the session names none (the connector's default), the setting keeps its usual gate
 * and the core refuses a change from anyone but the owner (marmot-agents D-179, D-207).
 */
internal fun parseAgentSetting(
    setting: JSONObject,
    harness: String,
    owner: String?,
    model: String?,
): AgentSessionSetting? {
    val id = AgentItemSanitizer.identifierOrNull(setting.stringOrNull("id")) ?: return null
    val offered =
        setting
            .optJSONArray("options")
            .stringSequence()
            .mapNotNull { AgentItemSanitizer.singleLineOrNull(it, MAX_AGENT_PATH_LENGTH) }
            .take(MAX_AGENT_SETTING_OPTIONS)
            .distinct()
            .toList()
    val suggested = if (setting.isNull("options")) suggestedChoices(harness, id, model) else emptyList()
    val value = AgentItemSanitizer.singleLineOrNull(setting.stringOrNull("value"), MAX_AGENT_PATH_LENGTH)
    return AgentSessionSetting(
        id = id,
        label = AgentItemSanitizer.singleLine(setting.optString("label"), MAX_AGENT_LABEL_LENGTH),
        value = value,
        options = if (suggested.isEmpty()) offered else (suggested + listOfNotNull(value)).distinct(),
        approve = setting.optBoolean("approve"),
        suggested = suggested.isNotEmpty(),
        requiredOwner = if (setting.optBoolean("owner_only")) owner?.takeIf { it.isNotBlank() } else null,
    )
}

/**
 * Compatibility choices for connectors that predate publishing these lists themselves, taken from the connectors'
 * recorded model lists and setting enums. Scoped to the reporting harness so one agent never borrows another's list.
 */
private fun suggestedChoices(
    harness: String,
    id: String,
    model: String?,
): List<String> =
    when (harness.lowercase()) {
        "codex" -> codexChoices(id, model)
        "claude", "claude-code" ->
            when (id) {
                "model" -> listOf("default", "sonnet", "opus", "haiku", "fable")
                "permission_mode" -> listOf("default", "plan", "acceptEdits", "auto", "dontAsk", "bypassPermissions")
                else -> emptyList()
            }
        else -> emptyList()
    }

/** Codex fallback choices; the largest effort is left out for `-luna` models, which do not accept it. */
private fun codexChoices(
    id: String,
    model: String?,
): List<String> =
    when (id) {
        "model" -> codexModels
        "effort" -> if (model?.endsWith("-luna") == true) efforts.dropLast(1) else efforts
        "mode" -> listOf("default", "plan")
        "approval_policy" -> listOf("untrusted", "on-request", "on-failure", "never")
        "sandbox" -> listOf("readOnly", "workspaceWrite", "dangerFullAccess")
        else -> emptyList()
    }

private val efforts = listOf("low", "medium", "high", "xhigh", "max", "ultra")
private val codexModels =
    listOf(
        "gpt-6.2-sol",
        "gpt-6.2-astra",
        "gpt-6.1-terra",
        "gpt-6.1-sol",
        "gpt-6-astra",
        "gpt-6-sol",
        "gpt-6-luna",
        "gpt-5.6-sol",
        "gpt-5.6-terra",
        "gpt-5.6-luna",
    )

/** Model first and Reasoning effort second in every view of the session; the rest keep the agent's order. */
internal fun settingPriority(id: String): Int =
    when (id) {
        "model" -> 0
        "effort" -> 1
        else -> 2
    }
