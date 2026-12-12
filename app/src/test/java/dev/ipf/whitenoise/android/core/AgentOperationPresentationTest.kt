package dev.ipf.whitenoise.android.core

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MessageTagFfi
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentOperationPresentationTest {
    @Test
    fun structuredToolCallMapsPreviewArgumentsAndCompletionMetadata() {
        val record =
            agentOperation(
                """
                {
                    "event_type":"tool_call",
                    "name":"mcp__fff_whitenoise_android__grep",
                    "preview":"AgentOperation\napp/src/main",
                    "status":"completed",
                    "text":"⚙️ mcp__fff_whitenoise_android__grep: \"AgentOperation\"",
                    "details":{"args":{"query":"AgentOperation","paths":["app/src","test"]}},
                    "ok":true,
                    "duration_ms":1250,
                    "v":1
                }
                """.trimIndent(),
            )

        val presentation = AgentOperationProjector.project(record)
        assertNotNull(presentation)
        presentation!!

        assertEquals("tool_call", presentation.eventType)
        assertEquals("mcp__fff_whitenoise_android__grep", presentation.name)
        assertEquals("AgentOperation\napp/src/main", presentation.preview)
        assertEquals("AgentOperation\napp/src/main", presentation.collapsedText)
        assertEquals("completed", presentation.status)
        assertEquals(true, presentation.ok)
        assertEquals(1250L, presentation.durationMs)
        assertTrue(presentation.canExpand)
        assertFalse(presentation.argumentsJson.orEmpty().contains('\n'))
        val arguments = JSONObject(presentation.argumentsJson.orEmpty())
        assertEquals("AgentOperation", arguments.getString("query"))
        assertEquals("test", arguments.getJSONArray("paths").getString(1))
    }

    /** A deeply nested payload from a group member renders as bounded text instead of overflowing the UI stack. */
    @Test
    fun deeplyNestedPayloadFallsBackToText() {
        val nested = """{"text":"x","details":{"args":""" + "[".repeat(30_000) + "]".repeat(30_000) + "}}"
        val presentation = requireNotNull(AgentOperationProjector.project(agentOperation(nested)))

        assertEquals(nested.take(4_096), presentation.text)
        assertEquals(null, presentation.argumentsJson)
    }

    @Test
    fun missingDetailsKeepsPreviewExpandableWithoutInventingArguments() {
        val presentation =
            AgentOperationProjector.project(
                agentOperation(
                    """{"event_type":"tool_call","status":"started","text":"Searching","preview":"needle","v":1}""",
                    tags =
                        listOf(
                            MessageTagFfi(listOf("operation-name", "grep")),
                            MessageTagFfi(listOf("operation-status", "started")),
                        ),
                ),
            )
        assertNotNull(presentation)
        presentation!!

        assertEquals("grep", presentation.name)
        assertEquals("needle", presentation.collapsedText)
        assertEquals(null, presentation.argumentsJson)
        assertEquals(null, presentation.ok)
        assertEquals(null, presentation.durationMs)
        assertTrue(presentation.canExpand)
    }

    @Test
    fun textOnlyOperationRemainsExpandable() {
        val presentation =
            AgentOperationProjector.project(
                agentOperation("A long tool summary without structured details"),
            )

        assertNotNull(presentation)
        assertEquals("A long tool summary without structured details", presentation!!.collapsedText)
        assertTrue(presentation.canExpand)
    }

    @Test
    fun argumentsArePrettyPrintedOnlyForExpandedDisplay() {
        val compact = "{\"query\":\"AgentOperation\",\"paths\":[\"app/src\",\"test\"]}"

        val formatted = formatAgentOperationArguments(compact)

        assertTrue(formatted.contains('\n'))
        assertEquals("AgentOperation", JSONObject(formatted).getString("query"))
    }

    @Test
    fun argumentsOverTheNestingLimitAreShownWithoutFormatting() {
        val nested = "[".repeat(65) + "0" + "]".repeat(65)

        assertEquals(nested, formatAgentOperationArguments(nested))
    }

    /** Legacy kind-1202 arguments stay capped at 8,192 chars while current kind-1201 tool inputs stay intact. */
    @Test
    fun legacyArgumentsRespectCapWhileCurrentToolInputPreservesLargeJson() {
        val largePayload = "j".repeat(20_000)
        val largeInput = JSONObject().put("payload", largePayload).put("complete", true).toString()

        assertEquals(8_192, formatAgentOperationArguments(largeInput).length)

        val formatted = formatAgentToolInputJson(largeInput)
        assertTrue(formatted.contains('\n'))
        val parsed = JSONObject(formatted)
        assertEquals(largePayload, parsed.getString("payload"))
        assertTrue(parsed.getBoolean("complete"))
    }

    @Test
    fun nonAgentOperationDoesNotMapToToolCallPresentation() {
        assertEquals(null, AgentOperationProjector.project(agentOperation("hello").copy(kind = 9uL)))
        assertFalse(MessageProjector.isAgentOperation(agentOperation("hello").copy(kind = 9uL)))
    }

    /** Builds a received agent-operation (kind 1202) record with the given text and tags. */
    private fun agentOperation(
        plaintext: String,
        tags: List<MessageTagFfi> = emptyList(),
    ) = AppMessageRecordFfi(
        invalidated = false,
        messageIdHex = "operation-1",
        direction = "received",
        groupIdHex = "group",
        sender = "agent",
        plaintext = plaintext,
        contentTokens = MarkdownDocumentFfi(truncated = false, blocks = emptyList(), blankLinesBefore = ByteArray(0)),
        kind = 1202uL,
        tags = tags,
        sourceEpoch = null,
        retentionSeconds = null,
        retentionExpiresAt = null,
        recordedAt = 1uL,
        receivedAt = 1uL,
        sticker = null,
    )
}
