package dev.ipf.whitenoise.android.notifications

import android.app.Service
import dev.ipf.whitenoise.android.state.postBeforeNotificationEnrichment
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

private const val CONTENT_SLICE = "AppStateNotificationContent.kt"

/**
 * Push-wake wiring in the foreground service and AppState that no behavior test reaches yet. Start decisions are
 * owned by ForegroundStartDecisionTest and NotificationRuntimeBootstrapDecisionTest, durable wake recording by
 * PushWakeRecoveryCoordinatorTest, the drain waiter by NotificationPushDrainTest, marker acknowledgement by
 * NotificationPushWakeCatchUpTest and first-post ordering by NotificationStartupOrderingTest.
 */
class NotificationPushWakeDrainCoverageTest {
    /** A push-wake start runs the drain-awaiting attempt while the bootstrap holds the wake lock. */
    @Test
    fun pushWakeStartHoldsTheWakeLockAcrossTheDrainAwaitingAttempt() {
        val service = serviceFunctionBody("startNotificationRuntimeForTrigger")
        assertTrue(
            "push wake starts must await one notification drain before releasing their wakelock",
            "trigger == ForegroundStartTrigger.PushWake" in service &&
                "appState.runPushWakeRecoveryAttempt()" in service &&
                "appState.ensureNotificationRuntimeStarted()" in service,
        )
        val source = serviceSource().readText()
        val attemptStart = source.indexOf("private suspend fun superviseRuntimeAttempt(")
        require(attemptStart >= 0) { "Missing superviseRuntimeAttempt" }
        val attemptEnd = source.indexOf("private suspend fun drainPendingNativePushRegistrationSync(", attemptStart)
        require(attemptEnd > attemptStart) { "Missing function after superviseRuntimeAttempt" }
        assertTrue(
            "bootstrap branch must call the drain-aware runtime start before releasing the wake lock",
            Regex(
                """val\s+wakeLock\s*=\s*acquirePushWakeLockIfNeeded\(trigger\).*""" +
                    """startNotificationRuntimeForTrigger\(appState,\s*trigger\).*""" +
                    """finally\s*\{\s*releaseWakeLock\(wakeLock\)""",
                RegexOption.DOT_MATCHES_ALL,
            ).containsMatchIn(source.substring(attemptStart, attemptEnd)),
        )
    }

    /** The push wake lock outlasts the drain, bootstrap and native-push sync budgets together. */
    @Test
    fun pushWakeLockTimeoutCoversDrainBootstrapAndNativePushSyncBudgets() {
        assertEquals(30_000L, pushWakeLockTimeoutMs())
        assertEquals(
            35_000L,
            pushWakeLockTimeoutMs(
                pushDrainTimeoutMs = 10_000L,
                bootstrapBudgetMs = 5_000L,
                nativePushSyncBudgetMs = 20_000L,
            ),
        )
    }

    /** Processing a notification update signals the AppState push-wake drain. */
    @Test
    fun notificationUpdateProcessingSignalsThePushDrain() {
        assertTrue(
            "notification update processing must signal push-wake drain completion",
            "signalNotificationDrain()" in appStateFunctionBody("schedulePostNotificationMaintenance") &&
                "notificationDrainSignals.tryEmit(notificationDrainSequence.incrementAndGet())" in
                notificationContentSource(),
        )
    }

    /** The first post is written before optional enrichment is scheduled, and enrichment finishes after it. */
    @Test
    fun firstNotificationPostsBeforeOptionalEnrichmentIsScheduled() =
        runTest {
            val calls = mutableListOf<String>()
            var pendingResolver: (suspend () -> Unit)? = null

            val posted =
                postBeforeNotificationEnrichment(
                    post = {
                        calls += "post"
                        true
                    },
                    scheduleEnrichment = {
                        calls += "schedule-enrichment"
                        pendingResolver = { calls += "resolver-finished" }
                    },
                )

            assertTrue(posted)
            assertEquals(listOf("post", "schedule-enrichment"), calls)
            checkNotNull(pendingResolver).invoke()
            assertEquals(listOf("post", "schedule-enrichment", "resolver-finished"), calls)
        }

