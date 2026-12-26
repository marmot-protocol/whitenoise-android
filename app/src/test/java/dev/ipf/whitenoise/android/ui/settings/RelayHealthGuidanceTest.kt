package dev.ipf.whitenoise.android.ui.settings

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.RelayHealthFaultFfi
import dev.ipf.marmotkit.RelayHealthStateFfi
import dev.ipf.marmotkit.RelayRoleFfi
import dev.ipf.marmotkit.RelayWarningKindFfi
import dev.ipf.marmotkit.RelayWarningSeverityFfi
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * How Relays presents MDK's relay guidance: which warnings leave invitation delivery, dismissals, the flag on a relay
 * that keeps failing its checks, and a relay page's recent check results.
 */
class RelayHealthGuidanceTest {
    /** Total count and Where I post warnings lead Account relays; every inbox warning stays with delivery. */
    @Test fun onlyAccountWideWarningsLeaveInvitationDelivery() {
        val accountWide =
            RelayWarningKindFfi.entries.filter { warning(it).isAccountWide }.toSet()
        assertEquals(
            setOf(
                RelayWarningKindFfi.TOO_MANY_RELAYS,
                RelayWarningKindFfi.NIP65_RELAY_UNREACHABLE,
                RelayWarningKindFfi.NIP65_RELAYS_NOT_ALLOWED,
            ),
            accountWide,
        )
    }

    /** A warning MDK reports as dismissed neither shows nor titles the hub, while an active one still does. */
    @Test fun dismissedWarningsStayHidden() {
        val dismissed = warning().copy(dismissed = true, dismissedUntilUnix = 1uL)
        val notice = warning(RelayWarningKindFfi.TOO_MANY_RELAYS, RelayWarningSeverityFfi.NOTICE)
        val health = health(warnings = listOf(dismissed, notice))
        assertEquals(listOf(notice), health.activeWarnings)
        assertNull(health.inboxWarningTitleRes())
        assertEquals(R.string.relay_health_failing_title, health(warnings = listOf(warning())).inboxWarningTitleRes())
    }

    /** Tiered warning kinds use distinct titles for WARNING vs NOTICE so consecutive cards never share a heading. */
    @Test fun tieredWarningKindsUseDistinctTitlesBySeverity() {
        val sizeWarning =
            warning(RelayWarningKindFfi.RELAY_EVENT_LIMIT_TOO_SMALL, RelayWarningSeverityFfi.WARNING).warningCopy()
        val sizeNotice =
            warning(RelayWarningKindFfi.RELAY_EVENT_LIMIT_TOO_SMALL, RelayWarningSeverityFfi.NOTICE).warningCopy()
        assertTrue(sizeWarning.titleRes != sizeNotice.titleRes)

        val powWarning =
            warning(RelayWarningKindFfi.RELAY_REQUIRES_HIGH_POW, RelayWarningSeverityFfi.WARNING).warningCopy()
        val powNotice =
            warning(RelayWarningKindFfi.RELAY_REQUIRES_HIGH_POW, RelayWarningSeverityFfi.NOTICE).warningCopy()
        assertTrue(powWarning.titleRes != powNotice.titleRes)
    }

    /** Only MDK's unreachability warnings flag a row: inbox ones as failed inbox checks, posting ones as no answer. */
    @Test fun persistentFailuresFlagTheirRowsInTheirScope() {
        val inbox = warning(RelayWarningKindFfi.INBOX_RELAY_UNREACHABLE, relays = listOf(INBOX))
        val posting = warning(RelayWarningKindFfi.NIP65_RELAY_UNREACHABLE, relays = listOf(POSTING))
        val failing = warning(RelayWarningKindFfi.INBOX_RELAY_FAILING, relays = listOf(OTHER))
        val health = health(warnings = listOf(inbox, posting, failing))
        assertEquals(R.string.relay_check_flag_inbox, health.persistentFailureFlagRes(INBOX))
        assertEquals(R.string.relay_check_flag_inbox, health.persistentFailureFlagRes("WSS://Inbox.Example.com/"))
        assertEquals(R.string.relay_check_flag_reachability, health.persistentFailureFlagRes(POSTING))
        assertNull(health.persistentFailureFlagRes(OTHER))
        assertNull(health(warnings = listOf(inbox.copy(dismissed = true))).persistentFailureFlagRes(INBOX))
    }

