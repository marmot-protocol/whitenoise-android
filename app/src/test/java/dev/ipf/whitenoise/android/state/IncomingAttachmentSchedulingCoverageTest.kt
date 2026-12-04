package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentCategoryFfi
import dev.ipf.whitenoise.android.functionBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Invariant gate for #3308: every supported attachment type enters the receipt scheduling path under its own
 * policy row, from the notification pipeline and without a whole-group scan, and durable automatic work
 * re-checks that policy when it runs.
 */
class IncomingAttachmentSchedulingCoverageTest {
    /** The receipt scheduler applies the receiving account's per-type policy and singles out no type. */
    @Test
    fun receiptSchedulingExcludesNoAttachmentType() {
        val body =
            notificationContent().functionBody("scheduleIncomingAttachmentDownloads") +
                notificationContent().functionBody("scheduleReceivedMessageAttachments")

        listOf(
            "isImageMedia",
            "isVideoMedia",
            "isAudioMedia",
            "MediaAutoDownloadType.Image",
            "MediaAutoDownloadType.Video",
            "MediaAutoDownloadType.Audio",
            "MediaAutoDownloadType.Document",
        ).forEach { singled ->
            assertFalse("receipt scheduling must not single out one type ($singled)", singled in body)
        }
        assertTrue(
            "receipt scheduling must use the receiving account's live per-type policy",
            "automaticAttachmentPolicy(accountRef)" in body,
        )
        assertTrue(
            "receipt scheduling must read only the received message's slots",
            "receivedMessageAttachments(accountRef, groupIdHex, messageIdHex" in body,
        )
        assertTrue("receipt scheduling must queue durable work", "enqueueAttachmentDownload(" in body)
        assertTrue(
            "queued work must wait for a network its type's policy could allow",
            "networkType = policy.networkType(it.type)" in body,
        )
        assertFalse("receipt scheduling must not scan the whole group's media", "listMedia(" in body)
        assertFalse(
            "the planner must classify by MDK's category, not re-derive and drop types by MIME",
            "MediaReferenceSupport" in scheduling().functionBody("incomingAttachments"),
        )
    }

    /** Every MDK attachment category reaches exactly one policy row, and every row is reachable. */
    @Test
    fun everyCategoryReachesItsOwnPolicyRow() {
        val rows = AttachmentCategoryFfi.entries.mapNotNull { it.autoDownloadType() }

        assertEquals("a policy row has no category feeding it", MediaAutoDownloadType.entries.toSet(), rows.toSet())
        assertEquals("two categories share a policy row", rows.size, rows.toSet().size)
        assertEquals(1, AttachmentCategoryFfi.entries.count { it.autoDownloadType() == null })
    }

    /** Scheduling starts beside the first post and before mute, so muted chats still follow media policy. */
    @Test
    fun receiptSchedulingRunsBeforeNotificationEligibility() {
        val source = notificationContent()
        val body = source.functionBody("processNotificationUpdate")
        val schedule = body.indexOf("scheduleIncomingAttachmentDownloadMaintenance(update)")

        assertTrue("receipt processing must schedule incoming attachments", schedule >= 0)
        val muteResolution = body.indexOf("engineNotificationMuted(update")
        val postEligibility = body.indexOf("shouldPostNotification(update")
        assertTrue("scheduling must not wait for mute resolution", schedule < muteResolution)
        assertTrue("scheduling must not wait for post eligibility", schedule < postEligibility)
        assertTrue(
            "scheduling must run off the posting path",
            "notificationScope.launch" in source.functionBody("scheduleIncomingAttachmentDownloadMaintenance"),
        )
    }

    /**
     * Durable automatic work re-checks the live policy and waits for the native approval before asking MDK, and
     * a lasting pause frees its download slot and goes back through admission.
     */
    @Test
    fun durableAutomaticWorkRechecksLivePolicy() {
        val source = appState()

        assertTrue(
            "durable automatic work must go through admission",
            "downloads.downloadAutomaticAttachment(" in source.functionBody("downloadAttachmentForDurableWork"),
        )
        val downloads = source("state/AppAttachmentDownloads.kt")
        val attempts = downloads.functionBody("downloadAutomaticAttachment")
        assertTrue(
            "every automatic attempt must be admitted against the live policy",
            "awaitAutomaticAttachmentAdmission(" in attempts,
        )
        assertTrue(
            "a lasting pause must end in re-admission, not hold a download slot",
            "NativeAttachmentPausedException" in attempts,
        )
        val admission = downloads.functionBody("awaitAutomaticAttachmentAdmission")
        assertTrue(
            "admission must use the live per-type policy",
            "host.automaticAttachmentPolicy(accountRef)" in admission,
        )
        assertTrue(
            "the AppState host must forward admission to the live policy reader",
            "this@WhiteNoiseAppState.automaticAttachmentPolicy(accountRef)" in source,
        )
        assertTrue(
            "admission must wait for a native approval that allows this type",
            "host.nativeAttachmentPermissions.awaitApplied(accountRef) { it.allows(type) }" in admission,
        )
        assertTrue(
            "durable observation must bound a pause",
            "NATIVE_AUTOMATIC_PAUSE_GRACE_MILLIS.takeIf" in source("state/NativeAttachmentTransfers.kt"),
        )
    }

