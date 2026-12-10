package dev.ipf.whitenoise.android.core.agent

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MessageTagFfi
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Turn usage, who started a turn, error retries and cut marks are read from the item without losing older fields. */
class AgentItemDetailsParserTest {
    private fun parse(
        type: String,
        body: String,
    ) = AgentItemBodyParser.parse(JSONObject("""{"type":"$type","body":$body}"""))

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