    /** A posting relay MDK has not checked says so in reachability terms. */
    @Test fun uncheckedPostingRelayIsNotCheckedYet() {
        assertEquals(listOf(text(R.string.relay_health_not_checked)), postingRow().checkHistoryLines())
    }

    /** A posting relay's result, reason, time, last reachable time and failed run all use reachability terms. */
    @Test fun postingRelayShowsItsReachabilityHistory() {
        val row =
            postingRow(state = RelayHealthStateFfi.FAILING, fault = RelayHealthFaultFfi.RESTRICTED)
                .copy(lastHealthyUnix = 100uL, unhealthySinceUnix = 200uL, consecutiveFailures = 3u)
        assertEquals(
            listOf(
                text(R.string.relay_check_refused),
                text(R.string.relay_health_fault_restricted),
                text(R.string.relay_health_checked_at, CHECKED_AT),
                text(R.string.relay_check_last_reachable, 100uL),
                RelayCheckLine.Streak(3, 200uL),
            ),
            row.checkHistoryLines(),
        )
        assertEquals(
            listOf(text(R.string.relay_check_reachable), text(R.string.relay_health_checked_at, CHECKED_AT)),
            postingRow(state = RelayHealthStateFfi.HEALTHY).copy(lastHealthyUnix = CHECKED_AT).checkHistoryLines(),
        )
        assertEquals(
            text(R.string.relay_check_reachability_unverified),
            postingRow(state = RelayHealthStateFfi.SUSPECTED).checkHistoryLines().first(),
        )
    }

    /** While a check runs, a posting relay's earlier results are marked as previous below Checking. */
    @Test fun runningCheckMarksEarlierResults() {
        val lines = postingRow(state = RelayHealthStateFfi.HEALTHY).copy(checking = true).checkHistoryLines()
        assertEquals(text(R.string.relay_health_checking), lines.first())
        assertTrue(lines.drop(1).all { it.previous })
    }

    /** An inbox relay adds only what delivery does not show: its last verified time and failed run. */
    @Test fun inboxRelayAddsItsLastVerifiedTimeAndFailedRun() {
        val failing =
            healthRow(url = INBOX, state = RelayHealthStateFfi.SUSPECTED, checkedAtUnix = CHECKED_AT)
                .copy(lastHealthyUnix = 100uL, unhealthySinceUnix = 200uL, consecutiveFailures = 2u)
        assertEquals(
            listOf(text(R.string.relay_check_last_verified, 100uL), RelayCheckLine.Streak(2, 200uL)),
            failing.checkHistoryLines(),
        )
        val healthy = healthRow(url = INBOX, state = RelayHealthStateFfi.HEALTHY, checkedAtUnix = CHECKED_AT)
        assertEquals(emptyList<RelayCheckLine>(), healthy.copy(lastHealthyUnix = CHECKED_AT).checkHistoryLines())
        assertEquals(emptyList<RelayCheckLine>(), healthRow(url = INBOX).checkHistoryLines())
    }

    /** A relay this device refuses is never checked, so its page shows no check results. */
    @Test fun refusedRelayHasNoCheckResults() {
        val refused = postingRow(state = RelayHealthStateFfi.NOT_ALLOWED, fault = RelayHealthFaultFfi.UNSAFE)
        assertEquals(emptyList<RelayCheckLine>(), refused.copy(consecutiveFailures = 2u).checkHistoryLines())
    }

