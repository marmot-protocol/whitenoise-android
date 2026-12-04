package dev.ipf.whitenoise.android.media.sandbox

import org.junit.Assert.assertEquals
import org.junit.Test

/** Checks the bounds on scheduled process-absence observations for automatic media probes. */
class AutomaticAvObservationTest {
    /** Automatic probes get four prompt checks before the usual held-worker backoff. */
    @Test
    fun automaticRetirementObservesExitPromptlyThenBacksOff() {
        val pollTimes =
            (0..84)
                .map(AutomaticAvIdentity::automaticObservationDelay)
                .runningFold(0L, Long::plus)
                .drop(1)
        val regularPollTimes = (1..80).map { it * 100L } + 9_000L

        assertEquals(listOf(10L, 20L, 30L, 40L) + regularPollTimes, pollTimes)
    }
}
