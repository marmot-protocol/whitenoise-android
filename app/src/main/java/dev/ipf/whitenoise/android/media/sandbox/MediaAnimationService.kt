package dev.ipf.whitenoise.android.media.sandbox

import android.app.Service
import android.content.Intent
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SharedMemory
import java.util.concurrent.TimeUnit

/** One explicit viewer. Independent control and watchdog threads can retire a stuck native draw. */
class MediaAnimationService : Service() {
    private val codecThread = HandlerThread("isolated-animation-codec").apply { start() }
    private val codec = Handler(codecThread.looper)
    private val watchdog =
        java.util.concurrent
            .ScheduledThreadPoolExecutor(1)
            .apply { removeOnCancelPolicy = true }
    private val messenger = Messenger(Handler(Looper.getMainLooper(), ::accept))
    private var session = 0
    private var opened = false
    private var animation: WorkerAnimation? = null
    private var idle: java.util.concurrent.ScheduledFuture<*>? = null
    private var durationCap: java.util.concurrent.ScheduledFuture<*>? = null

    /** Installs the process filter before returning the only endpoint that can deliver untrusted input. */
    override fun onBind(intent: Intent): IBinder {
        MediaProcessRestriction.install()
        return messenger.binder
    }

    private fun accept(message: Message): Boolean {
        if (!Process.isIsolated()) return true
        if (message.what == MediaDecodePolicy.RETIRE) {
            Process.killProcess(Process.myPid())
        } else {
            dispatch(message)
        }
        return true
    }

    private fun dispatch(message: Message) {
        val command = message.what
        val id = message.arg1
        val ack = message.data.getLong("sequence")
        val data = message.data
        val reply = message.replyTo
        codec.post {
            try {
                if (command == AnimationFrameProtocol.OPEN && !opened) {
                    opened = true
                    session = id
                    open(data, requireNotNull(reply))
                } else if (id == session) {
                    when (command) {
                        AnimationFrameProtocol.PLAY -> animation?.play()
                        AnimationFrameProtocol.PAUSE -> animation?.pause()
                        AnimationFrameProtocol.ACK -> {
                            idle?.cancel(false)
                            animation?.acknowledge(ack)
                        }
                    }
                }
            } catch (_: Exception) {
                Process.killProcess(Process.myPid())
            } catch (_: OutOfMemoryError) {
                Process.killProcess(Process.myPid())
            }
        }
    }

    @Suppress("DEPRECATION") // API 30 descriptor access, supplied only by the nonexported bound client.
    private fun open(data: android.os.Bundle, callback: Messenger) {
        callback.binder.linkToDeath({ Process.killProcess(Process.myPid()) }, 0)
        val input = requireNotNull(data.getParcelable<ParcelFileDescriptor>("input"))
        val output = requireNotNull(data.getParcelable<SharedMemory>("output"))
        nativeWork {
            val bytes = input.use { requireNotNull(readDecoderInput(it)) }
            val canary = MediaDecodeReply.readDebugCanaryErrno(data.getString("canaryPath"))
            val viewerOutput = readViewerAnimationOutput(data)
            if (viewerOutput?.singlePassGifBudget == true) {
                armSinglePassDurationCap(callback)
            }
            animation =
                try {
                    WorkerAnimation(bytes, data.getInt("edge"), output, codec, { sequence, width, height ->
                        writeAnimationFrame(
                            callback.binder,
                            AnimationFrameInfo(
                                session,
                                sequence,
                                width,
                                height,
                                Process.isIsolated(),
                                checkSelfPermission(android.Manifest.permission.INTERNET) ==
                                    android.content.pm.PackageManager.PERMISSION_GRANTED,
                                (application as dev.ipf.whitenoise.android.WhiteNoiseApplication)
                                    .initializedAppState() != null,
                                canary,
                            ),
                        )
                        armIdle()
                    }, ::nativeWork, viewerOutput, onCompleted = { completeSinglePass(callback) })
                } catch (rejected: java.io.IOException) {
                    reportStatus(callback, AnimationFrameProtocol.CODEC_REJECTED)
                    throw rejected
                } catch (rejected: IllegalArgumentException) {
                    reportStatus(callback, AnimationFrameProtocol.CODEC_REJECTED)
                    throw rejected
                }
        }
        animation?.firstFrame()
    }

    /** Reports a typed terminal status on the worker status transaction. */
    private fun reportStatus(
        callback: Messenger,
        reason: Int,
    ) {
        runCatching {
            writeAnimationStatus(
                callback.binder,
                AnimationStatusInfo(
                    session,
                    reason,
                    Process.isIsolated(),
                    checkSelfPermission(android.Manifest.permission.INTERNET) ==
                        android.content.pm.PackageManager.PERMISSION_GRANTED,
                    (application as dev.ipf.whitenoise.android.WhiteNoiseApplication)
                        .initializedAppState() != null,
                ),
            )
        }
    }

    private fun armSinglePassDurationCap(callback: Messenger) {
        durationCap?.cancel(false)
        durationCap =
            watchdog.schedule(
                { completeSinglePass(callback) },
                MediaDecodePolicy.VIEWER_SINGLE_PASS_MAX_DURATION_MS,
                TimeUnit.MILLISECONDS,
            )
    }

    private fun completeSinglePass(callback: Messenger) {
        reportStatus(callback, AnimationFrameProtocol.PLAYBACK_COMPLETED)
        Process.killProcess(Process.myPid())
    }

    private fun nativeWork(block: () -> Unit) {
        val killer =
            watchdog.schedule(
                { Process.killProcess(Process.myPid()) },
                MediaDecodePolicy.WATCHDOG_MS,
                TimeUnit.MILLISECONDS,
            )
        try {
            block()
        } finally {
            killer.cancel(false)
        }
    }

    private fun armIdle() {
        idle?.cancel(false)
        idle =
            watchdog.schedule(
                { Process.killProcess(Process.myPid()) },
                MediaDecodePolicy.DEADLINE_MS,
                TimeUnit.MILLISECONDS,
            )
    }

    override fun onDestroy() {
        watchdog.shutdownNow()
        codecThread.quitSafely()
        super.onDestroy()
        if (Process.isIsolated()) Process.killProcess(Process.myPid())
    }
}

/** An exact regular input capability, including truncation/trailing-byte guards, for both workers. */
@Suppress("ReturnCount") // Length and read failures stop before native parsing.
internal fun readDecoderInput(input: ParcelFileDescriptor): ByteArray? {
    val size = input.statSize
    if (size !in 1..MediaDecodePolicy.MAX_INPUT_BYTES.toLong()) return null
    return ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(input.fileDescriptor)).use { stream ->
        val bytes = ByteArray(size.toInt())
        var offset = 0
        while (offset < bytes.size) {
            val count = stream.read(bytes, offset, bytes.size - offset)
            if (count <= 0) return null
            offset += count
        }
        bytes.takeIf { stream.read() == -1 }
    }
}
