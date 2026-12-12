package dev.ipf.whitenoise.android.notifications

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.SharedPreferences.OnSharedPreferenceChangeListener
import java.util.concurrent.atomic.AtomicInteger

/**
 * Thread-safe in-memory [SharedPreferences] for JVM and Robolectric notification store tests.
 *
 * Models Android's memory-first commit contract by default: a failed [SharedPreferences.Editor.commit]
 * updates in-memory reads without advancing the durable [disk] snapshot, so [restart] drops unacknowledged
 * edits. Set [mutateMemoryOnCommitFailure] to `false` to model an unapplied failed commit instead.
 *
 * [getStringSet] intentionally returns the live backing set (Android's documented sharing behavior) so
 * callers' defensive-copy tests genuinely exercise copying. Typed getters throw [ClassCastException] on
 * stored type mismatches, matching platform `SharedPreferencesImpl`.
 */
internal class InMemorySharedPreferences(
    commitResults: Iterable<Boolean> = emptyList(),
    var failCommits: Boolean = false,
    var failNextCommit: Boolean = false,
    var mutateMemoryOnCommitFailure: Boolean = true,
) : SharedPreferences {
    constructor(
        firstCommitResult: Boolean,
        vararg remainingCommitResults: Boolean,
    ) : this(listOf(firstCommitResult) + remainingCommitResults.asList())

    private val lock = Any()
    private val memory = LinkedHashMap<String, Any>()
    private var disk = LinkedHashMap<String, Any>()
    private val queuedCommitResults = ArrayDeque<Boolean>().apply { commitResults.forEach(::addLast) }
    private val commitCount = AtomicInteger()
    private val successfulCommitCount = AtomicInteger()

    val allReadCount = AtomicInteger()
    val commitCalls: Int
        get() = commitCount.get()
    val successfulCommitCalls: Int
        get() = successfulCommitCount.get()
    val failedCommitCalls: Int
        get() = commitCount.get() - successfulCommitCount.get()

    /** Drops unacknowledged in-memory mutations to model a newly started process. */
    fun restart() {
        synchronized(lock) {
            memory.clear()
            memory.putAll(snapshot(disk))
        }
    }

    override fun getAll(): MutableMap<String, *> {
        allReadCount.incrementAndGet()
        return synchronized(lock) {
            LinkedHashMap<String, Any>(memory.size).apply {
                memory.forEach { (key, value) ->
                    put(key, if (value is StoredStringSet) value.values else value)
                }
            }
        }
    }

    override fun getString(
        key: String?,
        defValue: String?,
    ): String? =
        synchronized(lock) {
            val value = key?.let(memory::get) ?: return@synchronized defValue
            value as? String ?: throw ClassCastException("value for $key is not String")
        }

    override fun getStringSet(
        key: String?,
        defValues: MutableSet<String>?,
    ): MutableSet<String>? =
        synchronized(lock) {
            val value = key?.let(memory::get) ?: return@synchronized defValues
            (value as? StoredStringSet)?.values ?: throw ClassCastException("value for $key is not a Set<String>")
        }

    override fun getInt(
        key: String?,
        defValue: Int,
    ): Int = readTyped(key, defValue)

    override fun getLong(
        key: String?,
        defValue: Long,
    ): Long = readTyped(key, defValue)

    override fun getFloat(
        key: String?,
        defValue: Float,
    ): Float = readTyped(key, defValue)

    override fun getBoolean(
        key: String?,
        defValue: Boolean,
    ): Boolean = readTyped(key, defValue)

    override fun contains(key: String?): Boolean = synchronized(lock) { key != null && memory.containsKey(key) }

    override fun edit(): SharedPreferences.Editor = Editor()

    override fun registerOnSharedPreferenceChangeListener(listener: OnSharedPreferenceChangeListener?) = Unit

    override fun unregisterOnSharedPreferenceChangeListener(listener: OnSharedPreferenceChangeListener?) = Unit

    private inline fun <reified T : Any> readTyped(
        key: String?,
        defValue: T,
    ): T =
        synchronized(lock) {
            val value = key?.let(memory::get) ?: return@synchronized defValue
            value as? T ?: throw ClassCastException("value for $key is not ${T::class.simpleName}")
        }

    private fun consumeCommitResult(): Boolean =
        when {
            queuedCommitResults.isNotEmpty() -> queuedCommitResults.removeFirst()
            failNextCommit -> {
                failNextCommit = false
                false
            }
            else -> !failCommits
        }

    private fun snapshot(source: Map<String, Any>): LinkedHashMap<String, Any> =
        LinkedHashMap<String, Any>(source.size).apply {
            source.forEach { (key, value) ->
                put(key, if (value is StoredStringSet) StoredStringSet(LinkedHashSet(value.values)) else value)
            }
        }

    private class StoredStringSet(
        val values: MutableSet<String>,
    )

    private inner class Editor : SharedPreferences.Editor {
        private val updates = LinkedHashMap<String, Any?>()
        private var clear = false

        override fun putString(
            key: String?,
            value: String?,
        ): SharedPreferences.Editor = stage(key, value)

        override fun putStringSet(
            key: String?,
            values: MutableSet<String>?,
        ): SharedPreferences.Editor = stage(key, values?.let { StoredStringSet(LinkedHashSet(it)) })

        override fun putInt(
            key: String?,
            value: Int,
        ): SharedPreferences.Editor = stage(key, value)

        override fun putLong(
            key: String?,
            value: Long,
        ): SharedPreferences.Editor = stage(key, value)

        override fun putFloat(
            key: String?,
            value: Float,
        ): SharedPreferences.Editor = stage(key, value)

        override fun putBoolean(
            key: String?,
            value: Boolean,
        ): SharedPreferences.Editor = stage(key, value)

        override fun remove(key: String?): SharedPreferences.Editor = stage(key, null)

        override fun clear(): SharedPreferences.Editor {
            clear = true
            return this
        }

        override fun commit(): Boolean =
            synchronized(lock) {
                commitCount.incrementAndGet()
                val succeeded = consumeCommitResult()
                if (succeeded) successfulCommitCount.incrementAndGet()
                if (succeeded || mutateMemoryOnCommitFailure) flushLocked()
                if (succeeded) disk = snapshot(memory)
                reset()
                succeeded
            }

        override fun apply() {
            synchronized(lock) {
                flushLocked()
                disk = snapshot(memory)
                reset()
            }
        }

        private fun stage(
            key: String?,
            value: Any?,
        ): SharedPreferences.Editor {
            if (key != null) updates[key] = value
            return this
        }

        private fun flushLocked() {
            if (clear) memory.clear()
            updates.forEach { (key, value) ->
                if (value == null) memory.remove(key) else memory[key] = value
            }
        }

        private fun reset() {
            updates.clear()
            clear = false
        }
    }
}

/** Wraps [this] context so [targetName] opens through [provide] while other preference files delegate normally. */
internal fun Context.overrideSharedPreferences(
    targetName: String,
    provide: (delegate: () -> SharedPreferences) -> SharedPreferences,
): Context =
    object : ContextWrapper(this) {
        override fun getApplicationContext(): Context = this

        override fun getSharedPreferences(
            name: String,
            mode: Int,
        ): SharedPreferences =
            if (name == targetName) {
                provide { super.getSharedPreferences(name, mode) }
            } else {
                super.getSharedPreferences(name, mode)
            }
    }
