package dev.ipf.whitenoise.android.media.sandbox

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.os.SharedMemory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * One serialized reusable worker. A live worker that misses its deadline poisons further admission.
 *
 * Production no longer installs this lane — domain-bound generations replaced it (#3373), whose budget was accepted.
 * It stays as the measurement baseline. Removing it is a follow-up after #3439, which edits the facade's type checks.
 */
@Suppress("TooManyFunctions") // Cohesive binding, admission and descriptor lifecycle for one decoder lane.
internal class ReusableMediaTransport(
    private val context: Context,
    private val instanceName: String = "images",
) : InspectingMediaDecodeTransport,
    java.io.Closeable {
    private val gate = Semaphore(1)
    private val bindingLock = Any()

    @Volatile private var requestDispatched = false
    private val ids = AtomicInteger()
    private val callbackThread = lazy { HandlerThread("media-decoder-ipc").apply { start() } }
    private val callbacks by callbackThread
    private val handler by lazy { Handler(callbacks.looper) }
    private val callbackExecutor = java.util.concurrent.Executor { command -> handler.post(command) }
    private val sources = MediaSourceAccess(context)

    @Volatile private var remote: Messenger? = null

    @Volatile private var poisoned = false

    @Volatile private var startupTimedOut = false

    @Volatile private var closed = false

    private var bindingLost = false

    @Volatile private var pending: Reply? = null

    private fun responseCapability(current: Reply): Messenger =
        MediaDecodeReply.oneShotReplyMessenger(
            expectedId = current.id,
            isAdmitted = { !closed && pending === current },
        ) { result ->
            if (!closed && pending === current && current.completed.compareAndSet(false, true)) {
                current.result = result
                result?.let(IsolatedMediaDecoder::recordStillImageIsolation)
                current.ready.countDown()
            }
            true
        }

    @Volatile private var connection: ServiceConnection? = null

    private fun newConnection(): ServiceConnection =
        object : ServiceConnection {
            override fun onServiceConnected(
                name: ComponentName,
                service: IBinder,
            ) {
                synchronized(bindingLock) {
                    if (closed || connection !== this) return
                    remote = Messenger(service)
                    bindingLost = false
                    if (startupTimedOut) {
                        startupTimedOut = false
                        poisoned = false // No codec request was sent; this same late connection is reusable.
                    }
                    pending?.connected?.countDown()
                }
            }

            override fun onServiceDisconnected(name: ComponentName) {
                synchronized(bindingLock) {
                    if (closed || connection !== this) return
                    remote = null
                    bindingLost = true
                    poisoned = false // Only a current system death notification reopens admission.
                    pending?.ready?.countDown()
                    pending?.connected?.countDown()
                }
            }

            override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
        }

    private var bound = false
    private val refusals = LinkedHashMap<String, Long>()

    override fun decode(
        bytes: ByteArray,
        edge: Int,
        oriented: Boolean,
        operation: Int,
    ): Bitmap? = decodeStill(bytes, edge, oriented, operation)?.bitmap

    override fun decodeWithInspection(
        bytes: ByteArray,
        edge: Int,
        oriented: Boolean,
    ): DecodedImage? = decodeStill(bytes, edge, oriented, MediaDecodePolicy.DECODE)

    private fun decodeStill(
        bytes: ByteArray,
        edge: Int,
        oriented: Boolean,
        operation: Int,
    ): DecodedImage? =
        serialized {
            val capacity = MediaDecodePolicy.outputCapacity(edge) ?: return@serialized null
            SharedMemory.create("media-pixels", capacity).use { output ->
                val result = request(bytes, edge, oriented, operation, output) ?: return@serialized null
                copyPixels(result, output, edge)?.let {
                    DecodedImage(it, validatedDecodedSourceInspection(result))
                }
            }
        }

    override fun exif(bytes: ByteArray): Int? =
        serialized {
            SharedMemory.create("media-exif", Int.SIZE_BYTES).use { output ->
                request(bytes, 1, false, MediaDecodePolicy.EXIF, output)?.getInt("orientation")?.takeIf {
                    it in
                        1..MediaDecodePolicy.MAX_EXIF_ORIENTATION
                }
            }
        }

    override fun region(
        bytes: ByteArray,
        region: MediaImageRegion,
        edge: Int,
    ): Bitmap? =
        serialized {
            val capacity = MediaDecodePolicy.outputCapacity(edge) ?: return@serialized null
            SharedMemory.create("media-region", capacity).use { output ->
                sources.withInput(bytes) { input ->
                    exchange(input, output, MediaDecodeRequest(edge, false, MediaDecodePolicy.REGION, region = region))
                        ?.let { copyPixels(it, output, edge) }
                }
            }
        }

    override fun svgInspect(bytes: ByteArray): ImageInspection? =
        inspection(
            bytes,
            MediaDecodePolicy.VIEWER_SVG_INSPECT,
        )

    override fun svgRegion(
        bytes: ByteArray,
        region: ViewerSvgRegion,
        edge: Int,
    ): Bitmap? =
        serialized {
            if (edge !in 1..ViewerSvgDecoder.MAX_VIEWPORT_EDGE ||
                bytes.size !in 1..dev.ipf.whitenoise.android.media.GroupSvgPolicy.MAX_BYTES ||
                !region.validFor(VIEWER_SVG_SOURCE_EDGE, VIEWER_SVG_SOURCE_EDGE)
            ) {
                return@serialized null
            }
            val capacity = region.targetSize(edge)?.capacity ?: return@serialized null
            SharedMemory.create("media-vector-region", capacity).use { output ->
                val spec = MediaDecodeRequest(edge, false, MediaDecodePolicy.VIEWER_SVG_REGION, svgRegion = region)
                request(bytes, spec, output)?.let { copyPixels(it, output, edge) }
            }
        }

    override fun inspect(bytes: ByteArray): ImageInspection? = inspection(bytes, MediaDecodePolicy.INSPECT)

    private fun inspection(
        bytes: ByteArray,
        operation: Int,
    ): ImageInspection? =
        serialized {
            if (operation == MediaDecodePolicy.VIEWER_SVG_INSPECT &&
                bytes.size !in 1..dev.ipf.whitenoise.android.media.GroupSvgPolicy.MAX_BYTES
            ) {
                return@serialized null
            }
            SharedMemory.create("media-inspection", Int.SIZE_BYTES).use { output ->
                val result = request(bytes, 1, false, operation, output) ?: return@serialized null
                validatedInspectionReply(result, svg = operation == MediaDecodePolicy.VIEWER_SVG_INSPECT)
            }
        }

    override fun decodeUri(
        resolver: android.content.ContentResolver,
        uri: android.net.Uri,
        edge: Int,
    ): Bitmap? =
        sources.withUriInput(resolver, uri) { input ->
            serialized {
                val capacity = MediaDecodePolicy.outputCapacity(edge) ?: return@serialized null
                SharedMemory.create("media-pixels", capacity).use { output ->
                    exchange(input, output, MediaDecodeRequest(edge, true, MediaDecodePolicy.DECODE))
                        ?.let { copyPixels(it, output, edge) }
                }
            }
        }

    /** Measurement-only queue observer, used by matched lane characterization. */
    @Volatile internal var admissionObserver: MediaAdmissionObserver? = null

    private fun <T> serialized(block: () -> T?): T? {
        if (closed || poisoned) return null
        val queued = System.nanoTime()
        val admitted = gate.tryAcquire(MediaDecodePolicy.DEADLINE_MS, TimeUnit.MILLISECONDS)
        admissionObserver?.admission(System.nanoTime() - queued, admitted)
        return if (!admitted) {
            null
        } else {
            try {
                if (closed || poisoned) null else block()
            } finally {
                gate.release()
            }
        }
    }

    @Suppress("ReturnCount") // Reject resource and cooldown failures before binding.
    private fun request(
        bytes: ByteArray,
        edge: Int,
        oriented: Boolean,
        operation: Int,
        output: SharedMemory,
    ): Bundle? = request(bytes, MediaDecodeRequest(edge, oriented, operation), output)

    @Suppress("ReturnCount") // Shared source, cooldown and poison guards also cover vector regions.
    private fun request(bytes: ByteArray, spec: MediaDecodeRequest, output: SharedMemory): Bundle? {
        val limit = MediaDecodePolicy.MAX_INPUT_BYTES.toLong()
        if (bytes.size.toLong() !in 1..limit || poisoned) return null
        val regionKey = spec.svgRegion?.let { "${it.left}:${it.top}:${it.right}:${it.bottom}:" }.orEmpty()
        val key = "${spec.operation}:${spec.edge}:${spec.option}:" + regionKey + MediaDecodeReply.sha256Hex(bytes)
        val now = android.os.SystemClock.elapsedRealtime()
        if ((refusals[key] ?: 0L) > now) return null
        val result =
            sources.withInput(bytes) { input -> exchange(input, output, spec) }
        if (result == null && requestDispatched) recordRefusal(key, now)
        return result
    }

    @Suppress("ReturnCount") // Connection, deadline and exact reply shape are separate fail-closed boundaries.
    private fun exchange(
        input: ParcelFileDescriptor,
        output: SharedMemory,
        request: MediaDecodeRequest,
    ): Bundle? {
        if (closed) return null
        requestDispatched = false
        val reply = Reply(ids.incrementAndGet())
        try {
            pending = reply
            if (!connect(reply)) return null
            val target = remote ?: return null
            target.send(
                Message.obtain().apply {
                    what = MediaDecodePolicy.DECODE
                    arg1 = reply.id
                    replyTo = responseCapability(reply)
                    data = MediaDecodeReply.decodeRequestBundle(context, input, output, request)
                },
            )
            requestDispatched = true
            IsolatedMediaDecoder.recordDispatch()
            if (!reply.ready.await(MediaDecodePolicy.DEADLINE_MS, TimeUnit.MILLISECONDS)) {
                retireCurrentWorker()
                return null
            }
            return reply.result?.takeIf { !closed && MediaDecodeReply.validIsolation(it, requireSuccess = true) }
        } catch (interrupted: InterruptedException) {
            if (requestDispatched && !reply.completed.get()) {
                retireCurrentWorker()
            }
            throw interrupted
        } finally {
            pending = null
        }
    }

    private fun retireCurrentWorker() {
        val target =
            synchronized(bindingLock) {
                val current = remote?.takeUnless { closed || bindingLost }
                poisoned = current?.binder?.isBinderAlive == true
                current?.takeIf { poisoned }
            }
        // Never write poison after the death callback has cleared it. A healthy late worker must
        // retire too: completing its request would otherwise cancel the watchdog without reopening admission.
        runCatching { target?.send(Message.obtain().apply { what = MediaDecodePolicy.RETIRE }) }
    }

    internal fun isRequestDispatchedForTest(): Boolean {
        check(dev.ipf.whitenoise.android.BuildConfig.DEBUG)
        return requestDispatched && pending != null
    }

    private fun recordRefusal(
        key: String,
        now: Long,
    ) {
        refusals[key] = now + MediaDecodePolicy.REFUSAL_TTL_MS
        while (refusals.size > MediaDecodePolicy.MAX_REFUSALS) refusals.remove(refusals.keys.first())
    }

    @Suppress("ReturnCount") // Current, late and unsuccessful binding paths have distinct ownership outcomes.
    private fun connect(reply: Reply): Boolean {
        synchronized(bindingLock) {
            if (closed) return false
            if (remote != null) return true
            if (bound) connection?.let(context::unbindService)
            val selected = newConnection()
            connection = selected
            bindingLost = false
            bound =
                context.bindIsolatedService(
                    Intent(context, MediaDecodeService::class.java),
                    Context.BIND_AUTO_CREATE,
                    workerInstanceName(instanceName, bindingSequence.incrementAndGet()),
                    callbackExecutor,
                    selected,
                )
        }
        val connected =
            bound && reply.connected.await(MediaDecodePolicy.DEADLINE_MS, TimeUnit.MILLISECONDS) && remote != null
        if (bound && !connected) {
            synchronized(bindingLock) {
                if (closed) return false
                // Close the race with a callback immediately after the await timed out.
                if (remote != null) return true
                if (!bindingLost) {
                    startupTimedOut = true
                    poisoned = true
                }
            }
        }
        return connected
    }

    /** Copies the decoded pixels; this transport has no operation ticket to recheck. */
    private fun copyPixels(
        result: Bundle,
        output: SharedMemory,
        edge: Int,
    ): Bitmap? = MediaDecodeReply.copyPixelsFromSharedMemory(result, output, edge)

    override fun close() {
        closed = true
        poisoned = true
        sources.close()
        pending?.ready?.countDown()
        pending?.connected?.countDown()
        synchronized(bindingLock) {
            val previous = connection
            connection = null
            if (bound && previous != null) context.unbindService(previous)
            bound = false
            remote = null
        }
        if (callbackThread.isInitialized()) callbacks.quitSafely()
    }

    companion object {
        private val bindingSequence = AtomicInteger()
    }

    private class Reply(
        val id: Int,
    ) {
        val connected = CountDownLatch(1)
        val ready = CountDownLatch(1)
        val completed =
            java.util.concurrent.atomic
                .AtomicBoolean(false)

        @Volatile var result: Bundle? = null
    }
}
