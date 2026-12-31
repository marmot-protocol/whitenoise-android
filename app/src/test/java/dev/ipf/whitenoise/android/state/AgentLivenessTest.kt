package dev.ipf.whitenoise.android.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The status notice an agent keeps in its owner's chat. */
class AgentLivenessTest {
    /** A complete notice gives its state and times. */
    @Test
    fun aStatusNoticeIsRead() {
        assertEquals(AgentLiveness(false, NOW, 900), AgentLiveness.parse(notice("running")))
        assertEquals(AgentLiveness(true, NOW, 900), AgentLiveness.parse(notice("stopped")))
        val newer =
            """{"type":"notice","v":9,"body":{"kind":"status","more":[1],"liveness":{"status":"running",""" +
                """"updated_at":$NOW,"heartbeat_secs":900,"reason":"x"}}}"""
        assertEquals(AgentLiveness(false, NOW, 900), AgentLiveness.parse(newer))
    }

    /** Anything that is not a complete report says nothing, so the agent is never called offline for it. */
    @Test
    fun otherNoticesAndDamagedReportsSayNothing() {
        listOf(
            "",
            "[]",
            "{}",
            """{"body":"status"}""",
            """{"body":{"kind":"warning","liveness":{"status":"stopped","updated_at":$NOW,"heartbeat_secs":900}}}""",
            """{"body":{"kind":"status","liveness":null}}""",
            notice("paused"),
            notice("stopped", updatedAt = "\"$NOW\""),
            notice("stopped", updatedAt = "0"),
            notice("stopped", updatedAt = "-5"),
            notice("stopped", heartbeat = "null"),
        ).forEach { assertNull(it, AgentLiveness.parse(it)) }
    }

    /** A stopped agent and an overdue report both read as offline. */
    @Test
    fun anAgentIsOfflineWhenItSaysSoOrMissesItsNextReport() {
        val running = AgentLiveness(stopped = false, updatedAt = NOW, heartbeatSecs = 900)
        assertTrue(running.copy(stopped = true).isOffline(NOW))
        assertFalse(running.isOffline(NOW + 900 + 300))
        assertTrue(running.isOffline(NOW + 900 + 301))
        assertFalse("a clock that runs behind is not a missed report", running.isOffline(NOW - 5_000))
    }

    /** An agent cannot keep itself online for years, or flicker, with an absurd heartbeat. */
    @Test
    fun theHeartbeatIsBounded() {
        assertEquals(86_400L, AgentLiveness.parse(notice("running", heartbeat = "99999999999"))?.heartbeatSecs)
        assertEquals(60L, AgentLiveness.parse(notice("running", heartbeat = "0"))?.heartbeatSecs)
    }

    /** A status notice as the connector sends it. */
    private fun notice(
        status: String,
        updatedAt: String = "$NOW",
        heartbeat: String = "900",
    ) = """{"type":"notice","body":{"kind":"status","liveness":{"status":"$status","updated_at":$updatedAt,""" +
        """"heartbeat_secs":$heartbeat}}}"""

    private companion object {
        const val NOW = 1_800_000_000L
    }
}
