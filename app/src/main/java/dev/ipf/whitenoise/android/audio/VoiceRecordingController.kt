package dev.ipf.whitenoise.android.audio

import android.content.Context
import android.media.AudioManager
import android.os.SystemClock
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.state.StalenessGuard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/** Hold-to-record controller. Slide left to cancel, slide up to lock,
 *  release to review. Auto-stops at [MAX_RECORDING_MS]. */
@Stable
class VoiceRecordingController internal constructor(
    private val context: Context,
    private val outputDirectory: File,
    private val scope: CoroutineScope,
    private val onPermissionRequest: () -> Boolean,
    private val onRecordingComplete: (file: File, durationMs: Long) -> Unit,
    private val onError: (Throwable) -> Unit,
    // Read lazily at record-start so a media-quality change mid-session takes
    // effect on the next recording without re-creating this controller.
    private val bitrateProvider: () -> Int = { VoiceRecorder.DEFAULT_BITRATE_BPS },
    private val microphoneCaptures: MicrophoneCaptureCoordinator? = null,
    private val recorderFactory: (Context, File, Int) -> VoiceRecordingSession = { recorderContext, file, bitrate ->
        VoiceRecorder(recorderContext, file, bitrate)
    },
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
    private val recorderDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val elapsedRealtime: () -> Long = SystemClock::elapsedRealtime,
    private val onAutomaticStop: (VoiceRecordingStopReason) -> Unit = {},
    private val onRecordingStarted: () -> Unit = {},
    private val afterHeldRelease: (() -> ((File, Long) -> Unit)?)? = null,
) {
    companion object {
        // Keep the existing capture budget; the strip warns before this limit
        // and automatic finalization explains why recording stopped.
        const val MAX_RECORDING_MS: Long = 5L * 60L * 1000L
        const val LIMIT_WARNING_MS: Long = 30_000L
        const val LIMIT_HAPTIC_MS: Long = 10_000L

        // Keep capturing this long after the user releases before finalizing the
        // encoder, so the trailing word isn't clipped when they release as their
        // last syllable ends. Short enough to stay imperceptible as send latency.
        const val RECORDING_TAIL_MS: Long = 400L
    }

    var isRecording: Boolean by mutableStateOf(false)
        private set
    var locked: Boolean by mutableStateOf(false)
        private set

    /** True while the user or another in-app sound paused the take; it keeps its place until [resume]. */
    var isPaused: Boolean by mutableStateOf(false)
        private set

    // Takes whose tail is still being captured or whose container is still being written.
    private var finalizingTakes by mutableIntStateOf(0)

    /** True until every stopped take has released the microphone. */
    val isFinalizing: Boolean get() = finalizingTakes > 0
    private var closingTakes by mutableIntStateOf(0)

    /** True from Stop until the take is offered for review; a cancelled take never closes. */
    val isClosing: Boolean get() = closingTakes > 0

    private val _elapsedMs = mutableLongStateOf(0L)
    val elapsedMs: Long get() = _elapsedMs.longValue
    val remainingMs: Long get() = (MAX_RECORDING_MS - elapsedMs).coerceAtLeast(0L)
    val isNearLimit: Boolean get() = isRecording && remainingMs <= LIMIT_WARNING_MS

    /** Finger travel of the current unlocked hold. */
    val hold = VoiceHoldGestureState()

    private var recorder: VoiceRecordingSession? = null
    private var tickJob: Job? = null

    // Releases the native recorder independently of [scope]: the conversation's
    // composition scope is cancelled exactly when the screen closes, which is
    // the moment a mid-recording teardown must still free the mic and the
    // output file descriptor. Releases are idempotent, so this never
    // double-frees a recorder that stop() already finalized.
    private val recorderScope = CoroutineScope(SupervisorJob() + recorderDispatcher)

    @Volatile
    private var recordingFocusHeld = false
    private val microphoneLeaseLock = Any()
    private var microphoneLeaseHeld = false

    init {
        // Unfinished takes left by an earlier process are removed by the chat's first-bind recovery, not here.
        AudioFocusOwner.attach(context)
    }

    // A new recording can cut short the in-flight stop's trailing audio window.
    private var finalizeJob: Job? = null
    private var tailCut: CompletableDeferred<Unit>? = null
    private var restarting = false
    private var restartJob: Job? = null
    private var startJob: Job? = null
    private var pauseResumeJob: Job? = null
    private var appliedRecorderPaused = false
    private var released = false

    // A discarded take's native close. A new take waits for it before opening a recorder (#3707).
    private var discardJob: Job? = null

    // Held while a recorder opens. Cancelling cannot interrupt that call, so the next start waits until it has closed.
    private val opening = Mutex()
    private val startRequests = StalenessGuard()

    /** A released recorder cannot request permission or regain the microphone. */
    private fun requestStartPermission(): Boolean = !released && onPermissionRequest()

    /** Starts capture only while this recorder still has a live owner and permission. */
    fun start(): Boolean {
        if (isRecording) return true
        if (!requestStartPermission()) return false
        if (!acquireMicrophoneLease()) {
            onError(IllegalStateException("Microphone is already in use"))
            return false
        }

        val pending = finalizeJob?.takeIf { it.isActive }
        if (pending != null) {
            // Finish the previous recorder before opening another under the same microphone lease.
            restarting = true
            tailCut?.complete(Unit)
            val generation = announceRecordingStart()
            restartJob =
                scope.launch(mainDispatcher) {
                    try {
                        pending.join()
                        restarting = false
                        if (isRecording && startRequests.isCurrent(generation)) beginRecording(generation)
                    } finally {
                        completeRestart()
                    }
                }
            return true
        }

        // Ask for focus after permission so a denied prompt leaves playback alone.
        if (!requestRecordingFocus()) {
            releaseMicrophoneLeaseUnlessBusy()
            onError(IllegalStateException("Couldn't start recording — audio is in use"))
            return false
        }
        val generation = announceRecordingStart()
        val discarding = discardJob?.takeIf { it.isActive }
        val launched =
            scope.launch(mainDispatcher) {
                // Opening a second recorder while a discarded one still holds the mic can fail on devices
                // without concurrent capture, so wait for that close first.
                discarding?.join()
                beginRecording(generation)
            }
        startJob = launched
        launched.invokeOnCompletion {
            if (startJob === launched) startJob = null
            val captureStopped = !isRecording && recorder == null
            val noPendingFinalize = finalizeJob?.isActive != true && restartJob?.isActive != true
            if (captureStopped && noPendingFinalize) releaseMicrophoneLeaseUnlessBusy()
        }
        return true
    }

    /** Moves either start path into capture and gives its native start a fresh generation. */
    private fun announceRecordingStart(): Long {
        VoicePlaybackController.pause()
        isRecording = true
        onRecordingStarted()
        resetRecordingUiState()
        return startRequests.advance()
    }

    /** Clears restart bookkeeping and releases the microphone lease after a stopped restart. */
    private fun completeRestart() {
        restartJob = null
        restarting = false
        if (!isRecording && recorder == null) releaseMicrophoneLease()
    }

    /** Opens the recorder for [generation] once an earlier cancelled start has closed its own. */
    private suspend fun beginRecording(generation: Long) = opening.withLock { openRecorder(generation) }

    /** Publishes a prepared recorder only if [generation] still owns the start. */
    private suspend fun openRecorder(generation: Long): Boolean {
        val file = File(outputDirectory, "voice-${System.currentTimeMillis()}.${VoiceRecorder.FILE_EXTENSION}")
        val r = recorderFactory(context, file, bitrateProvider())
        return try {
            withContext(recorderDispatcher) { r.startAnnounced { startRequests.isCurrent(generation) } }
            if (!isRecording || !startRequests.isCurrent(generation)) {
                withContext(recorderDispatcher) { r.cancel() }
                return false
            }
            recorder = r
            appliedRecorderPaused = false
            isRecording = true
            // start() already resets the take. Preserve lock/drag intent accepted
            // while native prepare/start was suspended.
            startTick(r, baseElapsedMs = 0L)
            true
        } catch (c: CancellationException) {
            cleanupFailedStart(r, generation)
            throw c
        } catch (t: Throwable) {
            if (cleanupFailedStart(r, generation)) onError(t)
            false
        }
    }

    /** Closes [r], then ends its take unless a cancel or newer press took over. Returns whether it was wanted. */
    private suspend fun cleanupFailedStart(
        r: VoiceRecordingSession,
        generation: Long,
    ): Boolean {
        withContext(NonCancellable + recorderDispatcher) { runCatching { r.cancel() } }
        if (!startRequests.isCurrent(generation)) return false
        recorder = null
        val wasWanted = isRecording
        if (wasWanted) {
            abandonRecordingFocus()
            isRecording = false
            resetRecordingUiState()
        }
        releaseMicrophoneLease()
        return wasWanted
    }

    /** Publishes captured time from [baseElapsedMs] and stops the take at its limit or interruption. */
    private fun startTick(
        r: VoiceRecordingSession,
        baseElapsedMs: Long,
    ) {
        tickJob =
            scope.launch(mainDispatcher) {
                val started = elapsedRealtime() - baseElapsedMs
                while (isActive) {
                    val elapsed = (elapsedRealtime() - started).coerceAtLeast(0L)
                    _elapsedMs.longValue = elapsed.coerceAtMost(MAX_RECORDING_MS)
                    when {
                        r.captureInterrupted -> finish(VoiceRecordingStopReason.Interrupted)
                        elapsed >= MAX_RECORDING_MS -> finish(VoiceRecordingStopReason.LimitReached)
                    }
                    if (!isRecording) break
                    delay(50L)
                }
            }
    }

    /** The user or another in-app sound paused the take: keep its place and dispatch pause off Main. */
    internal fun pauseCapture() {
        val r = recorder
        if (r == null) {
            if (isRecording) interrupt()
        } else if (!isPaused) {
            tickJob?.cancel()
            tickJob = null
            isPaused = true
            abandonRecordingFocus()
            scheduleRecorderPauseState(r)
        }
    }

    /** Continues a paused take after the user asks for it, dispatching resume onto [recorderDispatcher]. */
    fun resume(): Boolean {
        val r = recorder
        return when {
            r == null -> false
            !isPaused -> true
            !requestRecordingFocus() -> {
                onError(IllegalStateException("Couldn't resume recording — audio is in use"))
                false
            }
            else -> {
                VoicePlaybackController.pause()
                isPaused = false
                startTick(r, baseElapsedMs = _elapsedMs.longValue)
                scheduleRecorderPauseState(r)
                true
            }
        }
    }

    /** Serializes native pause/resume transitions onto [recorderDispatcher] without redundant calls. */
    private fun scheduleRecorderPauseState(r: VoiceRecordingSession) {
        val previous = pauseResumeJob
        pauseResumeJob =
            scope.launch(mainDispatcher) {
                previous?.join()
                val targetPaused = isPaused
                if (recorder !== r || targetPaused == appliedRecorderPaused) return@launch
                val ok =
                    withContext(recorderDispatcher) {
                        runCatching { if (targetPaused) r.pause() else r.resume() }.isSuccess
                    }
                if (recorder === r) {
                    if (ok) appliedRecorderPaused = targetPaused else interrupt()
                }
            }
    }

    /** Identifies this recorder's current start request across an eviction readback. */
    internal val captureGeneration: Long get() = startRequests.capture()

    /** Makes any recorder still preparing in the background ineligible to publish. */
    private fun invalidatePendingStart() {
        startRequests.advance()
    }

    private fun resetRecordingUiState() {
        locked = false
        isPaused = false
        appliedRecorderPaused = false
        _elapsedMs.longValue = 0L
        hold.reset()
    }

    // A restart deferred the new recorder's creation while isRecording is already
    // true; if the user stops/cancels in that window, abort the deferred start so
    // it can't create an orphaned recorder, and release the reused focus. The old
    // take's finalize keeps delivering its result independently.
    private fun abortPendingRestart(): Boolean {
        val restart = restartJob ?: return false
        if (!restart.isActive) return false
        restart.cancel()
        restartJob = null
        restarting = false
        invalidatePendingStart()
        isRecording = false
        resetRecordingUiState()
        abandonRecordingFocus()
        return true
    }

    /** Finalizes an ordinary release after its short trailing-audio window. */
    fun stop() = finish()

    internal fun stopHeld() = finish(deliverImmediately = afterHeldRelease?.invoke())

    /** Stops active capture immediately and cuts any pending post-Stop capture tail without discarding the draft. */
    fun interrupt() {
        tailCut?.complete(Unit)
        finish(VoiceRecordingStopReason.Interrupted)
    }

    /** Detaches capture once and starts review finalization, skipping the tail for automatic stops. */
    private fun finish(
        reason: VoiceRecordingStopReason? = null,
        deliverImmediately: ((File, Long) -> Unit)? = null,
    ) {
        if (abortPendingRestart()) return
        val r =
            recorder ?: run {
                if (isRecording) cancelPendingStart(::releaseMicrophoneLease)
                return
            }
        val pendingControl = pauseResumeJob
        pauseResumeJob = null
        // MediaRecorder.stop flushes on IO before delivery on Main (#372). A take shown as paused gets no tail.
        val cut = CompletableDeferred<Unit>().apply { if (isPaused) complete(Unit) }
        detachActiveCapture()
        tailCut = cut
        finalizeJob =
            scope.launch(mainDispatcher, start = CoroutineStart.UNDISPATCHED) {
                finalizeRecording(r, cut, reason, deliverImmediately, pendingControl)
            }
    }

    /** Stops capture on [recorderDispatcher], delivers the finalized clip or error, and releases focus. */
    private suspend fun finalizeRecording(
        recording: VoiceRecordingSession,
        cut: CompletableDeferred<Unit>,
        reason: VoiceRecordingStopReason?,
        deliverImmediately: ((File, Long) -> Unit)?,
        pendingControl: Job? = null,
    ) {
        var finalized: VoiceRecordingResult? = null
        var delivered = false
        finalizingTakes++
        closingTakes++
        try {
            if (reason == null) withTimeoutOrNull(RECORDING_TAIL_MS) { cut.await() }
            pendingControl?.join()
            val result =
                withContext(recorderDispatcher) {
                    recording.stop().also { finalized = it }
                }
            if (result == null) {
                onError(
                    if (reason == null) {
                        IllegalStateException("voice recording too short")
                    } else {
                        VoiceRecordingSaveException()
                    },
                )
            } else {
                // The callback owns the bytes from this point (including rejection).
                delivered = true
                (deliverImmediately ?: onRecordingComplete)(result.file, result.durationMs)
                if (reason != null) onAutomaticStop(reason)
            }
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            onError(t)
        } finally {
            // stop may have committed bytes on IO just as delivery cancels; delete only if undelivered.
            try {
                withContext(NonCancellable + recorderDispatcher) {
                    try {
                        @Suppress("SuspendFunInFinallySection") // Already inside NonCancellable + recorderDispatcher.
                        pendingControl?.join()
                        recording.cancel()
                    } finally {
                        if (!delivered) runCatching { finalized?.file?.delete() }
                    }
                }
            } finally {
                // Returning from IO can throw cancellation before Main resumes.
                if (!restarting) {
                    abandonRecordingFocus()
                    releaseMicrophoneLease()
                }
                finalizingTakes--
                closingTakes--
            }
        }
    }

    /** Cancels active or pending capture and releases the recorder off Main after any in-flight pause/resume. */
    fun cancel() {
        if (abortPendingRestart()) return
        val r = recorder
        if (r == null && isRecording) {
            cancelPendingStart(::releaseMicrophoneLeaseUnlessBusy)
            return
        }
        val pendingControl = pauseResumeJob
        pauseResumeJob = null
        detachActiveCapture()
        abandonRecordingFocus()
        if (r != null) {
            finalizingTakes++
            discardJob =
                recorderScope.launch {
                    try {
                        pendingControl?.join()
                        r.cancel()
                    } finally {
                        withContext(NonCancellable + mainDispatcher) {
                            finalizingTakes--
                            if (recorder == null && startJob?.isActive != true && restartJob?.isActive != true) {
                                releaseMicrophoneLease()
                            }
                        }
                    }
                }
        } else if (finalizeJob?.isActive == true) {
            // stop() already detached the recorder into its finalize job. End
            // the tail and cancel delivery, but keep the lease until that job's
            // NonCancellable finally has released the native recorder.
            tailCut?.complete(Unit)
            finalizeJob?.cancel()
        } else {
            releaseMicrophoneLeaseUnlessBusy()
        }
    }

    /**
     * Acquires transient speech focus through the shared arbiter. Another app's
     * loss preserves the take for review; another in-app sound pauses it in place.
     */
    private fun requestRecordingFocus(): Boolean {
        val granted =
            AudioFocusOwner.acquireWithFocusChanges(
                owner = AudioFocusOwner.Owner.Recording,
                audioAttributes = AudioFocusOwner.ttsSpeechAttributes,
                focusGain = AudioManager.AUDIOFOCUS_GAIN_TRANSIENT,
                onFocusChange = { change ->
                    if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                        scope.launch(mainDispatcher) {
                            if (recordingFocusHeld) interrupt()
                        }
                    }
                },
                onOwnerSurrender = {
                    recordingFocusHeld = false
                    scope.launch(mainDispatcher) { pauseCapture() }
                },
            )
        if (granted) recordingFocusHeld = true
        return granted
    }

    private fun abandonRecordingFocus() {
        recordingFocusHeld = false
        AudioFocusOwner.release(AudioFocusOwner.Owner.Recording)
    }

    private fun acquireMicrophoneLease(): Boolean {
        return synchronized(microphoneLeaseLock) {
            if (microphoneLeaseHeld) return@synchronized true
            val acquired = microphoneCaptures?.tryAcquire(this) ?: true
            microphoneLeaseHeld = acquired
            acquired
        }
    }

    /**
     * Releases the lease now unless a discarded take is still closing its recorder or a cancelled start is still
     * opening one, in which case that work releases it once the microphone is actually free (#3707).
     */
    private fun releaseMicrophoneLeaseUnlessBusy() {
        if (discardJob?.isActive == true || opening.isLocked) return
        releaseMicrophoneLease()
    }

    private fun releaseMicrophoneLease() {
        synchronized(microphoneLeaseLock) {
            if (!microphoneLeaseHeld) return
            microphoneLeaseHeld = false
            microphoneCaptures?.release(this)
        }
    }

    fun lock() {
        if (!isRecording || locked) return
        locked = true
        hold.reset()
    }

    fun updateDrag(
        deltaX: Float,
        deltaY: Float,
        cancelThresholdPx: Float,
        lockThresholdPx: Float,
    ) {
        if (!isRecording || locked) return
        hold.update(deltaX, deltaY, cancelThresholdPx, lockThresholdPx)
    }

    /** Cancels a start still in flight and releases the lease directly when no start job owns it. */
    private fun cancelPendingStart(releaseLease: () -> Unit) {
        invalidatePendingStart()
        isRecording = false
        resetRecordingUiState()
        abandonRecordingFocus()
        val pendingStart = startJob
        if (pendingStart == null) releaseLease() else pendingStart.cancel()
    }

    /** Clears the active take and its ticker without touching focus or the lease. */
    private fun detachActiveCapture() {
        recorder = null
        tickJob?.cancel()
        tickJob = null
        isRecording = false
        locked = false
        isPaused = false
        hold.reset()
    }

    /** Revokes future starts and suppresses any take still closing during a restart. */
    fun release() {
        released = true
        cancel()
        finalizeJob?.cancel()
    }
}

internal enum class VoiceRecordingStopReason {
    LimitReached,
    Interrupted,
}

/** Encoder failure after an automatic stop must not be presented as a short take. */
internal class VoiceRecordingSaveException : IllegalStateException("Interrupted recording could not be saved")
