package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.diagnostics.PerformancePhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Keeps every account-switch trace stage measurable in a release WNPerf session (#3496). */
class AccountSwitchPerformanceCoverageTest {
    /** Each stage label the trace emits maps to one closed WNPerf phase. */
    @Test
    fun everyEmittedStageHasAPhase() {
        EXPECTED_STAGES.forEach { stage ->
            requireNotNull(accountSwitchPerformancePhase(stage)) { "$stage has no WNPerf phase" }
        }
    }

    /** Row and frame stages reuse the startup phases, so both journeys read on one scale. */
    @Test
    fun sharedStagesReuseStartupPhases() {
        assertEquals(PerformancePhase.CACHED_CHAT_ROWS_READY, accountSwitchPerformancePhase("cached-chat-rows-ready"))
        assertEquals(PerformancePhase.FIRST_LOCAL_FRAME, accountSwitchPerformancePhase("first-local-frame"))
        assertEquals(
            PerformancePhase.MEMBER_DERIVED_LOCAL_READY,
            accountSwitchPerformancePhase("member-derived-local-ready"),
        )
    }

    /** A label outside the closed schema is dropped rather than emitted. */
    @Test
    fun unknownStageIsDropped() {
        assertNull(accountSwitchPerformancePhase("identity-state"))
        assertNull(accountSwitchPerformancePhase("account 1234"))
    }

    private companion object {
        val EXPECTED_STAGES =
            setOf(
                "cached-chat-rows-ready",
                "member-derived-local-ready",
                "member-derived-local-deferred",
                "top-bar-profiles-ready",
                "persisted-profiles-ready",
                "previous-shortcuts-hide-finished",
                "published",
                "bind-start",
                "seed-bound",
                "first-local-frame",
            )
    }
}