    /**
     * Network-deferred automatic work never expires without downloading: a network hold narrows the queued spec
     * and retries with no run limit, and a pending native approval waits without spending the failure retry.
     */
    @Test
    fun networkDeferredWorkWaitsWithoutExpiring() {
        val worker = source("state/AttachmentDownloadWorker.kt")
        assertTrue(
            "a network hold must narrow the queued spec to the network its policy allows",
            "narrowAutomaticNetwork(request, deferred.type, deferred.networkType)" in worker,
        )
        assertTrue(
            "a pending native approval must wait rather than spend the failure retry",
            "catch (_: AttachmentPermissionPendingException)" in worker,
        )
        assertFalse(
            "a network hold must not expire after a run count",
            "runAttemptCount" in source("state/AutomaticAttachmentPolicy.kt"),
        )
    }

    /**
     * Waiting narrowed work widens when the policy does: every permission refresh sweeps it, even before the native
     * runtime exists, and a duplicate receipt widens the spec it keeps.
     */
    @Test
    fun waitingWorkWidensWithThePolicy() {
        val refresh = source("state/AppAttachmentPermissionRefresh.kt").functionBody("refreshPermissions")
        val sweep = refresh.indexOf("widenWaitingAutomaticDownloads(accountRefs)")
        assertTrue("a permission refresh must widen waiting work", sweep >= 0)
        val runtimeGuard = refresh.indexOf("return runtime?.let")
        assertTrue("native permission application must require a runtime", runtimeGuard >= 0)
        assertTrue("the sweep must not wait for the native runtime", sweep < runtimeGuard)
        assertTrue(
            "a duplicate receipt must widen the spec it keeps",
            "waits.settleReceipt(manager, request, type, networkType)" in source("state/AttachmentDownloadWorker.kt"),
        )
    }

    /** Reads AppState from either the module or the repository working directory. */
    private fun appState(): String = source("state/AppState.kt")

    /** Reads AppState's notification content pipeline from either working directory. */
    private fun notificationContent(): String = source("state/AppStateNotificationContent.kt")

    /** Reads the receipt planner from either the module or the repository working directory. */
    private fun scheduling(): String = source("state/IncomingAttachmentScheduling.kt")

    /** Reads one production source file under the app package. */
    private fun source(path: String): String =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/$path"),
            File("app/src/main/java/dev/ipf/whitenoise/android/$path"),
        ).firstOrNull(File::exists)?.readText() ?: error("Missing $path")

    /**
     * A narrowing records its wait before it updates WorkManager, and a sweep reads the registry under the same
     * constraint lock, so a settings sweep can never find the registry empty while a narrowing is in flight.
     */
    @Test
    fun narrowingAndSweepDiscoveryShareOneLock() {
        val waits = source("state/AutomaticAttachmentNetworkWaits.kt")
        val narrow = waits.functionBody("narrow")
        assertTrue("the narrowing holds the constraint lock", "synchronized(constraintLock)" in narrow)
        // A narrowed target is recorded before the spec changes; any network drops the record only after it.
        val narrowed = narrow.substringAfter("} else {")
        val recorded = narrowed.indexOf("record(request, type, target)")
        assertTrue("the wait is recorded before the update", recorded in 0 until narrowed.indexOf("update()"))
        val widened = narrow.substringAfter("if (target == NetworkType.CONNECTED) {").substringBefore("} else {")
        val forgets = widened.indexOf("forget(")
        assertTrue("any network forgets only after the update", widened.indexOf("update()") in 0 until forgets)
        val sweep = waits.functionBody("widenAll")
        val lock = sweep.indexOf("synchronized(constraintLock)")
        assertTrue("the sweep reads the registry under the lock", lock in 0 until sweep.indexOf("records.readAll()"))
    }

    /**
     * The receipt loop is the only receipt source for muted chats and notifications-off accounts, so it keeps
     * retrying a failed open for as long as the listener runs, and no receipt failure can cancel it or, through it,
     * the notification listener.
     */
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
