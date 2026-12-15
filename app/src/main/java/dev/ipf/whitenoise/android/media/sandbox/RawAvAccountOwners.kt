package dev.ipf.whitenoise.android.media.sandbox

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.media3.common.Player
import dev.ipf.whitenoise.android.audio.AudioFocusOwner
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException

/** All prepared, paused and playing owners share one account epoch; focus activation is separate. */
internal class RawAvAccountOwners<T : Any> {
    data class Claim<T>(
        val accepted: Boolean,
        val previous: T?,
    )

    data class Retired<T>(
        val instances: List<T>,
        val active: T?,
    )

    private val presentationLock = Any()
    private var epoch = 0L
    private val instances = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<T, Boolean>())
    private var active: T? = null

    /**
     * Snapshots the account epoch for a subsequent registration; retirement invalidates this value.
     */
    @Synchronized fun epoch(): Long = epoch

    /**
     * Registers by object identity only while [expectedEpoch] is current; stale preparation is refused.
     */
    @Synchronized fun register(
        owner: T,
        expectedEpoch: Long,
    ): Boolean {
        if (epoch != expectedEpoch) return false
        instances.add(owner)
        return true
    }

    /**
     * Tests both epoch and identity membership while holding the registry monitor.
     */
    @Synchronized fun current(
        owner: T,
        expectedEpoch: Long,
    ): Boolean = epoch == expectedEpoch && instances.contains(owner)

    /**
     * Claims active ownership for a current registered instance and returns the previous active owner.
     * The caller retires or pauses that owner outside this monitor.
     */
    @Synchronized fun activate(
        owner: T,
        expectedEpoch: Long,
    ): Claim<T> {
        if (!current(owner, expectedEpoch)) return Claim(false, null)
        return Claim(true, active).also { active = owner }
    }

    /**
     * Drops identity membership and clears active ownership only for this exact instance.
     * Returns whether the removed instance held active ownership.
     */
    @Synchronized fun remove(owner: T): Boolean {
        instances.remove(owner)
        val wasActive = active === owner
        if (wasActive) active = null
        return wasActive
    }

    /** Orders surface submission with epoch retirement without holding the registry monitor during a draw. */
    fun withCurrent(
        owner: T,
        expectedEpoch: Long,
        action: () -> Unit,
    ): Boolean =
        synchronized(presentationLock) {
            if (!current(owner, expectedEpoch)) return@synchronized false
            action()
            true
        }

    /**
     * Runs [action] under the registry monitor only for the exact active owner.
     * The action must preserve the engine-before-registry lock order and must not acquire an engine lock.
     */
    @Synchronized fun withActive(
        owner: T,
        action: () -> Unit,
    ) {
        if (active === owner) action()
    }

    /**
     * Runs [action] under the registry monitor only while no owner is active.
     * The action must not acquire an engine lock.
     */
    @Synchronized fun withNoActive(action: () -> Unit) {
        if (active == null) action()
    }

    /** Revocation is atomic. Callers close the returned owners only after leaving this monitor. */
    fun retireAll(): Retired<T> =
        synchronized(presentationLock) {
            synchronized(this) {
                epoch++
                val retired = Retired(instances.toList(), active)
                instances.clear()
                active = null
                retired
            }
        }
}

internal data class RawAvPlaybackSnapshot(
    val status: RawAvPlaybackEngine.Status,
    val prepared: Boolean,
    val playWhenReady: Boolean,
    val playWhenReadyChangeReason: Int,
    val positionMs: Long,
    val durationMs: Long,
    val speed: Float,
    val volume: Float,
    val repeat: Boolean,
    val videoWidth: Int,
    val videoHeight: Int,
    val audioRate: Int,
    val audioChannels: Int,
    val error: IOException?,
    val renderedFrame: Long,
)

