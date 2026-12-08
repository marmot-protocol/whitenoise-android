package dev.ipf.whitenoise.android

import org.junit.Assert.assertTrue
import org.junit.Test

/** Keeps the production presentation entry points tied to the lifecycle that owns their polling. */
class BackgroundPresentationPollingCoverageTest {
    /** Both remote-signer surfaces release their subscription when stopped, so the session watcher can sleep. */
    @Test
    fun remoteSignerStatusCollectorsFollowTheScreenLifecycle() {
        val selector = source("ui/account/AccountSelectorSheet.kt").functionBody("AccountSelectorSheet")
        val settings =
            source("ui/settings/RemoteSignerAccountSection.kt").functionBody("rememberRemoteSignerAccountActions")
        val subscription = "appState.remoteSigners.statuses.collectAsStateWithLifecycle()"
        assertTrue("account selector must release its signer status subscription on STOP", subscription in selector)
        assertTrue("account settings must release its signer status subscription on STOP", subscription in settings)
    }

    /** The profile badge and sheet subscribe to the same store flow through a STARTED collector. */
    @Test
    fun notificationProfilePresentationUsesTheSharedLifecycleSubscription() {
        val profile = source("ui/settings/NotificationProfileText.kt").functionBody("rememberActiveNotificationProfile")
        assertTrue("store.activeForDisplay.collectAsStateWithLifecycle(" in profile)
    }

    /** Each screen-owned timer is inside STARTED collection so a retained composition cannot keep it alive. */
    @Test
    fun openPollAndDiagnosticsTimersAreInsideTheirStartedScope() {
        val diagnostics = source("ui/settings/DiagnosticsState.kt").functionBody("rememberDiagnosticsPerformanceStatus")
        val poll = source("ui/conversation/PollVotesHost.kt").functionBody("PollVotesHost")
        assertTrue("delay(PERFORMANCE_STATUS_REFRESH_MILLIS)" in diagnostics.startedBlock())
        assertTrue("controller.awaitWatchedPollExpiry(" in poll.startedBlock())
    }

    /** Fails if the STARTED block is absent, even when the timer still appears elsewhere in the function. */
    private fun String.startedBlock(): String {
        val marker = "lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {"
        val start = indexOf(marker)
        require(start >= 0) { "Missing STARTED lifecycle block" }
        return kotlinBlockFrom(start + marker.lastIndex, "STARTED lifecycle block")
    }

    /** Looks up the actual Android production entry point. */
    private fun source(path: String): String = appModuleSource("src/main/java/dev/ipf/whitenoise/android/$path")
}
