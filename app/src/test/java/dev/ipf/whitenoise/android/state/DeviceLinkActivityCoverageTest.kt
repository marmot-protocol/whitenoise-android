package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Durable passive-read and event-filter boundaries for incoming device-link activity. */
class DeviceLinkActivityCoverageTest {
    /** The native adapter exposes only the passive read, routed through the runtime's IO dispatcher. */
    @Test
    fun activityAdapterOnlyReadsThePassiveView() {
        val binding = source("ui/devices/DeviceLinkActivityBinding.kt")
        val methods = Regex("override suspend fun (\\w+)").findAll(binding).map { it.groupValues[1] }.toList()
        assertEquals(listOf("deviceLinkActivity"), methods)
        val ioCalls =
            Regex("appState\\.marmotIo\\s*\\{([^}]*)\\}")
                .findAll(binding)
                .map { it.groupValues[1].trim() }
                .toList()
        assertEquals(listOf("deviceLinkActivity(accountRef)"), ioCalls)
    }

    /** Activity invalidations are selected before delivery to the composition dispatcher. */
    @Test
    fun activityEventsUseTheOffMainFilter() {
        val binding = source("ui/devices/DeviceLinkActivityBinding.kt").functionBody("rememberDeviceLinkActivity")
        assertTrue("matches = { isActivityChange(it, controller.accountRef) }" in binding)
        val follow = source("ui/devices/DeviceLinkBinding.kt").functionBody("followEventsWhileStarted")
        assertTrue("nextMatchingEvent(matches = matches)" in follow)
        assertTrue("Dispatchers.IO" in source("state/EventStreamFilter.kt"))
    }

    /** Loads production source without relying on the test process's working directory. */
    private fun source(path: String) = appModuleSource("src/main/java/dev/ipf/whitenoise/android/$path")
}
