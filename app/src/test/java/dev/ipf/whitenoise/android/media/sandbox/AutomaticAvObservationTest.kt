package dev.ipf.whitenoise.android.media.sandbox

import org.junit.Assert.assertEquals
import org.junit.Test

/** Checks the bounds on scheduled process-absence observations for automatic media probes. */
class AutomaticAvObservationTest {
    /** Automatic probes get four prompt checks before the usual held-worker backoff. */
    @Test
    fun automaticRetirementObservesExitPromptlyThenBacksOff() {
        val automaticDelays = (0..4).map(AutomaticAvIdentity::automaticObservationDelay)
        assertEquals(listOf(10L, 10L, 10L, 10L, 100L), automaticDelays)
        assertEquals(100L, AutomaticAvIdentity.automaticObservationDelay(83))
        assertEquals(1_000L, AutomaticAvIdentity.automaticObservationDelay(84))
    }
}
