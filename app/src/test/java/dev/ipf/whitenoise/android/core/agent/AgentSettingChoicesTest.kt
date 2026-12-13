package dev.ipf.whitenoise.android.core.agent

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** How a session item's settings become the choice lists the composer, Agent details and Activity share. */
class AgentSettingChoicesTest {
    /** An absent or null list offers only the reporting harness's suggestions, and only for settings it exposes. */
    @Test
    fun omittedAndNullListsOfferOnlyTheReportingHarnessChoices() {
        val model = setting("model").put("value", "special")
        val codex = read("codex", model).single()
        val claude = read("claude", model.put("options", JSONObject.NULL)).single()
        assertTrue(codex.suggested)
        assertTrue(claude.suggested)
        assertTrue("gpt-6.2-sol" in codex.options)
        assertTrue("sonnet" in claude.options)
        assertEquals(setOf("special"), codex.options.intersect(claude.options.toSet()))
        assertTrue(read("custom", model).single().options.isEmpty())
        assertTrue(read("codex", setting("permission_mode")).single().options.isEmpty())
        assertTrue(read("claude", setting("folder")).single().options.isEmpty())
    }

    /** A list the agent publishes replaces the suggestions, even an empty or malformed one. */
    @Test
    fun publishedChoicesWinEvenWhenEmptyOrUnusable() {
        val setting = setting("model").put("value", "old")
        val offered = listOf("B", "A", "other/model[context=32k]")
        val model = read("codex", setting.put("options", JSONArray(offered))).single()
        assertEquals(offered, model.options)
        assertFalse(model.suggested)
        assertTrue(read("codex", setting.put("options", JSONArray())).single().options.isEmpty())
        assertTrue(read("codex", setting.put("options", false)).single().options.isEmpty())
    }

    /** Permission and sandbox choices keep their wire tokens and the approve gate the agent declared. */
    @Test
    fun permissionModesAndSandboxKeepTheWireValuesAndApprovalGate() {
        val permission = setting("permission_mode").put("approve", true)
        val modes = read("claude-code", permission).single()
        assertTrue(modes.approve)
        assertTrue("bypassPermissions" in modes.options)
        val limited = read("claude", permission.put("options", JSONArray().put("plan"))).single()
        assertEquals(listOf("plan"), limited.options)
        val choices = read("codex", setting("sandbox").put("approve", true), setting("approval_policy"))
        assertTrue(choices.first().approve)
        assertEquals(listOf("readOnly", "workspaceWrite", "dangerFullAccess"), choices.first().options)
        assertTrue("on-request" in choices.last().options)
    }

    /** The suggested efforts follow the session's model wherever the model appears in the list. */
    @Test
    fun fallbackEffortTracksTheSessionModelEvenWhenListedAfterEffort() {
        val model = setting("model").put("value", "gpt-6-luna")

        fun efforts() = read("codex", setting("effort"), model).single { it.id == "effort" }.options

        assertFalse("ultra" in efforts())
        model.put("value", "gpt-6.2-sol")
        assertTrue("ultra" in efforts())
    }

    /**
     * Only an owner-only setting is held to a named owner. Without one (the connector's default) it keeps its usual
     * gate, so the owner is not locked out of the core's own settings.
     */
    @Test
    fun onlyOwnerRestrictedControlsRequireANamedSessionOwner() {
        val restricted = setting("activity").put("owner_only", true)
        val ordinary = setting("mode").put("owner_only", false)
        val body = JSONObject().put("settings", JSONArray().put(restricted).put(ordinary))
        val fields = JSONObject().put("type", "session").put("body", body)

        fun owners() = (AgentItemBodyParser.parse(fields) as AgentItemBody.Session).settings.map { it.requiredOwner }

        assertEquals(listOf(null, null), owners())
        body.put("owner", JSONObject.NULL)
        assertEquals(listOf(null, null), owners())
        body.put("owner", " ")
        assertEquals(listOf(null, null), owners())
        body.put("owner", "abc")
        assertEquals(listOf("abc", null), owners())
    }

    /** Entries without a valid id do not count toward the cap, and Model and Reasoning effort lead every view. */
    @Test
    fun invalidEntriesDoNotCountTowardTheCapAndModelLeads() {
        val invalid = List(MAX_AGENT_SESSION_SETTINGS) { JSONObject().put("label", "no id") }
        val settings = read("codex", *invalid.toTypedArray(), setting("mode"), setting("effort"), setting("model"))
        assertEquals(listOf("model", "effort", "mode"), settings.map { it.id })
    }

    private fun setting(id: String) = JSONObject().put("id", id).put("label", id)

    private fun read(
        harness: String,
        vararg settings: JSONObject,
    ): List<AgentSessionSetting> {
        val body = JSONObject().put("settings", JSONArray(settings.toList()))
        val fields = JSONObject().put("type", "session").put("body", body)
        return (AgentItemBodyParser.parse(fields, harness) as AgentItemBody.Session).settings
    }
}
