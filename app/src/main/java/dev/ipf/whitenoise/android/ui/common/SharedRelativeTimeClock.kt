package dev.ipf.whitenoise.android.ui.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import dev.ipf.whitenoise.android.core.DateTimeFormatState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import java.time.Instant
import java.time.ZoneId
import java.util.WeakHashMap

/** Whether the owning screen is resumed; the clock only ticks while it is. */
internal interface ResumeSource {
    val isResumed: Boolean

    /** Reports every change until the returned handle is invoked. */
    fun observe(onChange: (Boolean) -> Unit): () -> Unit
}

/**
 * One relative-time clock shared by every row of a lifecycle owner. It runs a single minute-boundary
 * coroutine only while at least one composable holds it and the owner is resumed, so an idle clock
 * owns no coroutine and no lifecycle observer.
 */
internal class SharedRelativeTimeClock(
    private val resume: ResumeSource,
    private val scope: CoroutineScope,
    private val nowSource: () -> Instant = Instant::now,
) {
    private val time = mutableStateOf(nowSource())
    private var holders = 0
    private var resumed = resume.isResumed
    private var detach: (() -> Unit)? = null
    private var ticker: Job? = null

    val now: State<Instant> get() = time

    /**
     * The time a composing row should format. A clock that is not ticking (idle, or held by a paused screen) may
     * hold a time from minutes ago, and the catch-up in [acquire] only runs after this frame, so such a read uses
     * the current time when the minute changed.
     */
    fun read(): Instant {
        val stored = time.value
        if (ticker != null) return stored
        val current = nowSource()
        return if (sameMinute(current, stored)) stored else current
    }

    /** The current time, read without subscribing to ticks. */
    fun current(): Instant = nowSource()

    fun acquire() {
        if (holders++ == 0) {
            resumed = resume.isResumed
            detach = resume.observe(::onResumeChanged)
            // Idle clocks don't tick, so catch up if a minute passed; same-minute labels stay valid.
            refresh(force = false)
            updateTicker()
        }
    }

    fun release() {
        check(holders > 0) { "release without acquire" }
        if (--holders == 0) {
            detach?.invoke()
            detach = null
            ticker?.cancel()
            ticker = null
        }
    }

    private fun onResumeChanged(isResumed: Boolean) {
        // A lifecycle replays its current state to a new observer; that replay is not a resume.
        if (isResumed == resumed) return
        resumed = isResumed
        if (isResumed) refresh(force = true)
        updateTicker()
    }

    private fun refresh(force: Boolean) {
        val previous = time.value
        val current = nowSource()
        if (didClockJumpOrRollDate(previous, current)) {
            DateTimeFormatState.notifyWallClockJump()
        }
        if (force || !sameMinute(current, previous)) {
            time.value = current
        }
    }

    private fun updateTicker() {
        val shouldTick = holders > 0 && resumed
        if (!shouldTick) {
            ticker?.cancel()
            ticker = null
        } else if (ticker == null) {
            ticker =
                scope.launch {
                    while (true) {
                        delay(relativeTimeRefreshDelayMillis(nowSource()))
                        val previous = time.value
                        val current = nowSource()
                        if (didClockJumpOrRollDate(previous, current, checkForwardJump = true)) {
                            DateTimeFormatState.notifyWallClockJump()
                        }
                        time.value = current
                    }
                }
        }
    }

    /** Returns whether [current] moved backward, crossed local midnight, or jumped forward. */
    private fun didClockJumpOrRollDate(
        previous: Instant,
        current: Instant,
        checkForwardJump: Boolean = false,
    ): Boolean {
        val jumped =
            current.isBefore(previous) ||
                (checkForwardJump && current.toEpochMilli() - previous.toEpochMilli() >= WALL_CLOCK_JUMP_MILLIS)
        val zone = ZoneId.systemDefault()
        return jumped || previous.atZone(zone).toLocalDate() != current.atZone(zone).toLocalDate()
    }

    private fun sameMinute(
        first: Instant,
        second: Instant,
    ): Boolean = first.toEpochMilli() / MINUTE_MILLIS == second.toEpochMilli() / MINUTE_MILLIS

    private companion object {
        const val MINUTE_MILLIS = 60_000L
        const val WALL_CLOCK_JUMP_MILLIS = 120_000L
    }
}

/**
 * Holds its lifecycle weakly: the clock is the value of a weak map keyed by the owner, and a strong reference back
 * to the owner's lifecycle (whose observers hold the owner) would keep every recreated activity alive.
 */
internal class LifecycleResumeSource(
    lifecycle: Lifecycle,
) : ResumeSource {
    private val lifecycleRef = WeakReference(lifecycle)

    override val isResumed: Boolean
        get() = lifecycleRef.get()?.currentState?.isAtLeast(Lifecycle.State.RESUMED) ?: false

    override fun observe(onChange: (Boolean) -> Unit): () -> Unit {
        val lifecycle = lifecycleRef.get() ?: return {}
        val observer =
            LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_RESUME -> onChange(true)
                    Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_DESTROY -> onChange(false)
                    else -> Unit
                }
            }
        lifecycle.addObserver(observer)
        // Strong only while a composable holds the clock, and the owner's own composition holds it then.
        return { lifecycle.removeObserver(observer) }
    }
}

private object AlwaysResumed : ResumeSource {
    override val isResumed: Boolean = true

    override fun observe(onChange: (Boolean) -> Unit): () -> Unit = {}
}

private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
private val clocksByOwner = WeakHashMap<LifecycleOwner, SharedRelativeTimeClock>()
private val detachedClock by lazy { SharedRelativeTimeClock(AlwaysResumed, mainScope) }

internal fun sharedClockFor(owner: LifecycleOwner?): SharedRelativeTimeClock =
    if (owner == null) {
        detachedClock
    } else {
        clocksByOwner.getOrPut(owner) { SharedRelativeTimeClock(LifecycleResumeSource(owner.lifecycle), mainScope) }
    }

/** The shared minute-boundary time; reading it recomposes the caller when the clock ticks. */
@Composable
internal fun rememberRelativeTimeNow(): Instant {
    val owner = LocalContext.current.lifecycleOwner()
    val clock = remember(owner) { sharedClockFor(owner) }
    val composedAt = remember(clock) { clock.current() }
    DisposableEffect(clock) {
        clock.acquire()
        onDispose { clock.release() }
    }
    // A row formats against its own first composition until the shared clock passes it. The shared time can be up
    // to a minute old, and a peer timestamp a little ahead of it would otherwise read as "future" until the tick.
    return relativeLabelTime(composedAt, clock.read())
}

/** The later of a label's first composition and the shared clock. */
internal fun relativeLabelTime(
    composedAt: Instant,
    shared: Instant,
): Instant = maxOf(composedAt, shared)
