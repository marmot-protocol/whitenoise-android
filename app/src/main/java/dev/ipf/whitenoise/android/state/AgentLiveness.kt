package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.TimelineMessageRecordFfi
import org.json.JSONObject

/** An agent's own report of whether it runs, from the status notice it keeps up to date in its owner's chat. */
internal data class AgentLiveness(
    val stopped: Boolean,
    val updatedAt: Long,
    val heartbeatSecs: Long,
) {
    /** Whether the agent said it stopped, or missed its own next report by more than [GRACE_SECS]. */
    fun isOffline(nowSecs: Long): Boolean = stopped || nowSecs - updatedAt > heartbeatSecs + GRACE_SECS

    companion object {
        /** The item type of the agent's notices. */
        const val NOTICE_ITEM = "notice"

        /** The complete text of a status notice in either state, which is what a history search can find it by. */
        val NOTICE_TEXTS = listOf("Running", "Stopped")

        private const val GRACE_SECS = 300L
        private val HEARTBEAT_SECS = 60L..86_400L

        /** The newest report among an agent's [rows], or null when it never made one that can be read. */
        fun newest(rows: List<TimelineMessageRecordFfi>): AgentLiveness? =
            rows
                .filter { it.isUsableAgentItem(NOTICE_ITEM) }
                .mapNotNull { row -> row.agentItem?.fieldsJson?.let(::parse) }
                .maxByOrNull { it.updatedAt }

        /** Reads a notice's fields. Anything but a complete status report is null, and unknown fields are ignored. */
        fun parse(fieldsJson: String): AgentLiveness? {
            val body = runCatching { JSONObject(fieldsJson) }.getOrNull()?.optJSONObject("body")
            val report = body?.takeIf { it.opt("kind") == "status" }?.optJSONObject("liveness")
            val stopped =
                when (report?.opt("status")) {
                    "running" -> false
                    "stopped" -> true
                    else -> null
                }
            val updatedAt = (report?.opt("updated_at") as? Number)?.toLong()?.takeIf { it > 0 }
            val heartbeat = (report?.opt("heartbeat_secs") as? Number)?.toLong()?.coerceIn(HEARTBEAT_SECS)
            return if (stopped == null || updatedAt == null || heartbeat == null) {
                null
            } else {
                AgentLiveness(stopped, updatedAt, heartbeat)
            }
        }
    }
}
