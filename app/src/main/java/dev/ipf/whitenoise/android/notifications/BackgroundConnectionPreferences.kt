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
    private const val KEY_REPLACED_PUSH_ACCOUNTS = "background_connection_replaced_push_accounts"
    private val writeIntentLock = Any()
    private val latestWrite = AtomicReference(BackgroundConnectionWriteIntent(0L, true))

    // Every change of the remembered Push accounts reads and writes them while holding this lock, so no write can
    // land between another one's read and write and bring back accounts that a newer choice cleared (#6352).
    private val replacedPushLock = Any()

    fun isEnabled(context: Context): Boolean = preferences(context).getBoolean(KEY_ENABLED, true)

    /**
     * The accounts that were on Push when it stopped working and the connection took over (#6352). Returns a copy,
     * because the preferences file owns the stored set.
     */
    fun replacedPushAccounts(context: Context): Set<String> {
        val stored = preferences(context).getStringSet(KEY_REPLACED_PUSH_ACCOUNTS, null)
        return stored.orEmpty().toSet()
    }

    /** Records the accounts whose Push the connection stands in for. A connection the user chose has none. */
    fun setReplacedPushAccounts(
        context: Context,
        accountRefs: Set<String>,
    ) = updateReplacedPushAccounts(context) { accountRefs }

    /** Forgets the accounts that left the device, in one step with the read, so it never undoes a newer choice. */
    fun removeAccounts(
        context: Context,
        remove: (String) -> Boolean,
    ) = updateReplacedPushAccounts(context) { replaced -> replaced.filterNotTo(mutableSetOf(), remove) }

    /**
     * Replaces the remembered accounts with [update] of the current ones as one step. Every write goes through here,
     * so no other write lands between this read and this write. [update] runs under the lock: keep it short, and
     * check there whether the write is still wanted.
     */
    internal fun updateReplacedPushAccounts(
        context: Context,
        update: (Set<String>) -> Set<String>,
    ) {
        synchronized(replacedPushLock) {
            val replaced = replacedPushAccounts(context)
            val next = update(replaced).toSet()
            if (next != replaced) {
                preferences(context).edit().putStringSet(KEY_REPLACED_PUSH_ACCOUNTS, next.ifEmpty { null }).apply()
            }
        }
    }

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
