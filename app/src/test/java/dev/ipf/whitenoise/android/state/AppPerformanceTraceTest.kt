package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.diagnostics.StartupPerformanceDiagnostics
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The startup first-frame boundary [AppPerformanceTrace] publishes to the deferred unread fold. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class AppPerformanceTraceTest {
    /** A controller superseded by an account switch cannot release the new account's deferred unread fold. */
    @Test
    fun staleControllerFrameDoesNotReleaseTheDeferredUnreadFold() {
        val host = RecordingHost(activeAccountRef = "bob")
        val trace = AppPerformanceTrace(StartupPerformanceDiagnostics(nowMs = { 0L }), host)

        trace.recordAccountSwitchLocalSnapshotRendered(accountRef = "alice", rowCount = 3)
        assertEquals(0, host.firstFrameReleases)

        trace.recordAccountSwitchLocalSnapshotRendered(accountRef = "bob", rowCount = 3)
        assertEquals(1, host.firstFrameReleases)
    }

    /** Supplies the active account and counts first-frame releases. */
    private class RecordingHost(
        override val activeAccountRef: String?,
    ) : AppPerformanceTraceHost {
        override val accounts: List<AccountSummaryFfi> = emptyList()
        var firstFrameReleases = 0

        /** Counts each release of the deferred startup unread reconciliation. */
        override fun onStartupFirstLocalFrameRecorded() {
            firstFrameReleases++
        }
    }
}
