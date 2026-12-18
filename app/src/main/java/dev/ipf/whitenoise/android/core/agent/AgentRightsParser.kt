package dev.ipf.whitenoise.android.core.agent

import org.json.JSONArray
import org.json.JSONObject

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