/** Platform focus/route callbacks retain the exact playback owner's generation. */
internal class RawAvAudioFocus(
    private val context: Context,
    private val alive: () -> Boolean,
    private val onChange: (Int) -> Unit,
    private val onPause: (Int) -> Unit,
    private val routeOwner: Boolean,
) {
    private val main = Handler(Looper.getMainLooper())
    private var token = 0L
    private var noisyEnabled = true
    private var registered = false
    private val receiver =
        object : BroadcastReceiver() {
            override fun onReceive(
                context: Context,
                intent: Intent,
            ) {
                if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && alive()) {
                    onPause(Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY)
                }
            }
        }

    /**
     * Requests process video focus and binds posted callbacks to this request token and live owner.
     */
    fun acquire(attributes: AudioAttributes): Boolean {
        val request = ++token
        return AudioFocusOwner.acquireWithFocusChanges(
            AudioFocusOwner.Owner.Video,
            attributes,
            AudioManager.AUDIOFOCUS_GAIN,
            onFocusChange = { change -> main.post { if (alive() && token == request) onChange(change) } },
            onOwnerSurrender = {
                main.post {
                    if (alive() && token == request) onPause(Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS)
                }
            },
        )
    }

    /** The engine checks process-wide ownership before asking this helper to release focus. */
    fun release() = AudioFocusOwner.release(AudioFocusOwner.Owner.Video)

    /**
     * Updates route-loss monitoring policy and reconciles registration with current playback.
     */
    fun noisy(
        enabled: Boolean,
        playing: Boolean,
    ) {
        noisyEnabled = enabled
        if (!enabled) {
            paused()
        } else if (playing) {
            started()
        }
    }

    /**
     * Registers route-loss callbacks only for a playing route owner with monitoring enabled.
     */
    fun started() {
        if (!routeOwner || !noisyEnabled || registered) return
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        registered = true
    }

    /**
     * Removes route-loss registration on Main; calls from other threads post that cleanup.
     */
    fun paused() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { paused() }
            return
        }
        if (!registered) return
        runCatching { context.unregisterReceiver(receiver) }
        registered = false
    }

    /**
     * Invalidates pending focus callbacks and removes route monitoring on Main.
     * Focus release remains the engine owner's separate responsibility.
     */
    fun close() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { close() }
            return
        }
        token++
        paused()
    }
}

/** A timeout abandons delivery, never releases admission while a native call is still running. */
internal class BoundedMediaExecutor(
    private val executor: Executor,
) {
    private val admission = Semaphore(1)

    fun <T> run(
        timeoutMs: Long,
        isCurrent: () -> Boolean,
        dispose: (T) -> Unit = {},
        block: (ensureCurrent: () -> Unit) -> T?,
    ): T? {
        if (!isCurrent() || !admission.tryAcquire(timeoutMs, TimeUnit.MILLISECONDS)) return null
        val result = MediaTaskResult(isCurrent, dispose)
        val done = CountDownLatch(1)
        try {
            executor.execute {
                try {
                    result.checkCurrent()
                    result.finish(block(result::checkCurrent))
                } catch (_: Exception) {
                    // Retired requests and failed platform operations have no deliverable value.
                } catch (_: OutOfMemoryError) {
                    // Refuse allocation failures; never start a parallel replacement decoder.
                } finally {
                    admission.release()
                    done.countDown()
                }
            }
        } catch (error: RejectedExecutionException) {
            admission.release()
            throw error
        }
        return try {
            if (done.await(timeoutMs, TimeUnit.MILLISECONDS)) result.take() else null
        } finally {
            result.abandon()
        }
    }

    companion object {
        // Process-owned: account reset closes delivery, but cannot create a new slot around a hung native call.
        val shared = BoundedMediaExecutor(Executors.newSingleThreadExecutor())
    }
}

private class MediaTaskResult<T>(
    private val isCurrent: () -> Boolean,
    private val dispose: (T) -> Unit,
) {
    private var abandoned = false
    private var value: T? = null

    @Synchronized fun checkCurrent() {
        if (abandoned || !isCurrent()) throw CancellationException("media operation retired")
    }

    @Synchronized fun finish(next: T?) {
        if (abandoned || !isCurrent()) next?.let(dispose) else value = next
    }

    @Synchronized fun take(): T? = if (isCurrent()) value.also { value = null } else null

    @Synchronized fun abandon() {
        abandoned = true
        value?.let(dispose)
        value = null
    }
}
