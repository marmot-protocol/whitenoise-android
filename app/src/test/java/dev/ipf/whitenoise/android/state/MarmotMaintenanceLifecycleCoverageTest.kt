package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Invariant gate for MDK maintenance pause/resume pairing (#3580, #5641):
 * foreground/background/task-removal edges, runtime startup/replacement, account inventory changes,
 * and background push/notification wakes stay wired to [MarmotMaintenanceLifecycle], and all native
 * pause/resume calls stay off-main on `marmotTransferDispatcher` away from `marmotIoDispatcher`.
 */
class MarmotMaintenanceLifecycleCoverageTest {
    private val appState = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AppState.kt")
    private val bootstrapStartup =
        appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AppStateBootstrapStartup.kt")
    private val pushWakeRecovery =
        appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AppStatePushWakeRecovery.kt")
    private val lifecycle =
        appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/MarmotMaintenanceLifecycle.kt")
    private val nativeStart =
        appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/NativeStart.kt")
    private val binding =
        appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AppStateMaintenanceLifecycle.kt")

    /** Verifies `WhiteNoiseAppState` routes foreground, task-removed, runtime, and account edges to maintenance. */
    @Test
    fun appStateWiresForegroundRuntimeAndAccountEdges() {
        val suppressionBody = appState.functionBody("publishNotificationSuppression")
        assertTrue(suppressionBody.contains("maintenanceLifecycle.setAppInForeground(next.inForeground)"))
        val startBody = nativeStart.functionBody("completeNativeStart")
        assertTrue(startBody.contains("notifyMaintenanceRuntimeStarted(runtime.marmot)"))
        val clearBody = appState.functionBody("clearMarmotRuntime")
        assertTrue(clearBody.contains("maintenanceLifecycle.onRuntimeCleared(runtime.marmot)"))
        val wipeBody = appState.functionBody("applyDestructiveWipeRuntimeState")
        assertTrue(wipeBody.contains("notifyMaintenanceRuntimeGenerationChanged(state.runtimeGeneration)"))
        assertTrue(appState.contains("AccountInventory(initialAccounts) { syncMaintenanceAccounts(it) }"))
    }

    /** Verifies notification-runtime startup, push drain, network reconnect, and catch-up hold wake leases. */
    @Test
    fun backgroundWakeAndCatchUpEntryPointsHoldMaintenanceWakeLeases() {
        val reconnectBody = appState.functionBody("ensureNotificationReceiverForNetworkReconnect")
        assertTrue(reconnectBody.contains("maintenanceLifecycle.acquireWakeLease()"))
        assertTrue(reconnectBody.contains("maintenanceLifecycle.releaseWakeLease(lease)"))
        assertTrue(
            bootstrapStartup.contains(
                "ensureNotificationRuntimeStartedImpl(): Boolean =\n    withMaintenanceWakeLease {",
            ),
        )
        assertTrue(
            bootstrapStartup.contains(
                "ensureNotificationPushDrainImpl(timeoutMs: Long): Boolean =\n" +
                    "    withMaintenanceWakeLease {",
            ),
        )
        assertTrue(
            bootstrapStartup.functionBody("runStartupPreActivationPhases").contains("syncMaintenanceAccounts("),
        )
        assertTrue(
            pushWakeRecovery.contains(
                "runPushWakeRecoveryAttempt(): Boolean =\n    withMaintenanceWakeLease {",
            ),
        )
        assertTrue(pushWakeRecovery.contains("withMaintenanceWakeLease { appState.marmotTransfer("))
    }

    /** Verifies native pause/resume calls stay off-main on `marmotTransferDispatcher` and propagate cancellation. */
    @Test
    fun nativeMaintenanceCallsStayOffMainAndPropagateCancellation() {
        assertTrue(appState.contains("newMaintenanceLifecycle(marmotTransferDispatcher,"))
        assertFalse(appState.contains("newMaintenanceLifecycle(marmotIoDispatcher,"))
        assertTrue(binding.contains("ioDispatcher = ioDispatcher"))
        val drainBody = lifecycle.functionBody("drainAccount")
        assertTrue(drainBody.contains("runCatchingCancellable"))
        assertTrue(drainBody.contains("withContext(ioDispatcher)"))
        assertTrue(drainBody.contains("step.runtime.pauseMaintenance(accountRef)"))
        assertTrue(drainBody.contains("step.runtime.resumeMaintenance(accountRef)"))
    }

    /** MDK events and reconnects refresh post-link work without a screen. */
    @Test
    fun processOwnedHistoryWorkWakesMaintenance() {
        val root = "src/main/java/dev/ipf/whitenoise/android/state"
        val notices = appModuleSource("$root/NotificationEventNotices.kt").functionBody("presentEventNotices")
        val link = appModuleSource("$root/DeviceLinkAttemptHistory.kt")
        val receiptLoop =
            appModuleSource("$root/AppStateNotificationContent.kt").functionBody("runMutedChatReceiptLoop")

        assertTrue(notices.contains("is MarmotEventFfi.DeviceLinkChanged -> event.accountLabel"))
        assertTrue(notices.contains("is MarmotEventFfi.ChatHistoryImportsChanged -> event.accountLabel"))
        assertTrue(notices.contains("refreshMissedDeviceLinkAttempts(account)"))
        assertTrue(receiptLoop.contains("refreshAllMissedDeviceLinkAttempts()"))
        val reconnectRefresh = link.functionBody("refreshAllMissedDeviceLinkAttempts")
        assertTrue(reconnectRefresh.contains("refreshMissedDeviceLinkAttempts(it.label)"))
        val refresh = link.functionBody("refreshMissedDeviceLinkAttempts")
        assertTrue(refresh.contains("readPostLinkHistory(accountRef)"))
        assertTrue(refresh.contains("postLinkSignalRead(accountRef)"))
        assertTrue(refresh.contains("reportWork?.invoke(snapshot?.postLinkSignal(linkedAtMs), receiving)"))
        val signal = link.functionBody("postLinkSignal")
        assertTrue(signal.contains("chatProgress.any { it.isJoiningChats() }"))
        assertTrue(signal.contains("NewDeviceLinkStateFfi.WaitingForOtherDevice"))
        assertTrue(signal.contains("NewDeviceLinkStateFfi.Joining"))
        assertTrue(signal.contains("isPendingDeviceGroupMove()"))
        assertTrue(signal.contains("NewDeviceLinkStateFfi.Linked"))
        assertTrue(binding.contains("it.state is ChatHistoryImportStateFfi.Receiving"))
        val setForeground = lifecycle.functionBody("setAppInForeground")
        assertTrue(setForeground.contains("syncPostLinkBudgetLocked("))
        val setActive = lifecycle.functionBody("setPostLinkActiveLocked")
        assertTrue(setActive.contains("if (!appInForeground && !owner.exhausted && owner.expiry == null)"))
        val requestsFile = appModuleSource("$root/DeviceLinkRequests.kt")
        val requests = requestsFile.functionBody("runtimeLinkRequests")
        assertTrue(requests.contains("maintenanceLifecycle.postLinkWatcherRead(account)"))
        val watcherRefresh = requestsFile.functionBody("refresh")
        assertTrue(
            watcherRefresh.indexOf("beginLinkRead(account)") in 0 until watcherRefresh.indexOf("read(account)"),
        )
        assertTrue(lifecycle.contains("var linkReadSequence"))
        assertTrue(lifecycle.contains("var historyReadSequence"))
    }
}