    /** A rejected first post schedules no enrichment. */
    @Test
    fun rejectedInitialPostDoesNotScheduleEnrichment() =
        runTest {
            var scheduled = false

            val posted =
                postBeforeNotificationEnrichment(
                    post = { false },
                    scheduleEnrichment = {
                        scheduled = true
                    },
                )

            assertEquals(false, posted)
            assertEquals(false, scheduled)
        }

    /** One service run owns one bootstrap: a duplicate start folds its push wake into the running one. */
    @Test
    fun duplicateStartsShareOneBootstrapOwner() {
        val onStart = serviceFunctionBody("onStartCommand")
        assertEquals(
            "only the BootstrapAndKeep branch may launch a service-owned bootstrap",
            1,
            Regex("serviceScope\\.launch").findAll(onStart).count(),
        )
        assertTrue(
            "queued push wakes must be folded into the active bootstrap instead of launching waiters",
            "pendingPushWakeGeneration" in onStart && "KeepRunningExistingBootstrap" in onStart,
        )
    }

    /** A warm PushWake keeps START_STICKY while it owns the wake; only NativePushSync uses START_NOT_STICKY. */
    @Test
    fun warmPushWakeKeepsStickyRestartWhileNativePushSyncUsesNotSticky() {
        val onStart = serviceFunctionBody("onStartCommand")
        assertTrue(
            "onStartCommand must delegate its restart mode to foregroundStartReturnMode",
            "return foregroundStartReturnMode(" in onStart,
        )
        assertEquals(
            "warm PushWake must stay START_STICKY so process death mid-drain still triggers recovery",
            Service.START_STICKY,
            foregroundStartReturnMode(
                syncNativePushRegistrationRequested = false,
                trigger = ForegroundStartTrigger.PushWake,
                pendingUserOwnedStart = false,
                backgroundConnectionEnabled = false,
            ),
        )
        assertEquals(
            "native-push sync one-shot may use START_NOT_STICKY when Keep Connected is off",
            Service.START_NOT_STICKY,
            foregroundStartReturnMode(
                syncNativePushRegistrationRequested = true,
                trigger = ForegroundStartTrigger.SystemWake,
                pendingUserOwnedStart = false,
                backgroundConnectionEnabled = false,
            ),
        )
    }

    /** A rejected foreground push-wake start releases its connection and schedules durable catch-up off main. */
    @Test
    fun rejectedForegroundServicePushWakeSchedulesDurableCatchUp() {
        val onStart = serviceFunctionBody("onStartCommand")
        val recordAfterStop = serviceFunctionBody("recordPendingPushWakeCatchUpAfterStop")
        assertTrue(
            "onStartCommand must release connection synchronously before scheduling durable catch-up",
            "foreground.releaseConnection(startId)" in onStart &&
                "recordPendingPushWakeCatchUpAfterStop()" in onStart &&
                "recordPendingPushWakeCatchUp(applicationContext)" !in onStart,
        )
        assertTrue(
            "rejected push-wake starts must schedule their persisted marker off-main on the application scope",
            "applicationScope.launch(Dispatchers.IO)" in recordAfterStop &&
                "PushWakeRecoveryScheduler.schedule(applicationContext)" in recordAfterStop,
        )
    }

    /** The independent drain defers to network recovery and its exhausted circuit, and runs single-flight. */
    @Test
    fun independentDrainDefersToNetworkRecovery() {
        val appState = appStateSource().readText()
        val pushWakeRecovery = pushWakeRecoverySource().readText()
        val schedule = pushWakeRecovery.kotlinFunctionBody("schedulePendingPushWakeCatchUpDrain")
        assertTrue(
            "connectivity callbacks must defer push-wake drain while reconnect owns receiver readiness",
            "host.networkRecoveryActive" in schedule &&
                "notificationPushWakeRecoveryCircuit.allowsIndependentDrain" in schedule &&
                "notificationPushWakeRecoveryCircuit.claimIndependentDrain" in schedule &&
                "pushWakeCatchUpDrainJob.startIfInactive" in schedule,
        )
        assertTrue(
            "recovery attempts, exhaustion and completion reach the push-wake drain for their exact generation",
            "pushWakeRecovery.noteNetworkRecoveryAttempt(networkGeneration)" in appState &&
                "notificationPushWakeRecoveryCircuit.noteRecoveryAttempt" in pushWakeRecovery &&
                "pushWakeRecovery.noteNetworkRecoveryExhausted(networkGeneration)" in appState &&
                "notificationPushWakeRecoveryCircuit.noteRecoveryExhausted" in pushWakeRecovery &&
                "onDrainCompleted = { pushWakeRecovery.schedulePendingPushWakeCatchUpDrain() }" in appState,
        )
    }

