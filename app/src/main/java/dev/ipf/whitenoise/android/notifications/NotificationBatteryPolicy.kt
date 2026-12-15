package dev.ipf.whitenoise.android.notifications

import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** User-visible background battery policy states exposed by Android. */
internal enum class NotificationBatteryPolicy {
    Optimized,
    Unrestricted,
    Restricted,
    Unknown,
}

/** Resolves policy precedence without initiating work or requesting an exemption. */
internal fun notificationBatteryPolicy(
    backgroundRestricted: Boolean?,
    ignoringBatteryOptimizations: Boolean?,
): NotificationBatteryPolicy =
    when {
        backgroundRestricted == true -> NotificationBatteryPolicy.Restricted
        ignoringBatteryOptimizations == true -> NotificationBatteryPolicy.Unrestricted
        ignoringBatteryOptimizations == false -> NotificationBatteryPolicy.Optimized
        else -> NotificationBatteryPolicy.Unknown
    }

/** Reads live system policy only when the settings surface is resumed. */
internal fun readNotificationBatteryPolicy(context: Context): NotificationBatteryPolicy {
    val activityManager = context.getSystemService(ActivityManager::class.java)
    val powerManager = context.getSystemService(PowerManager::class.java)
    return notificationBatteryPolicy(
        backgroundRestricted = activityManager?.isBackgroundRestricted,
        ignoringBatteryOptimizations = powerManager?.isIgnoringBatteryOptimizations(context.packageName),
    )
}

/** Opens a user-initiated app battery settings surface, falling back to app details. */
internal fun openNotificationBatterySettings(context: Context): Boolean {
    val packageUri = Uri.parse("package:${context.packageName}")
    val appBatteryIntent =
        Intent(ACTION_APP_BATTERY_SETTINGS, packageUri)
            .putExtra(Intent.EXTRA_PACKAGE_NAME, context.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    if (startSettingsActivity(context, appBatteryIntent)) return true
    return startSettingsActivity(
        context,
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    )
}

/** Returns false when Android cannot resolve or permit the requested settings surface. */
private fun startSettingsActivity(
    context: Context,
    intent: Intent,
): Boolean =
    try {
        context.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }

private const val ACTION_APP_BATTERY_SETTINGS = "android.settings.APP_BATTERY_SETTINGS"

/**
 * Publishes the battery policy from one of two refresh paths. The settings screen reads it on its own thread so its
 * next frame shows the live value; app resume reads it on [readDispatcher], keeping two binder calls off Main. A
 * refresh of either kind that starts later wins, so a slow background read cannot overwrite a newer value.
 *
 * Every call and every publication runs on [scope]'s thread, which owns the revision counter.
 */
internal class NotificationBatteryPolicyRefresh(
    private val scope: CoroutineScope,
    private val readDispatcher: CoroutineDispatcher,
    private val read: () -> NotificationBatteryPolicy,
    private val publish: (NotificationBatteryPolicy) -> Unit,
) {
    private var revision = 0L

    /** Reads and publishes before returning. */
    fun refreshNow() {
        revision += 1
        publish(read())
    }

    /** Reads off the caller's thread and publishes only if no refresh started since. */
    fun refreshInBackground() {
        val started = ++revision
        scope.launch {
            val policy = withContext(readDispatcher) { read() }
            if (started == revision) publish(policy)
        }
    }
}

/** A stale write refusal must never trigger platform-failure cancellation or retry. */
internal enum class NotificationCardWriteResult { WRITTEN, REFUSED, FAILED }

/** A bounded platform settling window, never a store of messages or a source for replay. */
internal object NotificationGroupWriteVisibility {
    private const val SETTLE_WINDOW_MS = 1_000L
    private var application: Context? = null
    private var lastChildWrite: Long? = null

    /** Called under the group mutation gate, after Android accepts a child write. */
    fun childWritten(context: Context) {
        application = context.applicationContext
        lastChildWrite = SystemClock.elapsedRealtime()
    }

    /** Empty OS snapshots cannot authorize a cascading summary cancel during this window. */
    fun remainingMillis(context: Context): Long {
        val writtenAt = lastChildWrite?.takeIf { application === context.applicationContext } ?: return 0L
        return (SETTLE_WINDOW_MS - (SystemClock.elapsedRealtime() - writtenAt)).coerceAtLeast(0L)
    }
}

/** Posts landing this long after native catch-up settled still belong to its cohort, they were already in flight. */
internal const val NOTIFICATION_CATCH_UP_TAIL_MS = 5_000L

/** A catch-up open longer than this stops owning first posts, so a hung reconnect cannot silence the phone. */
internal const val NOTIFICATION_CATCH_UP_MAX_OPEN_MS = 2L * 60L * 1_000L

/**
 * The app-owned boundary of one bounded catch-up cohort (#1579). The catch-up coordinator opens it when
 * native catch-up work starts and closes it when that work settles, so every notification the engine
 * emits while a backlog drains, plus a short tail for posts already in flight, shares one generation.
 * Consecutive catch-ups that overlap the tail extend the same cohort. Nothing here inspects a message:
 * the boundary is the app's own catch-up call, not a guess from a timestamp.
 */
class NotificationCatchUpWindow(
    private val tailMs: Long = NOTIFICATION_CATCH_UP_TAIL_MS,
    private val maxOpenMs: Long = NOTIFICATION_CATCH_UP_MAX_OPEN_MS,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) {
    private val lock = Any()
    private var generation = 0L
    private var openedAtMs: Long? = null
    private var closedAtMs: Long? = null

    /** Native catch-up work started: a cohort begins, unless one is still current, which it then extends. */
    fun open() {
        synchronized(lock) {
            val now = clock()
            if (currentGenerationLocked(now) == null) generation += 1L
            openedAtMs = now
            closedAtMs = null
        }
    }

    /**
     * Native catch-up work settled, successfully or not: the cohort stays current for the tail only.
     * A catch-up that already ran past the cap gets no tail, its cohort was released while it hung.
     */
    fun close() {
        synchronized(lock) {
            val opened = openedAtMs ?: return
            val now = clock()
            openedAtMs = null
            closedAtMs = now.takeIf { now - opened <= maxOpenMs }
        }
    }

    /** The generation of the cohort a first post made now belongs to, or null between cohorts. */
    fun currentGeneration(): Long? = synchronized(lock) { currentGenerationLocked(clock()) }

    private fun currentGenerationLocked(nowMs: Long): Long? {
        val opened = openedAtMs
        val closed = closedAtMs
        val inside =
            when {
                opened != null -> nowMs - opened <= maxOpenMs
                closed != null -> nowMs - closed <= tailMs
                else -> false
            }
        return generation.takeIf { inside }
    }
}
