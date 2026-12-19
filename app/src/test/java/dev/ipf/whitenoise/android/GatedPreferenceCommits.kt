package dev.ipf.whitenoise.android

import android.content.SharedPreferences
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Android's memory-first commit, held open once: the first commit through [preferences] applies its edit to
 * memory and disk, then waits inside `commit()` until [finish] chooses what it reports. Later commits, such as a
 * store's rollback of a failed write, pass straight through.
 */
internal class GatedPreferenceCommits(
    private val delegate: SharedPreferences,
) {
    /** Counted down once the gated commit has mutated memory and is waiting for [finish]. */
    val entered = CountDownLatch(1)
    private val released = CountDownLatch(1)
    private val gated = AtomicBoolean(false)

    @Volatile private var outcome = true

    /** Preferences whose first commit blocks until [finish] runs. */
    val preferences: SharedPreferences =
        object : SharedPreferences by delegate {
            /** Hands out an editor whose commit waits for the gate on its first use. */
            override fun edit(): SharedPreferences.Editor = GatedEditor(delegate.edit(), ::awaitOutcome)
        }

    /** Lets the waiting commit return [succeeds]; idempotent so a `finally` can always release a stuck writer. */
    fun finish(succeeds: Boolean) {
        if (released.count > 0) outcome = succeeds
        released.countDown()
    }

    /** Blocks the first commit until [finish], then reports its outcome; later commits succeed at once. */
    private fun awaitOutcome(): Boolean {
        if (!gated.compareAndSet(false, true)) return true
        entered.countDown()
        check(released.await(GATE_SECONDS, TimeUnit.SECONDS)) { "the gated commit was never released" }
        return outcome
    }

    /** Forwards every edit to the real editor so the memory-first write happens before the gate. */
    private class GatedEditor(
        private val delegate: SharedPreferences.Editor,
        private val outcome: () -> Boolean,
    ) : SharedPreferences.Editor by delegate {
        /** Forwards the write while keeping this editor in the chain. */
        override fun putString(
            key: String?,
            value: String?,
        ): SharedPreferences.Editor {
            delegate.putString(key, value)
            return this
        }

        /** Forwards the set write while keeping this editor in the chain. */
        override fun putStringSet(
            key: String?,
            values: Set<String>?,
        ): SharedPreferences.Editor {
            delegate.putStringSet(key, values)
            return this
        }

        /** Forwards the removal while keeping this editor in the chain. */
        override fun remove(key: String?): SharedPreferences.Editor {
            delegate.remove(key)
            return this
        }

        /** Commits through the delegate, then reports whatever the gate decides. */
        override fun commit(): Boolean {
            delegate.commit()
            return outcome()
        }
    }

    private companion object {
        const val GATE_SECONDS = 10L
    }
}

/** Runs [read] on another thread and fails, instead of hanging, when it waits longer than two seconds. */
internal fun <T> readWithoutWaiting(read: () -> T): T {
    val executor = Executors.newSingleThreadExecutor()
    return try {
        executor.submit(read).get(2, TimeUnit.SECONDS)
    } finally {
        executor.shutdownNow()
    }
}
