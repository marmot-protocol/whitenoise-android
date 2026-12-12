package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.GroupLeaveFailureFfi
import dev.ipf.marmotkit.LocalCleanupReportFfi
import dev.ipf.marmotkit.RelayFailureFfi
import dev.ipf.marmotkit.SignOutOutcomeFfi
import dev.ipf.marmotkit.WipeOutcomeFfi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WipeReportTest {
    private fun outcome(
        groupsLeft: UInt = 0u,
        groupLeaveFailures: List<GroupLeaveFailureFfi> = emptyList(),
        keyPackagesDeleted: UInt = 0u,
        keyPackageFailures: List<RelayFailureFfi> = emptyList(),
        localCompleted: Boolean = true,
        localReason: String? = null,
    ): WipeOutcomeFfi =
        WipeOutcomeFfi(
            groupsLeft = groupsLeft,
            groupLeaveFailures = groupLeaveFailures,
            keyPackagesDeleted = keyPackagesDeleted,
            keyPackageFailures = keyPackageFailures,
            localCleanup = LocalCleanupReportFfi(localCompleted, localReason),
            groupsLeftToSiblings = 0u,
            siblingsNotReached = false,
        )

    @Test
    fun mapsStagesOneToOneInEngineExecutionOrder() {
        val report = wipeReport(outcome(groupsLeft = 3u, keyPackagesDeleted = 2u))
        assertEquals(
            listOf(WipeStage.LeavingGroups, WipeStage.DeletingKeyPackages, WipeStage.WipingLocalData),
            report.stages.map { it.stage },
        )
        assertEquals(3, report.stages[0].completedCount)
        assertEquals(2, report.stages[1].completedCount)
        assertNull(report.stages[2].completedCount)
    }

    @Test
    fun cleanOutcomeHasNoIssues() {
        val report = wipeReport(outcome(groupsLeft = 1u, keyPackagesDeleted = 4u))
        assertTrue(report.clean)
        assertEquals(0, report.issueCount)
        assertTrue(report.stages.none { it.hasIssues })
    }

    @Test
    fun failedMediaCleanupAppearsInTheLocalDataStage() {
        val mediaFailure = WipeFailureItem(null, "Local media cleanup failed")
        val report = wipeReport(outcome(), mediaFailure)
        assertFalse(report.clean)
        assertEquals(listOf(mediaFailure), report.stages.single { it.stage == WipeStage.WipingLocalData }.failures)
    }

    @Test
    fun sumsIssuesAcrossAllStages() {
        val report =
            wipeReport(
                outcome(
                    groupLeaveFailures =
                        listOf(
                            GroupLeaveFailureFfi("aa".repeat(32), "relay timed out"),
                            GroupLeaveFailureFfi("bb".repeat(32), "commit rejected"),
                        ),
                    keyPackageFailures = listOf(RelayFailureFfi("cc".repeat(32), "relay unreachable")),
                    localCompleted = false,
                    localReason = "db locked",
                ),
            )
        assertFalse(report.clean)
        assertEquals(4, report.issueCount)
        assertEquals(listOf(2, 1, 1), report.stages.map { it.failures.size })
    }

    @Test
    fun failureRowsCarryShortenedSubjectAndEngineReason() {
        val report =
            wipeReport(
                outcome(
                    groupLeaveFailures = listOf(GroupLeaveFailureFfi("ab".repeat(32), "left behind")),
                    keyPackageFailures = listOf(RelayFailureFfi("cd".repeat(32), "gone")),
                ),
            )
        val groupFailure = report.stages[0].failures.single()
        assertEquals("abababababab…", groupFailure.subject)
        assertEquals("left behind", groupFailure.reason)
        val relayFailure = report.stages[1].failures.single()
        assertEquals("cdcdcdcdcdcd…", relayFailure.subject)
        assertEquals("gone", relayFailure.reason)
    }

    @Test
    fun failureReasonsAreRedactedBeforeDisplay() {
        val token = "nsec1qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqq"
        val report =
            wipeReport(
                outcome(
                    groupLeaveFailures = listOf(GroupLeaveFailureFfi("ab".repeat(32), "failed $token")),
                    keyPackageFailures = listOf(RelayFailureFfi("cd".repeat(32), "Authorization: Bearer secret-token")),
                    localCompleted = false,
                    localReason = "password=hunter2",
                ),
            )
        assertEquals(
            listOf("failed [redacted]", "Authorization: Bearer [redacted]", "password=[redacted]"),
            report.stages.map { it.failures.single().reason },
        )
    }

    @Test
    fun incompleteLocalCleanupBecomesASubjectlessFailure() {
        val report = wipeReport(outcome(localCompleted = false, localReason = "sqlcipher busy"))
        val localStage = report.stages.single { it.stage == WipeStage.WipingLocalData }
        assertTrue(localStage.hasIssues)
        val failure = localStage.failures.single()
        assertNull(failure.subject)
        assertEquals("sqlcipher busy", failure.reason)
    }

    @Test
    fun missingLocalCleanupReasonRendersEmptyNotNull() {
        val report = wipeReport(outcome(localCompleted = false, localReason = null))
        assertEquals(
            "",
            report.stages[2]
                .failures
                .single()
                .reason,
        )
    }
}

class ShortWipeSubjectTest {
    @Test
    fun shortensLongHexIdsToTwelveCharsPlusEllipsis() {
        assertEquals("0123456789ab…", shortWipeSubject("0123456789abcdef".repeat(4)))
    }

    @Test
    fun keepsShortIdsIntact() = assertEquals("abcdef", shortWipeSubject("abcdef"))
}

class SignOutCompletionTest {
    private fun signOutOutcomeFfi(
        keyPackagesDeleted: UInt = 0u,
        keyPackageFailures: List<RelayFailureFfi> = emptyList(),
        localCompleted: Boolean = true,
    ) = SignOutOutcomeFfi(keyPackagesDeleted, keyPackageFailures, LocalCleanupReportFfi(localCompleted, null))

    @Test
    fun cleanEngineOutcomeCompletes() {
        assertEquals(SignOutCompletion.Complete, signOutCompletion(signOutOutcomeFfi(keyPackagesDeleted = 3u)))
    }

    @Test
    fun engineCallFailureStillSignsOutLocallyButFlagsIncompleteRelayCleanup() {
        assertEquals(SignOutCompletion.RelayCleanupIncomplete, signOutCompletion(null))
    }

    @Test
    fun perRelayKeyPackageFailuresFlagIncompleteRelayCleanup() {
        val outcome = signOutOutcomeFfi(1u, listOf(RelayFailureFfi("ee".repeat(32), "timeout")))
        assertEquals(SignOutCompletion.RelayCleanupIncomplete, signOutCompletion(outcome))
    }

    @Test
    fun unfinishedLocalTeardownAfterConfirmedSignOutReportsSignedOut() {
        val outcome = signOutOutcomeFfi(localCompleted = false)
        assertEquals(SignOutCompletion.SignedOutLocalCleanupIncomplete, signOutCompletion(outcome))
    }
}