    private fun serviceFunctionBody(name: String): String = serviceSource().readText().kotlinFunctionBody(name)

    /** Reads the named function from AppState or its notification content slice. */
    private fun appStateFunctionBody(functionName: String): String =
        (appStateSource().readText() + notificationContentSource()).kotlinFunctionBody(functionName)

    private fun notificationContentSource(): String = File(appStateSource().parentFile, CONTENT_SLICE).readText()

    private fun serviceSource(): File =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/notifications/NotificationStreamForegroundService.kt"),
            File("app/src/main/java/dev/ipf/whitenoise/android/notifications/NotificationStreamForegroundService.kt"),
        ).firstOrNull { it.exists() }
            ?: error("Missing NotificationStreamForegroundService.kt source file")

    private fun appStateSource(): File =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/state/AppState.kt"),
            File("app/src/main/java/dev/ipf/whitenoise/android/state/AppState.kt"),
        ).firstOrNull { it.exists() }
            ?: error("Missing AppState.kt source file")

    private fun pushWakeRecoverySource(): File =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/state/PushWakeRecoveryController.kt"),
            File("app/src/main/java/dev/ipf/whitenoise/android/state/PushWakeRecoveryController.kt"),
        ).firstOrNull { it.exists() }
            ?: error("Missing PushWakeRecoveryController.kt source file")

    private fun String.kotlinFunctionBody(functionName: String): String {
        val start =
            Regex("""\bfun\s+(?:\w+\.)?${Regex.escape(functionName)}\s*\(""")
                .find(this)
                ?.range
                ?.first
                ?: error("Missing function $functionName")
        val braceStart = indexOf('{', start)
        require(braceStart >= 0) { "Missing body for $functionName" }
        return kotlinBlockFrom(braceStart, "function $functionName")
    }

    private fun String.kotlinBlockFrom(
        openBrace: Int,
        description: String,
    ): String {
        require(getOrNull(openBrace) == '{') { "Missing opening brace for $description" }

        var depth = 0
        var index = openBrace
        var inLineComment = false
        var blockCommentDepth = 0
        var inString = false
        var inTripleString = false
        var inChar = false

        while (index < length) {
            val current = this[index]
            val next = getOrNull(index + 1)
            when {
                inLineComment -> {
                    if (current == '\n' || current == '\r') inLineComment = false
                    index += 1
                }
                blockCommentDepth > 0 -> {
                    when {
                        current == '/' && next == '*' -> {
                            blockCommentDepth += 1
                            index += 2
                        }
                        current == '*' && next == '/' -> {
                            blockCommentDepth -= 1
                            index += 2
                        }
                        else -> index += 1
                    }
                }
                inTripleString -> {
                    if (startsWith("\"\"\"", index)) {
                        inTripleString = false
                        index += 3
                    } else {
                        index += 1
                    }
                }
                inString -> {
                    when (current) {
                        '\\' -> index += 2
                        '"' -> {
                            inString = false
                            index += 1
                        }
                        else -> index += 1
                    }
                }
                inChar -> {
                    when (current) {
                        '\\' -> index += 2
                        '\'' -> {
                            inChar = false
                            index += 1
                        }
                        else -> index += 1
                    }
                }
                else -> {
                    when {
                        current == '/' && next == '/' -> {
                            inLineComment = true
                            index += 2
                        }
                        current == '/' && next == '*' -> {
                            blockCommentDepth = 1
                            index += 2
                        }
                        startsWith("\"\"\"", index) -> {
                            inTripleString = true
                            index += 3
                        }
                        current == '"' -> {
                            inString = true
                            index += 1
                        }
                        current == '\'' -> {
                            inChar = true
                            index += 1
                        }
                        current == '{' -> {
                            depth += 1
                            index += 1
                        }
                        current == '}' -> {
                            depth -= 1
                            index += 1
                            if (depth == 0) return substring(openBrace, index)
                        }
                        else -> index += 1
                    }
                }
            }
        }

        error("Unterminated block for $description")
    }
}
