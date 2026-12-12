package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupHydrationQuarantineReasonFfi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class QuarantinedGroupsControllerTest {
    @Test fun sortedLoadAndConfirmedEmptyAreDifferentFromUnavailable() =
        withController(Access(rows = listOf(row("b"), row("a")))) { access, c ->
            assertEquals(
                listOf("a", "b"),
                c.state.value.rows
                    .map { it.groupId },
            )
            assertTrue(c.state.value.loaded)
            access.rows = emptyList()
            c.refresh()
            assertTrue(c.state.value.loaded)
            assertTrue(
                c.state.value.rows
                    .isEmpty(),
            )
            val unavailable = QuarantinedGroupsController(null, this)
            unavailable.refresh()
            assertFalse(unavailable.state.value.available)
            assertFalse(unavailable.state.value.loaded)
            unavailable.close()
        }

    @Test fun loadFailureDoesNotBecomeConfirmedEmpty() =
        withController(Access(loadFailure = true)) { _, c ->
            assertTrue(c.state.value.loadFailed)
            assertFalse(c.state.value.loaded)
            assertFalse(c.state.value.busy)
        }

    @Test fun unexpectedNativeReadCancellationShowsLoadFailure() =
        withController(Access(loadCancelled = true)) { _, c ->
            assertTrue(c.state.value.available)
            assertTrue(c.state.value.loadFailed)
            assertFalse(c.state.value.loaded)
            assertFalse(c.state.value.busy)
        }

    @Test fun unexpectedNativeRetryCancellationShowsFailureAndReloads() =
        withController(Access(rows = listOf(row("a")), retryCancelled = true)) { access, c ->
            c.recover("a")
            assertEquals(QuarantineRecoveryOutcome.Failed, c.state.value.outcome)
            assertEquals(listOf(row("a")), c.state.value.rows)
            assertEquals(2, access.loads)
            assertFalse(c.state.value.busy)
        }

    @Test fun recoveredOutcomeSurvivesFailedReload() =
        withController(Access(rows = listOf(row("a")))) { access, c ->
            access.loadFailure = true
            c.recover("a")
            assertEquals(listOf("a"), access.retries)
            assertEquals(QuarantineRecoveryOutcome.Recovered, c.state.value.outcome)
            assertTrue(
                c.state.value.rows
                    .isEmpty(),
            )
            assertTrue(c.state.value.loadFailed)
        }

    @Test fun falseRecoveryKeepsRowAndReloadsNativeState() =
        withController(Access(rows = listOf(row("a")), recovered = false)) { access, c ->
            c.recover("a")
            assertEquals(QuarantineRecoveryOutcome.StillQuarantined, c.state.value.outcome)
            assertEquals(2, access.loads)
            assertEquals(listOf(row("a")), c.state.value.rows)
        }

    @Test fun retryFailureIsSanitizedAndStillReloads() =
        withController(Access(rows = listOf(row("a")), retryFailure = true)) { access, c ->
            c.recover("a")
            assertEquals(QuarantineRecoveryOutcome.Failed, c.state.value.outcome)
            assertEquals(2, access.loads)
            assertFalse(c.state.value.busy)
        }

    @Test fun pendingRetryRejectsDuplicatesAndCoalescesRefreshes() =
        withController(Access(rows = listOf(row("a")))) { access, c ->
            access.retryGate = CompletableDeferred()
            c.recover("a")
            c.recover("a")
            repeat(20) { c.refresh() }
            assertEquals(listOf("a"), access.retries)
            assertEquals(1, access.loads)
            access.retryGate!!.complete(Unit)
            runCurrent()
            assertEquals(2, access.loads)
            assertEquals(QuarantineRecoveryOutcome.Recovered, c.state.value.outcome)
        }

    @Test fun replacementAndDisposalCannotPublishLateLoad() =
        withController(Access(rows = listOf(row("private")), loadGate = CompletableDeferred())) { access, c ->
            access.current = false
            access.loadGate!!.complete(Unit)
            runCurrent()
            assertFalse(c.state.value.loaded)
            assertFalse(c.state.value.available)
            assertFalse(c.state.value.busy)
            assertTrue(
                c.state.value.rows
                    .isEmpty(),
            )
            c.close()
            c.refresh()
            c.recover("private")
            assertEquals(1, access.loads)
            assertTrue(access.retries.isEmpty())
        }

    @Test fun lostOwnerEndsRetryProgressWithoutPublishingItsOutcome() =
        withController(Access(rows = listOf(row("private")))) { access, c ->
            access.retryGate = CompletableDeferred()
            c.recover("private")
            assertTrue(c.state.value.busy)
            access.current = false
            access.retryGate!!.complete(Unit)
            runCurrent()
            assertFalse(c.state.value.available)
            assertFalse(c.state.value.busy)
            assertTrue(
                c.state.value.rows
                    .isEmpty(),
            )
            assertEquals(null, c.state.value.outcome)
            assertEquals(1, access.loads)
        }

    @Test fun repeatedRefreshDuringLoadAddsOnlyOneRead() =
        withController(Access(loadGate = CompletableDeferred())) { access, c ->
            repeat(20) { c.refresh() }
            assertEquals(1, access.loads)
            access.loadGate!!.complete(Unit)
            runCurrent()
            assertEquals(2, access.loads)
        }

    private fun withController(
        access: Access = Access(),
        block: TestScope.(Access, QuarantinedGroupsController) -> Unit,
    ) = runTest {
        val controller = QuarantinedGroupsController(access, this).also { it.refresh() }
        try {
            block(access, controller)
        } finally {
            controller.close()
        }
    }

    private fun row(id: String) = QuarantinedGroupRow(id, AppGroupHydrationQuarantineReasonFfi.OPEN_MLS_LOAD_FAILED)

    private class Access(
        var rows: List<QuarantinedGroupRow> = emptyList(),
        var loadFailure: Boolean = false,
        var loadCancelled: Boolean = false,
        var retryFailure: Boolean = false,
        var retryCancelled: Boolean = false,
        var recovered: Boolean = true,
        var loadGate: CompletableDeferred<Unit>? = null,
    ) : QuarantinedGroupsAccess {
        var current = true
        var loads = 0
        var retryGate: CompletableDeferred<Unit>? = null
        val retries = mutableListOf<String>()

        override fun isCurrent() = current

        override suspend fun load(): List<QuarantinedGroupRow> {
            loads++
            loadGate?.await()
            if (loadCancelled) throw CancellationException("private native cancellation")
            if (loadFailure) error("private native details")
            return rows
        }

        override suspend fun retry(groupId: String): Boolean {
            retries.add(groupId)
            retryGate?.await()
            if (retryCancelled) throw CancellationException("private native cancellation")
            if (retryFailure) error("private native details")
            if (recovered) rows = rows.filterNot { it.groupId == groupId }
            return recovered
        }
    }
}
