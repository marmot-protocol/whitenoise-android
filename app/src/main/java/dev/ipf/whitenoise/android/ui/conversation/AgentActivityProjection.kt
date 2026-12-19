package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.marmotkit.AgentItemStateFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.core.agent.isAgentOwnThreadMessage
import dev.ipf.whitenoise.android.state.MESSAGE_EDIT_EVENT_KIND
import dev.ipf.whitenoise.android.state.TimelineMessage
import org.json.JSONObject

/** The same visible rows back painting, navigation and viewport measurements. */
internal fun conversationTimelineRowVisible(row: TimelineMessage): Boolean {
    if (MessageProjector.isEdit(row.record)) return false
    return projectedRowVisible(row.projected)
}

/** Counts renderable rows before the controller installs a native startup snapshot. */
internal fun conversationTimelineRowVisible(row: TimelineMessageRecordFfi): Boolean {
    if (row.kind == MESSAGE_EDIT_EVENT_KIND) return false
    return projectedRowVisible(row)
}

/** Applies the shared activity filter to projected rows while admitting local placeholders. */
private fun projectedRowVisible(projected: TimelineMessageRecordFfi?): Boolean {
    val item = projected?.agentItem
    return when {
        projected == null -> true
        item == null -> !projected.isAgentOwnThreadMessage()
        projected.deleted -> false
        else ->
            when (item.itemType) {
                "approval", "question" -> item.state == AgentItemStateFfi.WAITING
                "turn" -> item.state == AgentItemStateFfi.FAILED
                "error" -> true
                "notice" -> isAgentRefusal(item.fieldsJson)
                else -> false
            }
    }
}

/** True when the item fields describe a `refused` notice, and false when the JSON cannot be read. */
private fun isAgentRefusal(fieldsJson: String): Boolean =
    runCatching { JSONObject(fieldsJson).optJSONObject("body")?.optString("kind") == "refused" }
        .getOrDefault(false)
