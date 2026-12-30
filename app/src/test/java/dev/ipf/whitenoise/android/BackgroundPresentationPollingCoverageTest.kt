package dev.ipf.whitenoise.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Keeps the production presentation entry points tied to the lifecycle that owns their polling. */
class BackgroundPresentationPollingCoverageTest {
    /** Both remote-signer surfaces release their subscription when stopped, so the session watcher can sleep. */
    @Test
    fun remoteSignerStatusCollectorsFollowTheScreenLifecycle() {
        val selectorSource = source("ui/account/AccountSelectorSheet.kt")
        val selector = selectorSource.functionBody("AccountSelectorSheet")
        val selectorState = selectorSource.functionBody("rememberAccountSelectorState")
        val settings =
            source("ui/settings/RemoteSignerAccountSection.kt").functionBody("rememberRemoteSignerAccountActions")
        val subscription = "appState.remoteSigners.statuses.collectAsStateWithLifecycle()"
        assertTrue("account selector owns the signer status subscription", "rememberAccountSelectorState(" in selector)
        assertTrue(
            "account selector must release its signer status subscription on STOP",
            subscription in selectorState,
        )
        assertTrue("account settings must release its signer status subscription on STOP", subscription in settings)
    }

    /** The profile badge and sheet subscribe to the same store flow through a STARTED collector. */
    @Test
    fun notificationProfilePresentationUsesTheSharedLifecycleSubscription() {
        val profile = source("ui/settings/NotificationProfileText.kt").functionBody("rememberActiveNotificationProfile")
        assertTrue("store.activeForDisplay.collectAsStateWithLifecycle(initialValue = initial)" in profile)
    }

    /** Each screen-owned timer is inside STARTED collection so a retained composition cannot keep it alive. */
    @Test
    fun openPollAndDiagnosticsTimersAreInsideTheirStartedScope() {
        val diagnostics = source("ui/settings/DiagnosticsState.kt").functionBody("rememberDiagnosticsPerformanceStatus")
        val poll = source("ui/conversation/PollVotesHost.kt").functionBody("PollVotesHost")
        diagnostics.assertStartedWork("delay(PERFORMANCE_STATUS_REFRESH_MILLIS)")
        poll.assertStartedWork("controller.awaitWatchedPollExpiry(")
    }

    /** A retained Group Info composition must stop pending-change polling when its lifecycle stops. */
    @Test
    fun pendingCommitWatchRunsOnlyWhileGroupInfoIsStarted() {
        val notice = source("ui/group/GroupPendingCommitNotice.kt").functionBody("GroupPendingCommitNoticeHost")
        notice.assertStartedWork("watch.follow()")
    }

    /** Background-retained sheets, previews, seek bars, and forward timers suspend while the host is stopped. */
    @Test
    fun retainedSheetsAndMediaTimersAreInsideTheirStartedScope() {
        val agentSessions =
            source("ui/conversation/agent/ConversationAgentSessions.kt").functionBody("rememberAgentSessionsOwner")
        val activeSessions =
            source("ui/conversation/agent/AgentActivityHistory.kt").functionBody("activeAgentSessions")
        val giphy = source("ui/conversation/media/GiphySearchSheet.kt").functionBody("GiphyPreviewImage")
        val pollWatch = source("ui/conversation/PollVotesSheet.kt").functionBody("PollProjectionWatch")
        val videoSeek = source("ui/conversation/media/VideoViewerControls.kt").functionBody("VideoSeekSlider")
        val forwardClock =
            source("ui/conversation/ForwardEligibilityClock.kt").functionBody("rememberForwardEligibilityNowSeconds")
        // The chat's agent reads, with their runtime stream and retry timers, run only in the holder's STARTED block.
        agentSessions.assertStartedWork("holder.follow()")
        val follow = source("ui/conversation/agent/ConversationAgentSessions.kt").functionBody("follow")
        assertTrue("follow must own the session stream", "observeAgentSessionChanges(" in follow)
        assertTrue("follow must own the read loop", "agentSelectorReadLoop(" in follow)
        assertFalse(
            "activeAgentSessions must read through the chat's holder",
            "observeAgentSessionChanges(" in activeSessions || "repeatOnLifecycle" in activeSessions,
        )
        giphy.assertStartedWork("delay(preview.frames[index].durationMs)")
        pollWatch.assertStartedWork("observePollProjection(")
        videoSeek.assertStartedWork("delay(VIDEO_PROGRESS_POLL_MILLIS)")
        forwardClock.assertStartedWork("forwardEligibilityRefreshDelayMillis(")
    }

    /** The Agent activity sheet's page and request streams close while the screen is stopped. */
    @Test
    fun agentActivityStreamsRunOnlyWhileStarted() {
        val historySource = source("ui/conversation/agent/AgentActivityHistory.kt")
        historySource.functionBody("collectWhileStarted").assertStartedWork("collect(open)")
        assertTrue(
            "the sheet's collector must follow the screen lifecycle",
            "collectWhileStarted(lifecycle, open)" in historySource.functionBody("CollectWhileStarted"),
        )
        val pageOwners =
            mapOf(
                "AgentActivityHistory" to historySource.functionBody("AgentActivityHistory"),
                "rememberAgentOverviews" to
                    source("ui/conversation/agent/AgentOverviewLoader.kt").functionBody("rememberAgentOverviews"),
            )
        pageOwners.forEach { (name, body) ->
            assertTrue("$name must collect its page only while started", "history.CollectWhileStarted {" in body)
            assertFalse("$name must not collect its page outside STARTED", "history.collect {" in body)
        }
        source("ui/conversation/agent/AgentAnswerAttribution.kt")
            .functionBody("rememberAgentAnswerAttribution")
            .assertStartedWork("names.follow(")
    }

    /** Requires a single timer call inside the matching STARTED block and catches a second call outside it. */
    private fun String.assertStartedWork(
        work: String,
        occurrence: Int = 0,
    ) {
        val marker = "lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {"
        var searchFrom = 0
        var start = -1
        repeat(occurrence + 1) {
            start = indexOf(marker, searchFrom)
            require(start >= 0) { "Missing STARTED lifecycle block #$occurrence" }
            searchFrom = start + marker.length
        }
        val block = kotlinBlockFrom(start + marker.lastIndex, "STARTED lifecycle block")
        assertTrue("$work must be owned by STARTED", work in block)
        assertEquals("$work must occur only once", indexOf(work), lastIndexOf(work))
    }

    /** Looks up the actual Android production entry point. */
    private fun source(path: String): String = appModuleSource("src/main/java/dev/ipf/whitenoise/android/$path")
}
