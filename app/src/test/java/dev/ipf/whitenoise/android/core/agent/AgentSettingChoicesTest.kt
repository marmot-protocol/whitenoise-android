package dev.ipf.whitenoise.android.core.agent

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentSettingChoicesTest {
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

    @Test
    fun fallbackEffortTracksTheSessionModelEvenWhenListedAfterEffort() {
        val model = setting("model").put("value", "gpt-6-luna")
        assertFalse("ultra" in read("codex", setting("effort"), model).first().options)
        model.put("value", "gpt-6.2-sol")
        assertTrue("ultra" in read("codex", setting("effort"), model).first().options)
    }

    @Test
    fun onlyOwnerRestrictedControlsRequireTheSessionOwner() {
        val restricted = setting("activity").put("owner_only", true)
        val ordinary = setting("model").put("owner_only", false)
        val body = JSONObject().put("settings", JSONArray().put(restricted).put(ordinary))
        val fields = JSONObject().put("type", "session").put("body", body)

        fun owners() = (AgentItemBodyParser.parse(fields) as AgentItemBody.Session).settings.map { it.requiredOwner }

        assertEquals(listOf("", null), owners())
        body.put("owner", JSONObject.NULL)
        assertEquals(listOf("", null), owners())
        body.put("owner", "abc")
        assertEquals(listOf("abc", null), owners())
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
