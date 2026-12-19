package dev.ipf.whitenoise.android.benchmark

import android.content.ComponentName
import android.content.Intent
import android.graphics.Rect
import android.os.Process
import android.os.SystemClock
import android.os.Trace
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.benchmark.macro.MacrobenchmarkScope
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.onElementOrNull
import androidx.test.uiautomator.textAsString

internal data class NotificationRouteSample(
    val durationMs: Long,
    val transcriptVisible: Boolean,
    val expectedConversationVisible: Boolean,
    /** Loading or chat-list surfaces the root drew before the conversation, from its own frame markers. */
    val intermediateSurfaces: List<String> = emptyList(),
) {
    val succeeded: Boolean
        get() = transcriptVisible && expectedConversationVisible && intermediateSurfaces.isEmpty()
}

internal data class ConversationSettingsLaunchSample(
    val appDispatchDurationMs: Long,
    val firstSettingsFrameDurationMs: Long,
)

internal enum class BenchmarkUsefulSurface {
    ChatList,
    Conversation,
}

/** The two notification-delivery radio choices on `NotificationsScreen`, mirrored for the benchmark module. */
internal enum class BenchmarkDeliveryMode(
    val testTag: String,
) {
    Fcm("notification-delivery.fcm"),
    Local("notification-delivery.local"),
}

internal class WhiteNoiseJourneys {
    private val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
    private var surfaceLogMarker: String? = null

    /** Initializes the real fixture before Macrobenchmark resets compilation and starts tracing. */
    fun prepareAuthenticatedChatList(requireAvatarPack: Boolean = false) {
        val marker =
            if (requireAvatarPack) {
                device.executeShellCommand("am force-stop ${BenchmarkConfig.TARGET_PACKAGE}")
                "group-pixel-fixture-${SystemClock.elapsedRealtimeNanos()}".also {
                    device.executeShellCommand("log -t $SURFACE_MARKER_TAG -p i $it")
                }
            } else {
                null
            }
        val component = "${BenchmarkConfig.TARGET_PACKAGE}/dev.ipf.whitenoise.android.MainActivity"
        val launchOutput = device.executeShellCommand("am start -W -n $component")
        check(launchOutput.lineSequence().any { it.trim() == "Status: ok" }) {
            "Benchmark target preflight launch failed: $launchOutput"
        }
        waitForTag(PerformanceTags.NEW_MESSAGE, STARTUP_TIMEOUT_MS)
        if (marker != null) requireStartupAvatarPack(marker)
        check(device.pressHome()) { "Failed to return home after benchmark fixture preflight." }
        device.waitForIdle()
    }

    private fun requireStartupAvatarPack(marker: String) {
        val lines = device.executeShellCommand("logcat -d -s WNStartupAvatars:I $SURFACE_MARKER_TAG:I").lines()
        val markerLine = lines.indexOfLast { it.contains(marker) }
        val restored = lines.drop(markerLine + 1).any { it.contains("group pixels restored from startup pack") }
        check(markerLine >= 0 && restored) {
            "Open the fixture chat list with a stored group picture among its first rows before collecting startup."
        }
    }

    fun MacrobenchmarkScope.launchToChatList() {
        startActivityAndWait()
        waitForTag(PerformanceTags.NEW_MESSAGE, STARTUP_TIMEOUT_MS)
        device.waitForIdle()
    }

    /**
     * Launches the target for a startup measurement after [resumeToChatList]
     * has already validated the fixture outside the measured trace.
     *
     * Macrobenchmark's cold-start wrapper force-stops the target between setup
     * and measurement. The caller separately checks the useful local surface.
     */
    fun MacrobenchmarkScope.launchForStartupMeasurement() {
        startActivityAndWait()
    }

    /** Launches an explicit text share and waits for the picker useful surface. */
    fun MacrobenchmarkScope.launchSharePickerForStartupMeasurement() {
        startActivityAndWait(
            Intent(Intent.ACTION_SEND)
                .setComponent(
                    ComponentName(
                        BenchmarkConfig.TARGET_PACKAGE,
                        "dev.ipf.whitenoise.android.MainActivity",
                    ),
                ).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, "Inbound share startup benchmark")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        waitForVisibleTag(PerformanceTags.SHARE_PICKER, STARTUP_TIMEOUT_MS)
    }

    /**
     * Delivers a text share to the already-running app and waits for the picker. It starts the activity
     * through `am start` rather than [startActivityAndWait], which adds `FLAG_ACTIVITY_CLEAR_TASK` during
     * profile collection and would recreate the `singleTask` activity instead of reaching `onNewIntent`.
     */
    fun MacrobenchmarkScope.deliverShareToRunningApp() {
        val component = "${BenchmarkConfig.TARGET_PACKAGE}/dev.ipf.whitenoise.android.MainActivity"
        val output =
            device.executeShellCommand(
                "am start -W -a android.intent.action.SEND -t text/plain " +
                    "--es android.intent.extra.TEXT WarmShareProfile -n $component",
            )
        check(output.lineSequence().any { it.trim() == "Status: ok" }) {
            "Warm share delivery to the running app failed: $output"
        }
        waitForVisibleTag(PerformanceTags.SHARE_PICKER, STARTUP_TIMEOUT_MS)
    }

    /**
     * Resumes the existing task and unwinds any journey left by the preceding
     * iteration. Unlike [launchToChatList], this is setup work and is excluded
     * from the measured trace.
     */
    fun MacrobenchmarkScope.resumeToChatList() {
        device.wakeUp()
        device.executeShellCommand("wm dismiss-keyguard")
        startActivityAndWait()
        checkNotNull(
            device.onElementOrNull(timeoutMs = STARTUP_TIMEOUT_MS) {
                matchesPerformanceTag(PerformanceTags.MAIN_SHELL_ROUTE_SETTLED) ||
                    matchesPerformanceTag(PerformanceTags.CONVERSATION_ROUTE_SETTLED)
            },
        ) {
            "Timed out waiting for the resumed White Noise route to settle. " +
                "Foreground package: ${device.currentPackageName ?: "unknown"}."
        }
        if (findVisibleTag(PerformanceTags.NEW_MESSAGE) == null) {
            returnToChatList()
        }
        device.waitForIdle()
    }

    /** Resumes without changing the user's useful route and returns its type. */
    fun MacrobenchmarkScope.resumeToUsefulSurface(): BenchmarkUsefulSurface {
        startActivityAndWait()
        checkNotNull(findTagWithPrefix(PerformanceTags.ACTIVITY_INSTANCE_PREFIX)) {
            "Timed out waiting for the White Noise root surface."
        }
        return waitForUsefulSurface().also { device.waitForIdle() }
    }

