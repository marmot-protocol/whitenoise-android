package dev.ipf.whitenoise.android.core.agent

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MessageTagFfi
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
