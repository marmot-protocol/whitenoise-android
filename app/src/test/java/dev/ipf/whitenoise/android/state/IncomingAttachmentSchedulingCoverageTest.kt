package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentCategoryFfi
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.mainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Invariant gate for #3308: every supported attachment type enters the receipt scheduling path under its own
 * policy row, and durable automatic work re-checks that policy when it runs. The behavior is owned by
 * `IncomingAttachmentAutoDownloadTest`, `DurableAutomaticAttachmentAdmissionTest`,
 * `AttachmentDownloadWorkerTransferTest` and `AutomaticAttachmentNetworkWaitsTest`. The source checks below cover
 * what those cannot reach without a timed race or a fault seam: off-path scheduling, lock scope and failure
 * containment.
 */
class IncomingAttachmentSchedulingCoverageTest {
    /** Every MDK attachment category reaches exactly one policy row, and every row is reachable. */
    @Test
    fun everyCategoryReachesItsOwnPolicyRow() {
        val rows = AttachmentCategoryFfi.entries.mapNotNull { it.autoDownloadType() }
        assertEquals("a policy row has no category feeding it", MediaAutoDownloadType.entries.toSet(), rows.toSet())
        assertEquals("two categories share a policy row", rows.size, rows.toSet().size)
        assertEquals(1, AttachmentCategoryFfi.entries.count { it.autoDownloadType() == null })
    }

    /** Scheduling starts beside the first post, before mute and post eligibility, and off the posting path. */
    @Test
    fun receiptSchedulingRunsBeforeNotificationEligibility() {
        val source = notificationContent()
        val body = source.functionBody("processNotificationUpdate")
        val schedule = body.indexOf("scheduleIncomingAttachmentDownloadMaintenance(update)")
        assertTrue("receipt processing must schedule incoming attachments", schedule >= 0)
        val receiptEligibility = source("state/NotificationUpdateReadScope.kt").functionBody("readReceiptEligibility")
        assertTrue(
            "receipt eligibility must read the engine mute",
            "engineNotificationMuted(update)" in receiptEligibility,
        )
        val muteResolution = body.indexOf("readReceiptEligibility(update)")
        val postEligibility = body.indexOf("shouldPostNotification(update")
        assertTrue("scheduling must not wait for mute resolution", schedule < muteResolution)
        assertTrue("scheduling must not wait for post eligibility", schedule < postEligibility)
        val maintenance = source.functionBody("scheduleIncomingAttachmentDownloadMaintenance")
        assertTrue(
            "receipt lookup must use the notification scope and dispatcher",
            "receiptDownloads.scheduleLookup(notificationScope, notificationDispatcher)" in maintenance,
        )
        val lookup = source("state/ReceiptAttachmentDownloads.kt").functionBody("scheduleLookup")
        assertTrue(
            "dispatch must wait for registration",
            "owner.launch(dispatcher, start = CoroutineStart.LAZY)" in lookup,
        )
        val register = lookup.indexOf("lookups.add(job)")
        assertTrue("register before starting the lookup", register >= 0 && register < lookup.indexOf("job.start()"))
    }

    /** A permission refresh widens waiting work even before the native runtime exists. */
    @Test
    fun waitingWorkWidensBeforeTheRuntimeExists() {
        val refresh = source("state/AppAttachmentPermissionRefresh.kt").functionBody("refreshPermissions")
        val sweep = refresh.indexOf("widenWaitingAutomaticDownloads(accountRefs)")
        assertTrue("a permission refresh must widen waiting work", sweep >= 0)
        val runtimeGuard = refresh.indexOf("return runtime?.let")
        assertTrue("native permission application must require a runtime", runtimeGuard >= 0)
        assertTrue("the sweep must not wait for the native runtime", sweep < runtimeGuard)
    }

    /** Reads AppState's notification content pipeline from either working directory. */
    private fun notificationContent(): String = source("state/AppStateNotificationContent.kt")

    private fun source(path: String): String = mainSource(path)

    /**
     * A narrowing records its wait before it updates WorkManager, and a sweep reads the registry under the same
     * constraint lock, so neither a settings sweep nor a process death between the two writes can leave a narrowed
     * spec without its record.
     */
    @Test
    fun narrowingAndSweepDiscoveryShareOneLock() {
        val waits = source("state/AutomaticAttachmentNetworkWaits.kt")
        val narrow = waits.functionBody("narrow")
        assertTrue("the narrowing holds the constraint lock", "synchronized(constraintLock)" in narrow)
        val narrowed = narrow.substringAfter("} else {")
        val recorded = narrowed.indexOf("record(request, type, target)")
        assertTrue("the wait is recorded before the update", recorded in 0 until narrowed.indexOf("update()"))
        val sweep = waits.functionBody("widenAll")
        val lock = sweep.indexOf("synchronized(constraintLock)")
        assertTrue("the sweep reads the registry under the lock", lock in 0 until sweep.indexOf("records.readAll()"))
    }

    /** A narrowing records its wait before updating WorkManager under the sweep's lock. */
    @Test
    fun theReceiptLoopRetriesAndContainsItsFailures() {
        val loop = notificationContent().functionBody("runMutedChatReceiptLoop")
        val declaration =
            notificationContent()
                .substringAfter("fun WhiteNoiseAppState.runMutedChatReceiptLoop(")
                .substringBefore("{\n")
        assertTrue("children are supervised", ") = supervisorScope" in declaration)
        assertFalse("a failing open never ends the loop", "return@" in loop)
        assertTrue(
            "one receipt's failure is contained",
            "runCatchingCancellable { scheduleRuntimeEventReceipt(received) }" in loop,
        )
        val listener = notificationContent().functionBody("runNotificationListenerLoop")
        assertTrue(
            "the loop itself is contained under the listener",
            "runCatchingCancellable { runMutedChatReceiptLoop(" in listener,
        )
    }
}