    /** Recreates only MainActivity while retaining the target process and its ViewModels. */
    fun MacrobenchmarkScope.recreateActivityAndWait(expectedSurface: BenchmarkUsefulSurface) {
        val previousActivityMarker =
            checkNotNull(findTagWithPrefix(PerformanceTags.ACTIVITY_INSTANCE_PREFIX)) {
                "Missing Activity-instance marker before benchmark recreation."
            }.resourceName
        val component = "${BenchmarkConfig.TARGET_PACKAGE}/dev.ipf.whitenoise.android.MainActivity"
        val output =
            device.executeShellCommand(
                "am start -W -n $component --ez $BENCHMARK_RECREATE_ACTIVITY_EXTRA true",
            )
        check(output.lineSequence().any { it.trim() == "Status: ok" }) {
            "Benchmark Activity recreation request failed: $output"
        }
        checkNotNull(
            device.onElementOrNull(timeoutMs = STARTUP_TIMEOUT_MS) {
                matchesPerformanceTagPrefix(PerformanceTags.ACTIVITY_INSTANCE_PREFIX) &&
                    viewIdResourceName != previousActivityMarker
            },
        ) {
            "Timed out waiting for the recreated Activity to replace $previousActivityMarker."
        }
        waitForUsefulSurface(expectedSurface)
    }

    /** Brings back the existing task after `killProcess` without force-stopping or clearing it. */
    fun MacrobenchmarkScope.launchRestoredTaskAndWait(expectedSurface: BenchmarkUsefulSurface) {
        val component = "${BenchmarkConfig.TARGET_PACKAGE}/dev.ipf.whitenoise.android.MainActivity"
        val output = device.executeShellCommand("am start -W -n $component")
        check(output.lineSequence().any { it.trim() == "Status: ok" }) {
            "Benchmark process-restoration launch failed: $output"
        }
        checkNotNull(findTagWithPrefix(PerformanceTags.ACTIVITY_INSTANCE_PREFIX)) {
            "Timed out waiting for the restored White Noise root surface."
        }
        waitForUsefulSurface(expectedSurface)
    }

    /** Opens the named fixture and verifies that its conversation title bar is ready. */
    fun openGroup(groupName: String) {
        clickTextUntilTagPresent(
            text = groupName,
            destinationTag = PerformanceTags.OPEN_GROUP_DETAILS,
            timeoutMs = NETWORK_STATE_TIMEOUT_MS,
        )
        waitForVisibleTag(PerformanceTags.OPEN_GROUP_DETAILS)
    }

    /** Observes the measured launch without restarting an interrupted target. */
    fun requireStartupChatList() {
        checkNotNull(findVisibleTag(PerformanceTags.NEW_MESSAGE, STARTUP_TIMEOUT_MS)) {
            "The chat list did not become visible after the measured launch."
        }
    }

    /**
     * Requires a known persisted row on the useful list, excluding loading and false-empty checkpoints.
     * The name must be on or inside a `chat.row.<group id>` row: the empty-list heading can carry the same text.
     */
    fun requirePopulatedLocalList(groupName: String) {
        requireStartupChatList()
        checkNotNull(
            device.onElementOrNull(timeoutMs = STARTUP_TIMEOUT_MS) {
                textAsString() == groupName && isVisibleOnDisplay() && isOnOrInsideChatRow()
            },
        ) { "The populated local fixture row is absent after startup." }
        listOf("startup-loading", "full-screen-loading", "startup-failure").forEach { tag ->
            check(findVisibleTag(tag) == null) { "An unusable surface replaced the populated local checkpoint." }
        }
    }

    /** A successful row action must expose the retained transcript before the host releases network blocking. */
    fun openLocalTranscript(groupName: String) {
        openGroup(groupName)
        waitForVisibleTag(PerformanceTags.CONVERSATION_TRANSCRIPT_VISIBLE, STARTUP_TIMEOUT_MS)
    }

    /** Opens the named group's Chat Info overview and navigates into its Members roster. */
    fun openMembers(groupName: String) {
        openGroup(groupName)
        clickVisibleTagUntilPresent(
            triggerTag = PerformanceTags.OPEN_GROUP_DETAILS,
            destinationTag = CHAT_INFO_LIST_TAG,
            timeoutMs = NETWORK_STATE_TIMEOUT_MS,
        )
        clickVisibleTagUntilPresent(
            triggerTag = CHAT_INFO_ALL_MEMBERS_TAG,
            destinationTag = CHAT_INFO_MEMBERS_SCREEN_TAG,
            timeoutMs = NETWORK_STATE_TIMEOUT_MS,
            scrollToTrigger = true,
            requireEnabled = true,
        )
        waitForTag(PerformanceTags.MEMBER_LIST, NETWORK_STATE_TIMEOUT_MS)
    }

    /** Navigates to a group notification screen and waits until prewarming has completed. */
    fun openGroupNotificationSettings(groupName: String) {
        openGroup(groupName)
        clickVisibleTagUntilPresent(
            triggerTag = PerformanceTags.OPEN_GROUP_DETAILS,
            destinationTag = PerformanceTags.GROUP_NOTIFICATION_SETTINGS,
            timeoutMs = NETWORK_STATE_TIMEOUT_MS,
        )
        clickVisibleTagUntilPresent(
            triggerTag = PerformanceTags.GROUP_NOTIFICATION_SETTINGS,
            destinationTag = PerformanceTags.GROUP_MESSAGE_NOTIFICATION_SETTINGS,
            timeoutMs = NETWORK_STATE_TIMEOUT_MS,
            scrollToTrigger = true,
        )
        waitForVisibleTag(PerformanceTags.GROUP_MESSAGE_NOTIFICATION_SETTINGS, NETWORK_STATE_TIMEOUT_MS)
        device.waitForIdle()
    }

    /**
     * Selects one global notification-delivery radio from the chat list, for an idle energy
     * baseline's unmeasured setup. The chat list's avatar opens Settings directly on a
     * single-account fixture, or a "Switch Profile" account selector on a multi-account one; the
     * latter has its own "Settings" row, so either path is handled.
     */
    fun setNotificationDeliveryMode(mode: BenchmarkDeliveryMode) {
        waitForVisibleTag(CHATS_SWITCH_PROFILE_TAG, NETWORK_STATE_TIMEOUT_MS).click()
        device.waitForIdle()
        if (findTag(SETTINGS_LIST_TAG) == null) {
            clickTextUntilTagPresent(
                text = SETTINGS_SHEET_ROW_TEXT,
                destinationTag = SETTINGS_LIST_TAG,
                timeoutMs = NETWORK_STATE_TIMEOUT_MS,
            )
        }
        clickTextUntilTagPresent(
            text = NOTIFICATIONS_ROW_TEXT,
            destinationTag = NOTIFICATION_DELIVERY_CHOICES_TAG,
            timeoutMs = NETWORK_STATE_TIMEOUT_MS,
        )
        waitForVisibleTag(mode.testTag, NETWORK_STATE_TIMEOUT_MS).click()
        device.waitForIdle()
        waitForCheckedTag(mode.testTag, NETWORK_STATE_TIMEOUT_MS)
    }

