package dev.ipf.whitenoise.android.notifications

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference

private data class BackgroundConnectionWriteIntent(
    val generation: Long,
    val enabled: Boolean,
)

object BackgroundConnectionPreferences {
    private const val PREFERENCES_NAME = "whitenoise"
    private const val KEY_ENABLED = "background_connection_enabled"
    private const val KEY_REPLACES_PUSH = "background_connection_replaces_push"
    private val writeIntentLock = Any()
    private val latestWrite = AtomicReference(BackgroundConnectionWriteIntent(0L, true))

    fun isEnabled(context: Context): Boolean = preferences(context).getBoolean(KEY_ENABLED, true)

    /** True while the connection only stands in for Push, which the user chose and which stopped working (#6352). */
    fun replacesPush(context: Context): Boolean = preferences(context).getBoolean(KEY_REPLACES_PUSH, false)

    /** Records whether the connection stands in for Push. Choosing it in settings records false. */
    fun setReplacesPush(
        context: Context,
        replacesPush: Boolean,
    ) = preferences(context).edit().putBoolean(KEY_REPLACES_PUSH, replacesPush).apply()

    fun setEnabled(
        context: Context,
        enabled: Boolean,
    ) {
        val target = preferences(context)
        synchronized(writeIntentLock) {
            recordWriteIntent(enabled)
            target.edit().putBoolean(KEY_ENABLED, enabled).apply()
        }
    }

    @SuppressLint("ApplySharedPref")
    fun setEnabledDurably(
        context: Context,
        enabled: Boolean,
    ): Boolean {
        val target = preferences(context)
        synchronized(writeIntentLock) { recordWriteIntent(enabled) }
        return target.edit().putBoolean(KEY_ENABLED, enabled).commit()
    }

    @SuppressLint("ApplySharedPref")
    internal fun setEnabledDurablyIf(
        context: Context,
        enabled: Boolean,
        isStillDesired: () -> Boolean,
    ): Boolean {
        val target = preferences(context)
        val writeBeforeRead = latestWrite.get()
        val loadedValue = target.getBoolean(KEY_ENABLED, true)
        val (priorValue, priorWrite) =
            synchronized(writeIntentLock) {
                val currentWrite = latestWrite.get()
                val value = if (currentWrite == writeBeforeRead) loadedValue else target.getBoolean(KEY_ENABLED, true)
                value to currentWrite
            }
        return if (!isStillDesired()) {
            false
        } else {
            val committed = target.edit().putBoolean(KEY_ENABLED, enabled).commit()
            if (isStillDesired()) {
                committed
            } else {
                check(restoreLatestWrite(target, priorValue, priorWrite)) {
                    "Could not restore a superseding background-connection preference"
                }
                false
            }
        }
    }

    private fun recordWriteIntent(enabled: Boolean) {
        latestWrite.updateAndGet { prev ->
            val next = if (prev.generation == Long.MAX_VALUE) 1L else prev.generation + 1L
            BackgroundConnectionWriteIntent(next, enabled)
        }
    }

    @SuppressLint("ApplySharedPref")
    private fun restoreLatestWrite(
        target: SharedPreferences,
        priorValue: Boolean,
        priorWrite: BackgroundConnectionWriteIntent,
    ): Boolean {
        var observedWrite = latestWrite.get()
        var value = if (observedWrite.generation == priorWrite.generation) priorValue else observedWrite.enabled
        while (true) {
            if (!target.edit().putBoolean(KEY_ENABLED, value).commit()) return false
            val currentWrite = latestWrite.get()
            if (currentWrite == observedWrite) return true
            observedWrite = currentWrite
            value = currentWrite.enabled
        }
    }

    private fun preferences(context: Context): SharedPreferences {
        val app = context.applicationContext
        return app.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
    }
}

/** Reads the saved Keep Connected choice without blocking Main. */
internal suspend fun backgroundConnectionEnabledOffMain(context: Context): Boolean =
    withContext(Dispatchers.IO) {
        BackgroundConnectionPreferences.isEnabled(context)
    }
