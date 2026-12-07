package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import org.junit.Assert.assertEquals
import org.junit.Test

/** Local-ready account-switch boundary: profile seeds and the preload plan for every policy. */
class AccountSwitchLocalSnapshotOrderingTest {
    /** Profile seeds keep direct peers plus only the visible other accounts, excluding the target and overflow. */
    @Test
    fun profileSeedSetIncludesEveryVisibleOtherAccountAndExcludesOverflow() {
        val accounts =
            (1..6).map { index ->
                AccountSummaryFfi(
                    label = "account-$index",
                    accountIdHex = "id-$index",
                    localSigning = true,
                    externalSigning = false,
                    signedOut = false,
                    running = true,
                    unlinked = false,
                )
            }

        val seeds =
            accountSwitchProfileSeedIds(
                directPeerIds = listOf("peer", "ID-1"),
                accounts = accounts,
                targetAccountRef = "account-2",
            )

        assertEquals(
            listOf("peer", "ID-1", "id-3", "id-4"),
            seeds,
        )
        assertEquals(MAX_TOP_BAR_OTHER_ACCOUNTS + 1, seeds.size)
    }

    /** Every policy's row, presentation and top-bar seed decisions, including a rejected activation. */
    @Test
    fun accountSwitchPreloadPlanPinsEveryPolicyBoundary() {
        data class Case(
            val switching: Boolean,
            val wanted: Boolean,
            val policy: AccountSwitchPreloadPolicy,
            val rows: Boolean,
            val presentation: Boolean,
            val topBar: Boolean,
        )
        val rejected =
            AccountSwitchPreloadPolicy.entries.map { Case(true, false, it, false, false, false) }
        val cases =
            rejected +
                listOf(
                    // Interactive switches load SQLite rows and the top bar's own avatars (#2155), not member reads.
                    Case(true, true, AccountSwitchPreloadPolicy.INTERACTIVE_LOCAL_ROWS, true, false, true),
                    Case(false, true, AccountSwitchPreloadPolicy.INTERACTIVE_LOCAL_ROWS, false, false, false),
                    Case(false, true, AccountSwitchPreloadPolicy.FULL_LOCAL_SNAPSHOT, false, false, false),
                    Case(true, true, AccountSwitchPreloadPolicy.TARGET_CONVERSATION_FIRST, false, false, false),
                    // Startup restoration has no previous account to switch away from.
                    Case(false, true, AccountSwitchPreloadPolicy.STARTUP_RESTORATION, true, false, false),
                    Case(true, true, AccountSwitchPreloadPolicy.FULL_LOCAL_SNAPSHOT, true, true, true),
                )
        cases.forEach { case ->
            val plan = accountSwitchPreloadPlan(case.switching, case.wanted, case.policy)
            assertEquals(
                "$case",
                Triple(case.rows, case.presentation, case.topBar),
                Triple(plan.loadLocalRows, plan.includePresentationSeeds, plan.includeTopBarProfileSeeds),
            )
        }
    }
}