    /**
     * Waits for the radio at [tag] to report itself checked, since the delivery-mode mutation is
     * asynchronous and can be rejected (for example when notification permission is absent) —
     * [android.view.accessibility.AccessibilityNodeInfo.isChecked] reflects the app's actual
     * applied mode, where a settled idle frame alone does not.
     */
    private fun waitForCheckedTag(
        tag: String,
        timeoutMs: Long,
    ) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (findTag(tag)?.isChecked == true) return
            SystemClock.sleep(SELECTOR_POLL_INTERVAL_MS)
        }
        error("Timed out waiting for '$tag' to report checked; the delivery-mode change may have been rejected.")
    }

    /** Opens the exact prepared group-message channel and records Android's first visible frame. */
    fun openPreparedGroupMessageNotificationSettings(): ConversationSettingsLaunchSample {
        val settingsButton = waitForTag(PerformanceTags.GROUP_MESSAGE_NOTIFICATION_SETTINGS)
        val clickedAtMs = SystemClock.elapsedRealtime()
        Trace.beginSection(OPEN_CONVERSATION_SETTINGS_TRACE)
        try {
            settingsButton.click()
            checkNotNull(
                device.onElementOrNull(timeoutMs = SETTINGS_TRANSITION_TIMEOUT_MS) {
                    packageName?.toString() == ANDROID_SETTINGS_PACKAGE && isVisibleOnDisplay()
                },
            ) {
                "Timed out waiting for the first visible Android Settings frame. " +
                    "Foreground package: ${device.currentPackageName ?: "unknown"}."
            }
        } finally {
            Trace.endSection()
        }
        val firstFrameDurationMs = SystemClock.elapsedRealtime() - clickedAtMs
        val launchRecord = latestConversationSettingsLaunchRecord()
        check(launchRecord.preparationSucceeded) {
            "The measured tap did not reuse a successfully prepared conversation target."
        }
        Log.i(
            CONVERSATION_SETTINGS_LOG_TAG,
            "operation_id=${launchRecord.operationId} stage=first_settings_frame " +
                "duration_ms=$firstFrameDurationMs outcome=ok",
        )
        return ConversationSettingsLaunchSample(
            appDispatchDurationMs = launchRecord.durationMs,
            firstSettingsFrameDurationMs = firstFrameDurationMs,
        )
    }

    /**
     * Flings the transcript [count] times, each covering roughly one and a half screens, toward older
     * history (finger travelling down the screen, revealing the rows above) or back toward the newest
     * row. [settleMs] is the pause between flings; a short one lands the next fling while the list is
     * still coasting, which is how a reader flicks through history.
     */
    fun flingConversation(
        count: Int,
        towardOlder: Boolean,
        settleMs: Long = FLING_SETTLE_MS,
    ) {
        val x = device.displayWidth / 2
        val nearTop = device.displayHeight * FLING_EDGE_NUMERATOR / FLING_EDGE_DENOMINATOR
        val nearBottom = device.displayHeight * (FLING_EDGE_DENOMINATOR - FLING_EDGE_NUMERATOR) / FLING_EDGE_DENOMINATOR
        val (start, end) = if (towardOlder) nearTop to nearBottom else nearBottom to nearTop
        repeat(count) {
            check(device.swipe(x, start, x, end, FLING_STEPS)) {
                "Failed to fling the conversation toward ${if (towardOlder) "older" else "newer"} messages."
            }
            if (settleMs > 0) SystemClock.sleep(settleMs)
        }
    }

    /**
     * Returns the transcript to its live tail when the reopen restored an earlier reading position;
     * a conversation already on its tail shows no jump control and is left alone.
     */
    fun jumpToNewestIfVisible() {
        if (findVisibleTag(PerformanceTags.JUMP_TO_NEWEST) != null) jumpToNewest()
    }

    /** Taps jump-to-newest and waits for it to leave, which is the transcript back on its live tail. */
    fun jumpToNewest() {
        waitForVisibleTag(PerformanceTags.JUMP_TO_NEWEST).click()
        waitForVisibleTagAbsent(PerformanceTags.JUMP_TO_NEWEST, NETWORK_STATE_TIMEOUT_MS)
        device.waitForIdle()
    }

    /** Verifies a prepared older viewport without moving it or consuming the unread target. */
    fun requireUnreadMentionStart(startText: String) {
        waitForText(startText)
        waitForVisibleTag(PerformanceTags.JUMP_TO_MENTION)
    }

    /**
     * Taps @ and waits for visible read completion. This is not a reached-landing oracle:
     * the trace report must separately require one same-receiver landing before qualifying metrics.
     */
    fun jumpToUnreadMention(targetText: String) {
        waitForVisibleTag(PerformanceTags.JUMP_TO_MENTION).click()
        waitForText(targetText, NETWORK_STATE_TIMEOUT_MS)
        waitForVisibleTagAbsent(PerformanceTags.JUMP_TO_MENTION, NETWORK_STATE_TIMEOUT_MS)
        // Read visibility can finish before Compose animation; retain the remaining trace tail.
        // This is collection time, not a success oracle or a navigation latency budget.
        SystemClock.sleep(MENTION_CAPTURE_TAIL_MS)
        device.waitForIdle()
    }

    fun scrollConversation() {
        val x = device.displayWidth / 2
        val top = device.displayHeight / 4
        val bottom = device.displayHeight * 3 / 4
        repeat(CONVERSATION_SCROLL_PASSES) {
            check(device.swipe(x, bottom, x, top, CONVERSATION_SCROLL_STEPS)) {
                "Failed to scroll toward older conversation messages."
            }
        }
        repeat(CONVERSATION_SCROLL_PASSES) {
            check(device.swipe(x, top, x, bottom, CONVERSATION_SCROLL_STEPS)) {
                "Failed to scroll back toward the newest conversation messages."
            }
        }
        device.waitForIdle()
    }

    /**
     * Scrolls the chat list down and back. Every pass republishes the visible
     * row window, so this exercises row composition, avatar cache hits, and
     * the folder-chip derivation that runs beside them.
     */
    fun scrollChatList() {
        val x = device.displayWidth / 2
        val top = device.displayHeight / 4
        val bottom = device.displayHeight * 3 / 4
        repeat(CHAT_LIST_SCROLL_PASSES) {
            check(device.swipe(x, bottom, x, top, CHAT_LIST_SCROLL_STEPS)) {
                "Failed to scroll toward older chats."
            }
        }
        repeat(CHAT_LIST_SCROLL_PASSES) {
            check(device.swipe(x, top, x, bottom, CHAT_LIST_SCROLL_STEPS)) {
                "Failed to scroll back toward the most recent chats."
            }
        }
        device.waitForIdle()
    }

    fun openConversationVisible(groupName: String) {
        waitForText(groupName).click()
        waitForVisibleTag(PerformanceTags.CONVERSATION_TRANSCRIPT_VISIBLE)
    }

    /** Waits for the nonvisual marker proving the destination route rendered after settling. */
    fun waitForConversationRouteSettled() {
        waitForTag(PerformanceTags.CONVERSATION_ROUTE_SETTLED)
    }

    /** Waits for the nonvisual marker proving the outgoing conversation controller was released. */
    fun waitForConversationControllerReleased() {
        waitForTag(PerformanceTags.CONVERSATION_CONTROLLER_RELEASED)
    }

    fun createGroup(
        prefix: String,
        suffix: Int,
    ): String {
        val groupName = "$prefix ${System.currentTimeMillis()}-$suffix"
        waitForTag(PerformanceTags.NEW_MESSAGE).click()
        waitForTag(PerformanceTags.NEW_GROUP).click()
        waitForTag(PerformanceTags.CONTACT_PICKER_NEXT).click()
        waitForTag(PerformanceTags.CREATE_GROUP)
        waitForEditableText().click()
        waitForFocusedEditableText().text = groupName
        waitForEditableText(groupName)
        dismissInputMethodIfVisible()
        waitForEnabledTag(PerformanceTags.CREATE_GROUP).click()
        waitForTag(PerformanceTags.OPEN_GROUP_DETAILS, NETWORK_STATE_TIMEOUT_MS)
        return groupName
    }

    /** Waits for the invite key check to enable Accept before tapping it. */
    fun acceptInvite(inviteName: String) {
        waitForText(inviteName).click()
        waitForEnabledTag(PerformanceTags.JOIN_INVITE).click()
        waitForTag(PerformanceTags.OPEN_GROUP_DETAILS, NETWORK_STATE_TIMEOUT_MS)
    }

    /**
     * Waits until one fixture notification is posted, announcing readiness first. Delivery is per iteration because
     * a pre-delivered batch cannot survive: starting an instrumentation force-stops the app and removes its cards,
     * and every later app launch republishes the dynamic shortcuts, which makes Android delete the conversation
     * channels that back any other pending card. The host delivers sample [index] after the readiness marker in
     * logcat, once this iteration's setup has left the device at Home, and this returns when the shade holds it.
     */
    fun awaitFixtureNotification(
        text: String,
        index: Int,
        total: Int,
        timeoutMs: Long = FIXTURE_DELIVERY_TIMEOUT_MS,
    ) {
        Log.i(FIXTURE_LOG_TAG, "fixture_delivery_ready index=$index total=$total")
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (device.executeShellCommand("dumpsys notification --noredact").contains(text)) {
                Log.i(FIXTURE_LOG_TAG, "fixture_delivery_complete index=$index")
                return
            }
            SystemClock.sleep(FIXTURE_POLL_INTERVAL_MS)
        }
        error("Fixture notification $index of $total never arrived within ${timeoutMs}ms of the readiness marker.")
    }

    /** Restores the same non-target account before every notification sample. */
    fun activateNotificationSourceAccount(accountRef: String) {
        val otherAccountAvatarTag = "other-account-avatar-$accountRef"
        val avatar = findVisibleTag(otherAccountAvatarTag, NAVIGATION_SETTLE_TIMEOUT_MS)
        if (avatar != null) {
            avatar.click()
            waitForVisibleTagAbsent(otherAccountAvatarTag, NOTIFICATION_ROUTE_TIMEOUT_MS)
        }
        waitForVisibleTag(PerformanceTags.NEW_MESSAGE, NOTIFICATION_ROUTE_TIMEOUT_MS)
        waitForTag(PerformanceTags.MAIN_SHELL_ROUTE_SETTLED, NOTIFICATION_ROUTE_TIMEOUT_MS)
        device.waitForIdle()
    }

    /**
     * Opens one fresh inactive-account notification and measures the first
     * readable transcript, while independently validating the conversation.
     */
    fun openSecondaryAccountNotification(
        notificationText: String,
        expectedConversationTitle: String,
    ): NotificationRouteSample {
        device.openNotification()
        val notification = waitForNotificationCard(notificationText)
        markRenderedSurfaceLog()
        val intentDeliveryApproximationMs = SystemClock.elapsedRealtime()
        notification.click()
        val diagnosticDeadlineMs = intentDeliveryApproximationMs + NOTIFICATION_ROUTE_DIAGNOSTIC_TIMEOUT_MS
        val transcript =
            findVisibleTag(
                PerformanceTags.CONVERSATION_TRANSCRIPT_VISIBLE,
                (diagnosticDeadlineMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L),
            )
        val durationMs = SystemClock.elapsedRealtime() - intentDeliveryApproximationMs
        val expectedConversation =
            if (transcript == null) {
                null
            } else {
                device.onElementOrNull(
                    timeoutMs = (diagnosticDeadlineMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L),
                ) {
                    textAsString() == expectedConversationTitle && isVisibleOnDisplay()
                }
            }
        return NotificationRouteSample(
            durationMs = durationMs,
            transcriptVisible = transcript != null,
            expectedConversationVisible = expectedConversation != null,
            intermediateSurfaces = RenderedSurfaceLog.intermediateBeforeConversation(readRenderedSurfaceLog()),
        )
    }

    /**
     * Drops a unique marker line into the device log so [readRenderedSurfaceLog] reads only the surfaces
     * this tap caused. It never clears the device-wide buffers, which other diagnostics still need.
     */
    fun markRenderedSurfaceLog() {
        val marker = "route-sample-${SystemClock.elapsedRealtimeNanos()}"
        device.executeShellCommand("log -t $SURFACE_MARKER_TAG -p i $marker")
        surfaceLogMarker = marker
    }

    /** The app's rendered-surface markers after the last [markRenderedSurfaceLog], as the root recorded them. */
    fun readRenderedSurfaceLog(): String {
        val marker = checkNotNull(surfaceLogMarker) { "Mark the surface log before the tap that it should read." }
        val lines = device.executeShellCommand("logcat -d -s WNWarmResume:I $SURFACE_MARKER_TAG:I").lines()
        val markerLine = lines.indexOfLast { it.contains(marker) }
        check(markerLine >= 0) { "The surface log marker was lost, so the sample cannot be attributed to its tap." }
        return lines.drop(markerLine + 1).joinToString("\n")
    }

    /** Restores the non-target account and leaves the device home, as the warm journey does before each sample. */
    fun prepareSourceAccountAtHome() {
        val sourceAccountRef =
            BenchmarkConfig.requireFixture(BenchmarkConfig.notificationSourceAccountRef, "notificationSourceAccountRef")
        returnToChatList()
        activateNotificationSourceAccount(sourceAccountRef)
        device.pressHome()
        device.waitForIdle()
    }

    /**
     * Ends the app process the way the system does when it reclaims a cached app, then leaves the device
     * home, so the next tap starts a new process. `am force-stop` is not used: it cancels the app's
     * PendingIntents and removes its notifications, so there would be nothing left to tap. `am kill` keeps
     * both and may be refused until the backgrounded process becomes killable, hence the bounded retry.
     */
    fun killAppAndGoHome() {
        check(device.pressHome()) { "Failed to return home before a cold-process notification tap." }
        device.waitForIdle()
        val user = Process.myUid() / ANDROID_PER_USER_UID_RANGE
        val deadline = SystemClock.elapsedRealtime() + PROCESS_EXIT_TIMEOUT_MS
        while (appProcessId(user) != null && SystemClock.elapsedRealtime() < deadline) {
            device.executeShellCommand("am kill --user $user ${BenchmarkConfig.TARGET_PACKAGE}")
            SystemClock.sleep(PROCESS_KILL_RETRY_MS)
        }
        check(appProcessId(user) == null) { "Ordinary process death did not end the app, so the next tap would not be cold." }
    }

    /** The main app process of Android [user], or null when it is not running. */
    private fun appProcessId(user: Int): Int? =
        device
            .executeShellCommand("ps -A -o UID,PID,NAME")
            .lineSequence()
            .map { it.trim().split(Regex("\\s+")) }
            .firstOrNull { fields ->
                fields.size == 3 &&
                    fields[2] == BenchmarkConfig.TARGET_PACKAGE &&
                    fields[0].toIntOrNull()?.div(ANDROID_PER_USER_UID_RANGE) == user
            }?.get(1)
            ?.toIntOrNull()

    /** Taps a fresh notification and reports when the app lock surface, not any content, first appears. */
    fun openNotificationToAppLock(notificationText: String): Long {
        device.openNotification()
        val notification = waitForNotificationCard(notificationText)
        val tapMs = SystemClock.elapsedRealtime()
        notification.click()
        device.onElementOrNull(timeoutMs = NOTIFICATION_ROUTE_DIAGNOSTIC_TIMEOUT_MS) {
            textAsString() == APP_LOCKED_TITLE
        } ?: error("The app lock surface never appeared after the notification tap.")
        return SystemClock.elapsedRealtime() - tapMs
    }

    /** Runs the host-provided unlock, then reports when the first readable conversation frame appears. */
    fun unlockToConversation(
        unlockCommand: String,
        expectedConversationTitle: String,
    ): Long {
        val unlockMs = SystemClock.elapsedRealtime()
        device.executeShellCommand(unlockCommand)
        val transcript = findVisibleTag(PerformanceTags.CONVERSATION_TRANSCRIPT_VISIBLE, NOTIFICATION_ROUTE_DIAGNOSTIC_TIMEOUT_MS)
        checkNotNull(transcript) { "No readable transcript appeared after unlock." }
        val title =
            device.onElementOrNull(timeoutMs = NAVIGATION_SETTLE_TIMEOUT_MS) {
                textAsString() == expectedConversationTitle && isVisibleOnDisplay()
            }
        checkNotNull(title) { "The unlocked route opened the wrong conversation." }
        return SystemClock.elapsedRealtime() - unlockMs
    }

    /** Unwinds only White Noise routes until the authenticated chat list is visible. */
    fun returnToChatList() {
        repeat(MAX_CHAT_LIST_UNWIND_STEPS) {
            if (
                findVisibleTag(PerformanceTags.NEW_MESSAGE, NAVIGATION_SETTLE_TIMEOUT_MS) != null &&
                findTag(PerformanceTags.MAIN_SHELL_ROUTE_SETTLED, NAVIGATION_SETTLE_TIMEOUT_MS) != null
            ) {
                device.waitForIdle()
                return
            }
            if (device.currentPackageName != BenchmarkConfig.TARGET_PACKAGE) {
                val component = "${BenchmarkConfig.TARGET_PACKAGE}/dev.ipf.whitenoise.android.MainActivity"
                val output = device.executeShellCommand("am start -W -n $component")
                check(output.lineSequence().any { it.trim() == "Status: ok" }) {
                    "Failed to resume White Noise while resetting the benchmark journey: $output"
                }
                checkNotNull(findTagWithPrefix(PerformanceTags.ACTIVITY_INSTANCE_PREFIX)) {
                    "White Noise did not expose its Activity marker after journey reset."
                }
                device.waitForIdle()
                return@repeat
            }
            // UiDevice returns false when no matching accessibility event is
            // observed, even when Android's predictive Back handled the key.
            // The bounded selector wait is the authoritative navigation check.
            device.pressBack()
            device.waitForIdle()
        }
        waitForVisibleTag(PerformanceTags.NEW_MESSAGE)
        waitForTag(PerformanceTags.MAIN_SHELL_ROUTE_SETTLED)
        device.waitForIdle()
    }

    private fun findTag(
        tag: String,
        timeoutMs: Long = 0,
    ): UiObject2? =
        device.onElementOrNull(timeoutMs = timeoutMs) {
            matchesPerformanceTag(tag)
        }

    private fun findVisibleTag(
        tag: String,
        timeoutMs: Long = 0,
    ): UiObject2? =
        device.onElementOrNull(timeoutMs = timeoutMs) {
            matchesPerformanceTag(tag) && isVisibleOnDisplay()
        }

    private fun findTagWithPrefix(prefix: String): UiObject2? =
        device.onElementOrNull(timeoutMs = DEFAULT_TIMEOUT_MS) {
            matchesPerformanceTagPrefix(prefix)
        }

    fun waitForUsefulSurface(expected: BenchmarkUsefulSurface? = null): BenchmarkUsefulSurface {
        val resolved =
            expected ?: run {
                val deadline = SystemClock.uptimeMillis() + STARTUP_TIMEOUT_MS
                var detected: BenchmarkUsefulSurface? = null
                while (detected == null && SystemClock.uptimeMillis() < deadline) {
                    detected =
                        when {
                            findVisibleTag(PerformanceTags.CONVERSATION_TRANSCRIPT_VISIBLE) != null ->
                                BenchmarkUsefulSurface.Conversation
                            findVisibleTag(PerformanceTags.NEW_MESSAGE) != null ->
                                BenchmarkUsefulSurface.ChatList
                            else -> null
                        }
                    if (detected == null) SystemClock.sleep(SELECTOR_POLL_INTERVAL_MS)
                }
                checkNotNull(detected) {
                    "Timed out waiting for a useful chat-list or conversation surface. " +
                        "Available performance tags: ${availablePerformanceTags()}."
                }
            }
        when (resolved) {
            BenchmarkUsefulSurface.ChatList -> {
                waitForVisibleTag(PerformanceTags.NEW_MESSAGE, STARTUP_TIMEOUT_MS)
            }
            BenchmarkUsefulSurface.Conversation -> {
                waitForVisibleTag(PerformanceTags.CONVERSATION_TRANSCRIPT_VISIBLE, STARTUP_TIMEOUT_MS)
            }
        }
        return resolved
    }

    private fun waitForTag(
        tag: String,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): UiObject2 =
        checkNotNull(
            device.onElementOrNull(timeoutMs = timeoutMs) {
                matchesPerformanceTag(tag)
            },
        ) {
            "Timed out waiting for test tag '$tag'. " +
                "Available performance tags: ${availablePerformanceTags()}. " +
                "Confirm the dev app is authenticated and the fixture is in the expected state."
        }

    /** Waits for a White Noise selector while recovering setup-only foreign-app interruptions. */
    private fun waitForVisibleTag(
        tag: String,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): UiObject2 {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            resumeTargetIfInterrupted()
            findVisibleTag(tag, SELECTOR_POLL_INTERVAL_MS)?.let { return it }
        }
        error(
            "Timed out waiting for visible test tag '$tag'. " +
                "Available performance tags: ${availablePerformanceTags()}.",
        )
    }

    /** Restores White Noise when another local device session steals benchmark foreground. */
    private fun resumeTargetIfInterrupted() {
        if (device.currentPackageName == BenchmarkConfig.TARGET_PACKAGE) return
        val component = "${BenchmarkConfig.TARGET_PACKAGE}/dev.ipf.whitenoise.android.MainActivity"
        val output = device.executeShellCommand("am start -W -n $component")
        check(output.lineSequence().any { it.trim() == "Status: ok" }) {
            "Failed to restore White Noise benchmark foreground: $output"
        }
        device.waitForIdle()
    }

    /** Scrolls the current Compose surface until the requested benchmark control is actually on-screen. */
    private fun scrollToVisibleTag(
        tag: String,
        timeoutMs: Long,
        abortIfTagPresent: String? = null,
    ): UiObject2? {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        val x = device.displayWidth / 2
        val startY = device.displayHeight * 3 / 4
        val endY = device.displayHeight / 4
        while (SystemClock.uptimeMillis() < deadline) {
            if (abortIfTagPresent != null && findTag(abortIfTagPresent) != null) return null
            findVisibleTag(tag)?.let { return it }
            check(device.swipe(x, startY, x, endY, SETTINGS_SCROLL_STEPS)) {
                "Failed to scroll toward visible test tag '$tag'."
            }
            device.waitForIdle()
        }
        if (abortIfTagPresent != null && findTag(abortIfTagPresent) != null) return null
        error(
            "Timed out scrolling to visible test tag '$tag'. " +
                "Available performance tags: ${availablePerformanceTags()}.",
        )
    }

    /** Re-resolves a Compose control until its click has produced the expected destination surface. */
    private fun clickVisibleTagUntilPresent(
        triggerTag: String,
        destinationTag: String,
        timeoutMs: Long,
        scrollToTrigger: Boolean = false,
        requireEnabled: Boolean = false,
    ) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        var lastStaleNode: StaleObjectException? = null
        while (SystemClock.uptimeMillis() < deadline) {
            resumeTargetIfInterrupted()
            if (findTag(destinationTag) != null) return
            val remainingMs = (deadline - SystemClock.uptimeMillis()).coerceAtLeast(1L)
            try {
                val trigger =
                    if (scrollToTrigger) {
                        scrollToVisibleTag(triggerTag, remainingMs, abortIfTagPresent = destinationTag) ?: return
                    } else {
                        waitForVisibleTag(triggerTag, remainingMs.coerceAtMost(DEFAULT_TIMEOUT_MS))
                    }
                if (requireEnabled && (!trigger.isEnabled || !trigger.isClickable)) {
                    SystemClock.sleep(SELECTOR_POLL_INTERVAL_MS)
                    continue
                }
                trigger.click()
            } catch (error: StaleObjectException) {
                lastStaleNode = error
                SystemClock.sleep(SELECTOR_POLL_INTERVAL_MS)
                continue
            } catch (error: IllegalStateException) {
                if (findTag(destinationTag) != null) return
                if (device.currentPackageName != BenchmarkConfig.TARGET_PACKAGE) continue
                throw error
            }
            val settleDeadline = (SystemClock.uptimeMillis() + NAVIGATION_SETTLE_TIMEOUT_MS).coerceAtMost(deadline)
            while (SystemClock.uptimeMillis() < settleDeadline) {
                if (findTag(destinationTag) != null) return
                SystemClock.sleep(SELECTOR_POLL_INTERVAL_MS)
            }
        }
        throw IllegalStateException(
            "Timed out navigating from test tag '$triggerTag' to '$destinationTag'.",
            lastStaleNode,
        )
    }

    /** Re-resolves a fixture row until its click has opened the expected conversation surface. */
    private fun clickTextUntilTagPresent(
        text: String,
        destinationTag: String,
        timeoutMs: Long,
    ) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        var lastStaleNode: StaleObjectException? = null
        while (SystemClock.uptimeMillis() < deadline) {
            resumeTargetIfInterrupted()
            if (findTag(destinationTag) != null) return
            val remainingMs = (deadline - SystemClock.uptimeMillis()).coerceAtLeast(1L)
            try {
                waitForText(text, remainingMs.coerceAtMost(DEFAULT_TIMEOUT_MS)).click()
            } catch (error: StaleObjectException) {
                lastStaleNode = error
                SystemClock.sleep(SELECTOR_POLL_INTERVAL_MS)
                continue
            } catch (error: IllegalStateException) {
                if (findTag(destinationTag) != null) return
                if (device.currentPackageName != BenchmarkConfig.TARGET_PACKAGE) continue
                throw error
            }
            val settleDeadline = (SystemClock.uptimeMillis() + NAVIGATION_SETTLE_TIMEOUT_MS).coerceAtMost(deadline)
            while (SystemClock.uptimeMillis() < settleDeadline) {
                if (findTag(destinationTag) != null) return
                SystemClock.sleep(SELECTOR_POLL_INTERVAL_MS)
            }
        }
        throw IllegalStateException(
            "Timed out opening fixture row '$text' to '$destinationTag'.",
            lastStaleNode,
        )
    }

    private fun waitForVisibleTagAbsent(
        tag: String,
        timeoutMs: Long,
    ) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (findVisibleTag(tag) != null && SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(SELECTOR_POLL_INTERVAL_MS)
        }
        check(findVisibleTag(tag) == null) { "Timed out waiting for visible test tag '$tag' to disappear." }
    }

    private fun waitForEnabledTag(
        tag: String,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): UiObject2 =
        checkNotNull(
            device.onElementOrNull(timeoutMs = timeoutMs) {
                matchesPerformanceTag(tag) && isEnabled && isClickable
            },
        ) {
            "Timed out waiting for enabled test tag '$tag'. " +
                "Foreground package: ${device.currentPackageName ?: "unknown"}. " +
                "Available performance tags: ${availablePerformanceTags()}."
        }

    private fun waitForText(
        text: String,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): UiObject2 =
        checkNotNull(device.onElementOrNull(timeoutMs = timeoutMs) { textAsString() == text }) {
            "Timed out waiting for fixture row '$text'. Foreground package: ${device.currentPackageName ?: "unknown"}. " +
                "Visible text: ${visibleText()}."
        }

    /**
     * Finds one fixture card in the open shade. The system bundles an app's cards, so with several notifications
     * only the newest and a few children are on screen, and a bundle dissolves as cards are consumed. Each pass
     * reopens a shade that closed, expands a bundle that is still collapsed, and scrolls only while content remains
     * below, because a swipe on a list that already fits would close the shade. The search runs before the tap,
     * so none of it counts toward a route measurement.
     */
    private fun waitForNotificationCard(
        text: String,
        timeoutMs: Long = NOTIFICATION_SEARCH_TIMEOUT_MS,
    ): UiObject2 {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var scrolls = 0
        var reopened = 0
        while (SystemClock.elapsedRealtime() < deadline) {
            device.onElementOrNull(timeoutMs = NOTIFICATION_PROBE_TIMEOUT_MS) { textAsString() == text }?.let { return it }
            when {
                device.currentPackageName != SYSTEM_UI_PACKAGE -> {
                    device.openNotification()
                    reopened += 1
                }
                expandAppBundle() -> Unit
                shadeEndVisible() || scrolls >= MAX_SHADE_SCROLLS -> break
                else -> {
                    // Starts mid-screen and stays clear of the bottom edge, which would close the shade.
                    val x = device.displayWidth / 2
                    check(device.swipe(x, device.displayHeight * 3 / 5, x, device.displayHeight * 2 / 5, SHADE_SCROLL_STEPS)) {
                        "The notification shade did not accept a scroll while looking for '$text'."
                    }
                    scrolls += 1
                }
            }
        }
        error(
            "Timed out waiting for fixture row '$text' after $scrolls scrolls and $reopened reopens of the shade. " +
                "Foreground package: ${device.currentPackageName ?: "unknown"}. Visible text: ${visibleText()}.",
        )
    }

    /** True once the shade's footer is on screen, which means nothing remains to scroll to. */
    private fun shadeEndVisible(): Boolean {
        val footer = device.onElementOrNull(timeoutMs = NOTIFICATION_PROBE_TIMEOUT_MS) { viewIdResourceName == SHADE_FOOTER_ID }
        return footer != null
    }

    /**
     * Expands the app's bundle of cards by its header's own chevron, when one is still collapsed. The newest card
     * has a chevron of its own, so the bundle's is the one in the header row, found by the app name beside it.
     * True when a chevron was tapped.
     */
    private fun expandAppBundle(): Boolean {
        val header =
            device.onElementOrNull(timeoutMs = NOTIFICATION_PROBE_TIMEOUT_MS) {
                viewIdResourceName == SHADE_APP_NAME_ID && textAsString()?.startsWith(BUNDLE_APP_NAME_PREFIX) == true
            } ?: return false
        val headerY = header.visibleCenter.y
        val chevron =
            device.onElementOrNull(timeoutMs = NOTIFICATION_PROBE_TIMEOUT_MS) {
                val bounds = Rect().also(::getBoundsInScreen)
                viewIdResourceName == SHADE_EXPAND_BUTTON_ID &&
                    contentDescription?.toString() == "Expand" &&
                    kotlin.math.abs(bounds.centerY() - headerY) <= SHADE_HEADER_ROW_TOLERANCE_PX
            } ?: return false
        chevron.click()
        return true
    }

    /** The text currently on screen across every window, bounded so a failure report stays readable. */
    private fun visibleText(): String {
        val texts = linkedSetOf<String>()
        InstrumentationRegistry
            .getInstrumentation()
            .uiAutomation
            .windows
            .mapNotNull(AccessibilityWindowInfo::getRoot)
            .forEach { root -> collectVisibleText(root, texts) }
        return texts.take(MAX_REPORTED_TEXTS).joinToString(" | ").ifEmpty { "none" }
    }

    /** Adds the non-blank text of [node] and every descendant to [destination], keeping first-seen order. */
    private fun collectVisibleText(
        node: AccessibilityNodeInfo,
        destination: MutableSet<String>,
    ) {
        val text = node.text?.toString()
        if (!text.isNullOrBlank()) destination.add(text)
        repeat(node.childCount) { index ->
            node.getChild(index)?.let { child -> collectVisibleText(child, destination) }
        }
    }

    private fun waitForEditableText(expectedText: String? = null): UiObject2 =
        checkNotNull(
            device.onElementOrNull(timeoutMs = DEFAULT_TIMEOUT_MS) {
                className?.toString() == EDIT_TEXT_CLASS &&
                    isEnabled &&
                    (expectedText == null || textAsString() == expectedText)
            },
        ) {
            if (expectedText == null) {
                "Timed out waiting for the group-name text field."
            } else {
                "Timed out waiting for the group-name field to contain the entered text."
            }
        }

    private fun waitForFocusedEditableText(): UiObject2 =
        checkNotNull(
            device.onElementOrNull(timeoutMs = DEFAULT_TIMEOUT_MS) {
                className?.toString() == EDIT_TEXT_CLASS && isEnabled && isFocused
            },
        ) {
            "Timed out waiting for the group-name text field to receive focus."
        }

    private fun dismissInputMethodIfVisible() {
        if (!isInputMethodVisible()) return
        check(device.pressBack()) { "Failed to dismiss the input method." }

        val deadline = SystemClock.uptimeMillis() + DEFAULT_TIMEOUT_MS
        while (isInputMethodVisible() && SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(INPUT_METHOD_POLL_INTERVAL_MS)
        }
        check(!isInputMethodVisible()) { "Timed out waiting for the input method to close." }
    }

    private fun isInputMethodVisible(): Boolean =
        InstrumentationRegistry
            .getInstrumentation()
            .uiAutomation
            .windows
            .any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }

    /** Correlates the newest dispatch with its successful opaque preparation operation. */
    private fun latestConversationSettingsLaunchRecord(): ConversationSettingsLaunchRecord {
        val output =
            device.executeShellCommand(
                "logcat -d -v brief -s $CONVERSATION_SETTINGS_LOG_TAG:I '*:S'",
            )
        val match =
            APP_DISPATCH_LOG_REGEX
                .findAll(output)
                .lastOrNull()
                ?: error("Missing privacy-safe conversation Settings dispatch timing in logcat.")
        val operationId = match.groupValues[1].toLong()
        val latestPreparation =
            output
                .substring(0, match.range.first)
                .lineSequence()
                .lastOrNull { line ->
                    "operation_id=$operationId " in line && "stage=prepare_total " in line
                }
        val latestPreferredReturn =
            output
                .lineSequence()
                .lastOrNull { line ->
                    "operation_id=$operationId " in line && "stage=start_activity_return " in line
                }
        return ConversationSettingsLaunchRecord(
            operationId = operationId,
            durationMs = match.groupValues[2].toLong(),
            preparationSucceeded =
                latestPreparation?.contains("outcome=ok") == true &&
                    latestPreferredReturn?.contains("outcome=ok") == true,
        )
    }

    private fun availablePerformanceTags(): String {
        val tags = linkedSetOf<String>()
        InstrumentationRegistry
            .getInstrumentation()
            .uiAutomation
            .windows
            .mapNotNull(AccessibilityWindowInfo::getRoot)
            .forEach { root -> collectPerformanceTags(root, tags) }
        return tags.sorted().joinToString().ifEmpty { "none" }
    }

    private fun collectPerformanceTags(
        node: AccessibilityNodeInfo,
        destination: MutableSet<String>,
    ) {
        sequenceOf(
            node.viewIdResourceName,
            node.contentDescription?.toString(),
            node.extras.getCharSequence(COMPOSE_TEST_TAG_KEY)?.toString(),
        ).filterNotNull()
            .filter { it.startsWith(PERFORMANCE_TAG_PREFIX) }
            .forEach(destination::add)
        repeat(node.childCount) { index ->
            node.getChild(index)?.let { child -> collectPerformanceTags(child, destination) }
        }
    }

    private fun AccessibilityNodeInfo.matchesPerformanceTag(tag: String): Boolean =
        viewIdResourceName == tag ||
            contentDescription?.toString() == tag ||
            extras.getCharSequence(COMPOSE_TEST_TAG_KEY)?.toString() == tag

    private fun AccessibilityNodeInfo.matchesPerformanceTagPrefix(prefix: String): Boolean =
        viewIdResourceName?.startsWith(prefix) == true ||
            contentDescription?.toString()?.startsWith(prefix) == true ||
            extras.getCharSequence(COMPOSE_TEST_TAG_KEY)?.toString()?.startsWith(prefix) == true

    private fun AccessibilityNodeInfo.isOnOrInsideChatRow(): Boolean =
        generateSequence(this) { it.parent }.any { node ->
            sequenceOf(
                node.viewIdResourceName,
                node.extras.getCharSequence(COMPOSE_TEST_TAG_KEY)?.toString(),
            ).filterNotNull().any(CHAT_ROW_TAG::matches)
        }

    private fun AccessibilityNodeInfo.isVisibleOnDisplay(): Boolean {
        if (!isVisibleToUser) return false
        val nodeBounds = Rect()
        getBoundsInScreen(nodeBounds)
        if (nodeBounds.isEmpty) return false
        val displayBounds = Rect(0, 0, device.displayWidth, device.displayHeight)
        return Rect.intersects(nodeBounds, displayBounds)
    }

    private companion object {
        const val COMPOSE_TEST_TAG_KEY = "androidx.compose.ui.semantics.testTag"

        /** The app tags each chat-list row `chat.row.<group id hex>`; nested row status tags never match. */
        val CHAT_ROW_TAG = Regex("chat\\.row\\.[0-9A-Fa-f]+")
        const val BENCHMARK_RECREATE_ACTIVITY_EXTRA =
            "dev.ipf.whitenoise.android.extra.BENCHMARK_RECREATE_ACTIVITY"
        const val PERFORMANCE_TAG_PREFIX = "performance."
        const val EDIT_TEXT_CLASS = "android.widget.EditText"
        const val MENTION_CAPTURE_TAIL_MS = 3_000L
        const val DEFAULT_TIMEOUT_MS = 15_000L
        const val STARTUP_TIMEOUT_MS = 30_000L
        const val NETWORK_STATE_TIMEOUT_MS = 45_000L
        const val NOTIFICATION_ROUTE_TIMEOUT_MS = 10_000L
        const val NOTIFICATION_ROUTE_DIAGNOSTIC_TIMEOUT_MS = 15_000L
        const val FIXTURE_DELIVERY_TIMEOUT_MS = 300_000L
        const val FIXTURE_POLL_INTERVAL_MS = 2_000L
        const val FIXTURE_LOG_TAG = "NotificationRouteBenchmark"
        const val MAX_REPORTED_TEXTS = 40
        const val NOTIFICATION_SEARCH_TIMEOUT_MS = 45_000L
        const val NOTIFICATION_PROBE_TIMEOUT_MS = 600L
        const val MAX_SHADE_SCROLLS = 40
        const val SHADE_SCROLL_STEPS = 12
        const val SHADE_EXPAND_BUTTON_ID = "android:id/expand_button"
        const val SHADE_APP_NAME_ID = "android:id/app_name_text"
        const val BUNDLE_APP_NAME_PREFIX = "White Noise"
        const val SHADE_HEADER_ROW_TOLERANCE_PX = 60
        const val SHADE_FOOTER_ID = "com.android.systemui:id/dismiss_text"
        const val SYSTEM_UI_PACKAGE = "com.android.systemui"
        const val PROCESS_EXIT_TIMEOUT_MS = 5_000L
        const val PROCESS_KILL_RETRY_MS = 50L
        const val ANDROID_PER_USER_UID_RANGE = 100_000
        const val SURFACE_MARKER_TAG = "WNBenchMarker"
        const val APP_LOCKED_TITLE = "White Noise is locked"
        const val SETTINGS_SCROLL_STEPS = 12
        const val MAX_CHAT_LIST_UNWIND_STEPS = 6
        const val NAVIGATION_SETTLE_TIMEOUT_MS = 2_000L
        const val INPUT_METHOD_POLL_INTERVAL_MS = 100L
        const val SETTINGS_TRANSITION_TIMEOUT_MS = 5_000L
        const val SELECTOR_POLL_INTERVAL_MS = 50L
        const val CONVERSATION_SCROLL_PASSES = 4
        const val CONVERSATION_SCROLL_STEPS = 20
        const val FLING_STEPS = 8
        const val FLING_SETTLE_MS = 900L
        const val FLING_EDGE_NUMERATOR = 3
        const val FLING_EDGE_DENOMINATOR = 20
        const val CHAT_LIST_SCROLL_PASSES = 4
        const val CHAT_LIST_SCROLL_STEPS = 20
        const val ANDROID_SETTINGS_PACKAGE = "com.android.settings"
        const val CHATS_SWITCH_PROFILE_TAG = "chats.switchProfile"
        const val CHAT_INFO_LIST_TAG = "chat_info.list"
        const val CHAT_INFO_ALL_MEMBERS_TAG = "chat_info.all_members"
        const val CHAT_INFO_MEMBERS_SCREEN_TAG = "chat_info.members_screen"
        const val SETTINGS_LIST_TAG = "settings.list"
        const val NOTIFICATIONS_ROW_TEXT = "Notifications"
        const val SETTINGS_SHEET_ROW_TEXT = "Settings"
        const val NOTIFICATION_DELIVERY_CHOICES_TAG = "notification-delivery.choices"
        const val CONVERSATION_SETTINGS_LOG_TAG = "ConversationSettings"
        val APP_DISPATCH_LOG_REGEX =
            Regex("operation_id=(\\d+) stage=start_activity duration_ms=(\\d+) outcome=ok")
    }
}

private data class ConversationSettingsLaunchRecord(
    val operationId: Long,
    val durationMs: Long,
    val preparationSucceeded: Boolean,
)