    /** Dismissing shows MDK's answer, and the dismissal MDK receives names the warning's kind and fingerprint. */
    @Test fun dismissShowsMdksAnswer() =
        runTest {
            val target = warning(relays = listOf(INBOX))
            val answer = health(warnings = listOf(target.copy(dismissed = true)))
            var dismissed: Pair<RelayWarningKindFfi, String>? = null
            val state =
                AccountRelayHealthState(
                    account = "a",
                    read = { health(warnings = listOf(target)) },
                    inboxCheck = { error("no check") },
                    dismissWarning = {
                        dismissed = it.kind to it.affectedRelaysFingerprint
                        answer
                    },
                )
            state.refresh()
            state.dismiss(target)
            assertSame(answer, state.health)
            assertEquals(target.kind to target.affectedRelaysFingerprint, dismissed)
        }

    /** A refused or stale dismissal re-reads, so the screen shows the warnings MDK reports now. */
    @Test fun refusedDismissalReReads() =
        runTest {
            val current = health(warnings = listOf(warning(relays = listOf(OTHER))))
            var reads = 0
            val state =
                AccountRelayHealthState(
                    account = "a",
                    read = {
                        reads++
                        current
                    },
                    inboxCheck = { error("no check") },
                    dismissWarning = { throw MarmotKitException.StaleRelayRepairProposal() },
                )
            state.dismiss(warning(relays = listOf(INBOX)))
            assertEquals(1, reads)
            assertSame(current, state.health)
            assertFalse(state.checkFailed)
        }

    /** Overlapping dismissals publish in the order they ran, so a slow earlier answer cannot replace a newer one. */
    @Test fun overlappingDismissalsKeepTheNewestAnswer() =
        runTest {
            val slow = CompletableDeferred<Unit>()
            val older = health(warnings = listOf(warning(relays = listOf(INBOX))))
            val newer = health(warnings = listOf(warning(relays = listOf(OTHER))))
            val state =
                AccountRelayHealthState(
                    account = "a",
                    read = { health() },
                    inboxCheck = { error("no check") },
                    dismissWarning = {
                        if (it.relays == listOf(INBOX)) {
                            slow.await()
                            older
                        } else {
                            newer
                        }
                    },
                )
            val first = launch { state.dismiss(warning(relays = listOf(INBOX))) }
            runCurrent()
            val second = launch { state.dismiss(warning(relays = listOf(OTHER))) }
            runCurrent()
            slow.complete(Unit)
            joinAll(first, second)
            assertSame(newer, state.health)
        }

    /** Show dismissed warnings shows the health MDK answers after clearing its dismissals. */
    @Test fun restoreShowsMdksAnswer() =
        runTest {
            val restored = health(warnings = listOf(warning()))
            val state =
                AccountRelayHealthState(
                    account = "a",
                    read = { health() },
                    inboxCheck = { error("no check") },
                    restoreWarnings = { restored },
                )
            state.restoreDismissed()
            assertSame(restored, state.health)
        }

    /** A posting-only row of [state] checked at [CHECKED_AT] unless unchecked. */
    private fun postingRow(
        state: RelayHealthStateFfi = RelayHealthStateFfi.UNCHECKED,
        fault: RelayHealthFaultFfi? = null,
    ) = healthRow(
        url = POSTING,
        state = state,
        fault = fault,
        checkedAtUnix = CHECKED_AT.takeIf { state != RelayHealthStateFfi.UNCHECKED },
        roles = listOf(RelayRoleFfi.WRITE),
    )

    /** A text line for [res], at [at] when set. */
    private fun text(
        res: Int,
        at: ULong? = null,
    ) = RelayCheckLine.Text(res, at)

    private companion object {
        const val INBOX = "wss://inbox.example.com"
        const val POSTING = "wss://posting.example.com"
        const val OTHER = "wss://other.example.com"
        const val CHECKED_AT = 1_764_500_000uL
    }
}
