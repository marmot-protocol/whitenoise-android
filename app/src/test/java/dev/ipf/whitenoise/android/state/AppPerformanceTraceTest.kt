package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.diagnostics.StartupPerformanceDiagnostics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/** The startup first-frame boundary and account-switch stages [AppPerformanceTrace] records. */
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

    /**
     * A switch trace records only its own target's stages, finishes on that target's first local frame, and logs
     * timing and row counts without naming the account.
     */
    @Test
    fun switchTraceRecordsOnlyItsTargetsStagesWithoutNamingTheAccount() {
        ShadowLog.reset()
        val host = RecordingHost(activeAccountRef = "alice-account")
        val trace = AppPerformanceTrace(StartupPerformanceDiagnostics(nowMs = { 0L }), host)
        trace.updatePendingAccountSwitchTrace(label = "bob-account", switchingAccounts = true)
        // The outgoing account's controller is still active and draws before the switch publishes.
        trace.recordAccountSwitchLocalRowsReady(accountRef = "alice-account", rowCount = 1)
        trace.recordAccountSwitchLocalSnapshotRendered(accountRef = "alice-account", rowCount = 1)
        // The target's own stages are dropped until it is the active account.
        trace.recordAccountSwitchLocalRowsReady(accountRef = "bob-account", rowCount = 2)
        trace.recordAccountSwitchMemberDerivedLocalReady(accountRef = "bob-account", rowCount = 2)
        assertEquals(emptyList<String>(), switchLogs())
        host.activeAccountRef = "bob-account"
        trace.recordAccountSwitchLocalRowsReady(accountRef = "bob-account", rowCount = 3)
        trace.recordAccountSwitchMemberDerivedLocalReady(accountRef = "bob-account", rowCount = 3)
        trace.recordAccountSwitchLocalSnapshotRendered(accountRef = "bob-account", rowCount = 3)
        trace.recordAccountSwitchLocalSnapshotRendered(accountRef = "bob-account", rowCount = 3)
        val logs = switchLogs()
        assertEquals(
            listOf("cached-chat-rows-ready", "member-derived-local-ready", "first-local-frame"),
            logs.map { it.removePrefix("account-switch ").substringBefore(' ') },
        )
        // Only the stage, elapsed time and row count, so no account label, id or group id can appear.
        val privacySafe = Regex("""account-switch [a-z-]+ \+\d+ms rows=3""")
        logs.forEach { line -> assertTrue(line, privacySafe.matches(line)) }
    }

    /**
     * Every account-switch line this trace logged, in order; none may carry a throwable. Other app-state lines are
     * skipped because an earlier test's background work in the same JVM can log under the same tag.
     */
    private fun switchLogs(): List<String> {
        val entries = ShadowLog.getLogsForTag("DMAppState").filter { it.msg.startsWith("account-switch") }
        entries.forEach { assertEquals(it.msg, null, it.throwable) }
        return entries.map { it.msg }
    }

    /** Supplies the active account and counts first-frame releases. */
    private class RecordingHost(
        override var activeAccountRef: String?,
    ) : AppPerformanceTraceHost {
        override val accounts: List<AccountSummaryFfi> = emptyList()
        var firstFrameReleases = 0

        /** Counts each release of the deferred startup unread reconciliation. */
        override fun onStartupFirstLocalFrameRecorded() {
            firstFrameReleases++
        }
    }
}
