package dev.ipf.whitenoise.android.state

import android.os.SystemClock
import android.util.Log
import androidx.tracing.Trace
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.diagnostics.PerformanceTrigger
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Time from a foreground start to the first input the UI accepted (#3780).
 *
 * [WarmResumeTrace] opens one async section per foreground. Call [firstAcceptedInput]
 * from a handler the input reached past every motion and lock gate, even if the
 * action it requests is then declined; later inputs in that foreground are ignored.
 * A stop or a newer foreground closes a section that saw no input.
 */
internal object WarmResumeInputTrace {
    private val nextCookie = AtomicInteger()
    private var pending: PendingInput? = null

    @Synchronized
    fun foregroundStarted(
        activityToken: Int,
        foregroundEpoch: Int,
    ) {
        if (pending?.matches(activityToken, foregroundEpoch) == true) return
        complete()
        val cookie = nextCookie.incrementAndGet()
        pending = PendingInput(activityToken, foregroundEpoch, cookie)
        Trace.beginAsyncSection(FIRST_ACCEPTED_INPUT_TRACE, cookie)
    }

    @Synchronized
    fun foregroundStopped(
        activityToken: Int,
        foregroundEpoch: Int,
    ) {
        if (pending?.matches(activityToken, foregroundEpoch) == true) complete()
    }

    @Synchronized
    fun firstAcceptedInput(surface: WarmResumeRenderedSurface) {
        val accepted = complete() ?: return
        if (!BuildConfig.DEBUG && !BuildConfig.ENABLE_PERFORMANCE_TEST_SELECTORS) return
        Log.i(
            "WNWarmResume",
            "activity=${accepted.activityToken} event=first-accepted-input epoch=${accepted.foregroundEpoch} " +
                "surface=${surface.name.lowercase()} uptime_ms=${SystemClock.uptimeMillis()}",
        )
    }

    private fun complete(): PendingInput? =
        pending?.also {
            Trace.endAsyncSection(FIRST_ACCEPTED_INPUT_TRACE, it.cookie)
            pending = null
        }

    private data class PendingInput(
        val activityToken: Int,
        val foregroundEpoch: Int,
        val cookie: Int,
    ) {
        fun matches(
            activityToken: Int,
            foregroundEpoch: Int,
        ): Boolean = this.activityToken == activityToken && this.foregroundEpoch == foregroundEpoch
    }

    private const val FIRST_ACCEPTED_INPUT_TRACE = "WhiteNoise.warmResume.firstAcceptedInput"
}

/** Fixed trace names for Android recovery resource measurements. */
internal object RecoveryTraceSection {
    private const val PREFIX = "WhiteNoise.recovery."

    const val NETWORK_RECOVERY_ATTEMPT = PREFIX + "network-attempt"
    const val PUSH_WAKE_LOCK = PREFIX + "push-wake-lock"

    /** Maps a closed trigger to its fixed catch-up section name. */
    fun catchUp(trigger: PerformanceTrigger): String =
        when (trigger) {
            PerformanceTrigger.FOREGROUND -> PREFIX + "catchUp.foreground"
            PerformanceTrigger.NETWORK_RECONNECT -> PREFIX + "catchUp.network-reconnect"
            PerformanceTrigger.PUSH_WAKE -> PREFIX + "catchUp.push-wake"
            PerformanceTrigger.CHAT_LIST_READINESS -> PREFIX + "catchUp.chat-list-readiness"
            PerformanceTrigger.EXPLICIT -> PREFIX + "catchUp.explicit"
        }
}

/** Opaque ownership token; its cookie never appears in a trace label. */
internal class RecoveryTraceToken(
    internal val sectionName: String,
    internal val cookie: Int,
) {
    private val open = AtomicBoolean(true)

    /** Grants exactly one caller ownership of the async-section close. */
    internal fun claimEnd(): Boolean = open.compareAndSet(true, false)
}

/** Privacy-safe async slices around recovery work that can cross coroutine threads. */
internal object RecoveryTrace {
    private const val NETWORK_ATTEMPT_SECTION = RecoveryTraceSection.NETWORK_RECOVERY_ATTEMPT
    private val cookieCounter = AtomicInteger()

    /** Measures one native catch-up execution under its fixed trigger class. */
    suspend fun <T> catchUp(
        trigger: PerformanceTrigger,
        block: suspend () -> T,
    ): T = trace(RecoveryTraceSection.catchUp(trigger), block)

    /** Measures one bounded network-recovery attempt. */
    suspend fun <T> networkRecoveryAttempt(block: suspend () -> T): T = trace(NETWORK_ATTEMPT_SECTION, block)

    /** Starts a slice only after a push wake lock was acquired. */
    fun beginPushWakeLock(): RecoveryTraceToken? = begin(RecoveryTraceSection.PUSH_WAKE_LOCK)

    /** Closes the exact push-wake-lock slice returned by [beginPushWakeLock]. */
    fun endPushWakeLock(token: RecoveryTraceToken?) = end(token)

    /** Runs [block] inside an async slice when system tracing is enabled. */
    private suspend fun <T> trace(
        sectionName: String,
        block: suspend () -> T,
    ): T {
        val token = begin(sectionName)
        return try {
            block()
        } finally {
            end(token)
        }
    }

    /** Opens a fixed-name async slice without allocating an identifier label. */
    private fun begin(sectionName: String): RecoveryTraceToken? {
        if (!runCatching(Trace::isEnabled).getOrDefault(false)) return null
        val cookie =
            cookieCounter.updateAndGet { current ->
                if (current == Int.MAX_VALUE) 1 else current + 1
            }
        return runCatching {
            Trace.beginAsyncSection(sectionName, cookie)
            RecoveryTraceToken(sectionName, cookie)
        }.getOrNull()
    }

    /** Closes an owned async slice; a disabled trace has no token and is a no-op. */
    private fun end(token: RecoveryTraceToken?) {
        if (token?.claimEnd() != true) return
        runCatching { Trace.endAsyncSection(token.sectionName, token.cookie) }
    }
}

/**
 * Section names for the cold-start stages, mirroring
 * [dev.ipf.whitenoise.android.notifications.NotificationRouteTraceSection].
 *
 * `StartupBenchmark` measures how long a cold start takes but could not say
 * which stage moved, because the stage timings existed only as logcat lines
 * and Macrobenchmark reads trace sections. These names give each stage a slice
 * a `TraceSectionMetric` can attribute. The benchmark module repeats the
 * strings by convention, the same way it repeats the notification-route names.
 *
 * A stage name never carries account, group, or message identity — it is one
 * of the fixed constants below.
 */
internal object StartupStageTraceSection {
    private const val PREFIX = "WhiteNoise.startup."

    const val CLIENT_CONSTRUCTION = PREFIX + "client-construction"
    const val PRIVACY_RUNTIME_CONFIGURATION = PREFIX + "privacy-runtime-configuration"
    const val MARMOT_START = PREFIX + "marmot-start"
    const val NOTIFICATION_PLATFORM_SETUP = PREFIX + "notification-platform-setup"
    const val NOTIFICATION_PRIVACY_SETUP = PREFIX + "notification-privacy-setup"
    const val ACCOUNT_REFRESH = PREFIX + "account-refresh"
    const val ACCOUNT_ACTIVATION = PREFIX + "account-activation"
    const val DRAFT_RECONCILIATION = PREFIX + "draft-reconciliation"
    const val EXTERNAL_SIGNER_REGISTRATION = PREFIX + "external-signer-registration"
    const val UNREAD_AGGREGATE_REFRESH = PREFIX + "unread-aggregate-refresh"
    const val FAILED_RUNTIME_CLOSE = PREFIX + "failed-runtime-close"

    /** The section a stage name maps to, or null for a stage with no reserved name. */
    fun sectionFor(stage: String): String? = SECTIONS[stage]

    private val SECTIONS =
        listOf(
            CLIENT_CONSTRUCTION,
            PRIVACY_RUNTIME_CONFIGURATION,
            MARMOT_START,
            NOTIFICATION_PLATFORM_SETUP,
            NOTIFICATION_PRIVACY_SETUP,
            ACCOUNT_REFRESH,
            ACCOUNT_ACTIVATION,
            DRAFT_RECONCILIATION,
            EXTERNAL_SIGNER_REGISTRATION,
            UNREAD_AGGREGATE_REFRESH,
            FAILED_RUNTIME_CLOSE,
        ).associateBy { it.removePrefix(PREFIX) }
}

/**
 * Async trace slices for the bootstrap stages.
 *
 * Async rather than nested: a stage can suspend across dispatcher hops, and
 * stages nest (`marmot-start` runs inside the runtime open that
 * `client-construction` began), so a begin and end pair on one thread would
 * not describe them. Every call is guarded by [Trace.isEnabled] so an
 * untraced process does no work beyond that check.
 */
internal object StartupStageTrace {
    private val cookies = AtomicInteger()

    /**
     * Runs [block] inside the stage's trace slice, then reports how long it
     * took to [onFinished] — including when the block throws or is cancelled,
     * so a failed bootstrap still records where it stopped.
     */
    suspend fun <T> trace(
        stage: String,
        block: suspend () -> T,
        onFinished: (durationMs: Long) -> Unit,
    ): T {
        val startedAtMs = SystemClock.elapsedRealtime()
        val section = StartupStageTraceSection.sectionFor(stage)?.takeIf { Trace.isEnabled() }
        val cookie = section?.let { cookies.incrementAndGet() }
        if (section != null && cookie != null) Trace.beginAsyncSection(section, cookie)
        return try {
            block()
        } finally {
            if (section != null && cookie != null) Trace.endAsyncSection(section, cookie)
            onFinished(SystemClock.elapsedRealtime() - startedAtMs)
        }
    }
}
