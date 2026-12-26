package dev.ipf.whitenoise.android.media.sandbox

import android.content.Context
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Source capabilities and bounded provider staging, shared by codec and platform-service adapters.
 * [onCleanupFinished] runs on the timer thread, holding no lock, after each cleanup there returns its credit.
 */
internal class MediaSourceAccess(
    private val context: Context,
    private val resources: MediaParentResources? = null,
    private val providerDeadlineMs: Long = MediaDecodePolicy.DEADLINE_MS,
    private val onCleanupFinished: () -> Unit = {},
) : java.io.Closeable {
    @Volatile private var closed = false
    private val sourceTimer =
        lazy {
            java.util.concurrent.Executors
                .newSingleThreadScheduledExecutor()
        }
    private val sourceWatchdog by sourceTimer
    private val activeSource =
        AtomicReference<AtomicReference<AutoCloseable?>?>()
    private val activeCancellation =
        AtomicReference<CancellationSignal?>()

    /**
     * Reserves process-wide provider admission through the block and its cleanup.
     * The watchdog cancels the signal and closes the capability published through the atomic reference;
     * providers may ignore cancellation, so this does not promise a hard return deadline. A read past the deadline
     * does not keep the next one out, see [ProviderAdmission], so one silent provider does not refuse every later read.
     * Retirement or refused admission returns null; the block must close capabilities it opens.
     */
    fun <T> withProviderDeadline(block: (CancellationSignal, AtomicReference<AutoCloseable?>) -> T?): T? =
        withAdmittedProvider { signal, source, _ -> block(signal, source) }

    /**
     * Runs [block] like [withProviderDeadline], also passing the [android.os.SystemClock.elapsedRealtime] instant at
     * which the read's limit ends. That instant is taken on admission and the watchdog fires at it, so a pause before
     * the timer is set or the provider is called shortens the read instead of lengthening it.
     */
    @Suppress("ReturnCount") // Refuse expired or retired provider reads before holding scarce staging admission.
    private fun <T> withAdmittedProvider(
        block: (CancellationSignal, AtomicReference<AutoCloseable?>, Long) -> T?,
    ): T? {
        if (closed) return null
        val admitted = providerAdmission.acquire(providerDeadlineMs) ?: return null
        val deadline = android.os.SystemClock.elapsedRealtime() + providerDeadlineMs
        if (closed) {
            admitted.end()
            return null
        }
        val signal = CancellationSignal()
        val source = AtomicReference<AutoCloseable?>()
        activeSource.set(source)
        activeCancellation.set(signal)
        var timer: java.util.concurrent.ScheduledFuture<*>? = null
        val timerCredit = resources?.task()
        return try {
            timer =
                registerTimeout(deadline) {
                    if (timerCredit == null || timerCredit.start()) {
                        try {
                            runCatching { signal.cancel() }
                            runCatching { source.get()?.close() }
                        } finally {
                            timerCredit?.finish()
                            onCleanupFinished()
                        }
                    }
                }
            if (timer == null) return null
            signal.throwIfCanceled()
            if (closed) null else block(signal, source, deadline)
        } catch (failure: java.io.IOException) {
            // Retirement may close a provider capability while its admitted read is still unwinding.
            if (closed) null else throw failure
        } finally {
            timer?.cancel(false)
            timerCredit?.cancelBeforeStart()
            activeCancellation.compareAndSet(signal, null)
            activeSource.compareAndSet(source, null)
            admitted.end()
        }
    }

    /**
     * Registers a watchdog that runs at [deadline], an [android.os.SystemClock.elapsedRealtime] instant, serializing
     * lazy timer creation against retirement for every source type. Returns null, with no watchdog, when the source is
     * retired or the deadline has already passed, so a read that expired before this point never calls its provider.
     * Provider work and cancellation calls execute outside the registration monitor.
     */
    private fun registerTimeout(
        deadline: Long,
        block: () -> Unit,
    ): java.util.concurrent.ScheduledFuture<*>? =
        // The close transition and lazy executor creation/registration share this monitor.
        // No lock is held over provider work or cancellation RPCs.
        synchronized(this) {
            val remainingMs = deadline - android.os.SystemClock.elapsedRealtime()
            if (closed || remainingMs <= 0L) {
                null
            } else {
                sourceWatchdog.schedule(Runnable(block), remainingMs, TimeUnit.MILLISECONDS)
            }
        }

    /**
     * Borrows a read-only descriptor for a bounded regular file only during [block].
     * Checks both pathname size and opened descriptor size; closes the descriptor on every exit.
     */
    fun <T> withMediaFileInput(
        file: File,
        block: (ParcelFileDescriptor) -> T?,
    ): T? {
        if (closed || !file.isFile || file.length() !in 1..MAX_MEDIA_SOURCE_BYTES) {
            if (!closed && !file.exists()) throw FileNotFoundException("Selected media file unavailable")
            return null
        }
        return own(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)).use { input ->
            if (closed || input.value.statSize !in 1..MAX_MEDIA_SOURCE_BYTES) null else block(input.value)
        }
    }

    /**
     * Borrows a whole read-only selected descriptor directly, or stages the selected byte range.
     * A provider chooses the descriptor's open mode, so one opened for writing is staged rather than
     * handed to a worker that could then modify the provider's file.
     * The caller retains ownership of [input]; a staged descriptor is valid only during [block].
     */
    fun <T> withSelectedMediaInput(
        input: ParcelFileDescriptor,
        offset: Long,
        length: Long,
        block: (ParcelFileDescriptor) -> T?,
    ): T? =
        if (canLendWholeDescriptor(offset, length, input.statSize, descriptorAccessMode(input))) {
            block(input) // Whole read-only files keep the zero-copy video path.
        } else {
            withStagedInput({ writer -> copySelectedMediaSlice(input.fileDescriptor, offset, length, writer) }, block)
        }

    /**
     * Stages bounded provider bytes before invoking [block] with a separate read-only capability.
     * The stream must end within the read's limit, which counts from admission like its timer.
     * Provider admission is released before decoding; the borrowed descriptor closes after the block.
     */
    fun <T> withUriInput(
        resolver: android.content.ContentResolver,
        uri: android.net.Uri,
        block: (ParcelFileDescriptor) -> T?,
    ): T? {
        val staged =
            withAdmittedProvider { signal, opened, deadline ->
                resolver.openAssetFileDescriptor(uri, "r", signal)?.let(::own)?.use { owner ->
                    opened.set(owner)
                    val asset = owner.value
                    // A provider can return after retirement despite cancellation.
                    if (closed || signal.isCanceled) {
                        return@use null
                    }
                    own(asset.createInputStream()).use { sourceOwner ->
                        val source = sourceOwner.value
                        // A stream that stalls past the deadline and then ends may have delivered only half the photo.
                        withStagedInput({ copyBoundedSource(source, it, deadline) && !signal.isCanceled }) { input ->
                            own(ParcelFileDescriptor.dup(input.fileDescriptor))
                        }
                    }
                }
            }
        // Decoder admission/IPC owns the staged capability without occupying provider admission.
        return staged?.use { block(it.value) }
    }

    /**
     * Borrows local files directly and validates content URI ranges under provider admission.
     * Whole files keep the descriptor path; slices are staged. The capability passed to
     * [block] closes on return and does not retain the provider admission slot.
     */
    fun <T> withMediaUriInput(
        resolver: android.content.ContentResolver,
        uri: android.net.Uri,
        block: (ParcelFileDescriptor) -> T?,
    ): T? {
        if (uri.scheme != "content") {
            val filePath = uri.path?.takeIf { uri.scheme == "file" }
            return filePath?.let { withMediaFileInput(File(it), block) }
        }
        val selected =
            withProviderDeadline { signal, opened ->
                resolver.openAssetFileDescriptor(uri, "r", signal)?.let(::own)?.use { owner ->
                    opened.set(owner)
                    val asset = owner.value
                    if (closed || signal.isCanceled) {
                        return@use null
                    }
                    val size = asset.parcelFileDescriptor.statSize
                    val length = if (asset.declaredLength < 0L) size - asset.startOffset else asset.declaredLength
                    if (length > MAX_MEDIA_SOURCE_BYTES || !validMediaRange(size, asset.startOffset, length)) {
                        return@use null
                    }
                    signal.throwIfCanceled()
                    own(ParcelFileDescriptor.dup(asset.fileDescriptor)).use { inputOwner ->
                        withSelectedMediaInput(inputOwner.value, asset.startOffset, length) { slice ->
                            own(ParcelFileDescriptor.dup(slice.fileDescriptor))
                        }
                    }
                }
            }
        // Parsing owns a separate capability; a stuck media service must not hold image-provider admission.
        return selected?.use { block(it.value) }
    }

    /**
     * Stages caller-owned bytes and borrows the resulting descriptor only for [block].
     * This helper does not impose its own byte-array size limit.
     */
    fun <T> withInput(
        bytes: ByteArray,
        block: (ParcelFileDescriptor) -> T,
    ): T? =
        withStagedInput({ writer ->
            writer.write(bytes)
            true
        }, block)

    /**
     * Unlinks the staging pathname before writing while retaining open writer/read capabilities.
     * A false writer result refuses decoding; all handles close and residual paths are removed on exit.
     */
    private fun <T> withStagedInput(
        write: (java.io.OutputStream) -> Boolean,
        block: (ParcelFileDescriptor) -> T?,
    ): T? {
        val directory = File(context.cacheDir, "media-decoder-input").apply { mkdirs() }
        val file = File.createTempFile("source-", ".bin", directory)
        return try {
            own(file.outputStream()).use { writerOwner ->
                val writer = writerOwner.value
                own(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)).use { inputOwner ->
                    val input = inputOwner.value
                    check(file.delete()) // No plaintext pathname survives, even if the app dies during staging.
                    if (write(writer)) {
                        writer.flush()
                        block(input)
                    } else {
                        null
                    }
                }
            }
        } finally {
            file.delete()
        }
    }

    /**
     * Tracks AV capability cleanup when a resource owner is supplied; otherwise preserves direct-close behavior.
     */
    private fun <T : AutoCloseable> own(value: T): MediaParentResource<T> {
        val resource = resources?.own(value) ?: MediaParentResource(value)
        return resource
    }

    /**
     * Retires this source and queues cancellation/closure without holding a monitor over provider RPCs.
     * Tracked cleanup retains admission credit until finished; rejected submission marks ownership uncertain.
     */
    @Synchronized
    @Suppress("TooGenericExceptionCaught") // Rejected cleanup submission must retain every source/resource credit.
    override fun close() {
        if (closed) return
        closed = true
        if (sourceTimer.isInitialized()) {
            val signal = activeCancellation.get()
            val source = activeSource.get()
            val credit = resources?.task()
            try {
                sourceWatchdog.execute {
                    if (credit == null || credit.start()) {
                        try {
                            runCatching { signal?.cancel() }
                            runCatching { source?.get()?.close() }
                            sourceWatchdog.shutdown()
                        } finally {
                            credit?.finish()
                            onCleanupFinished()
                        }
                    }
                }
            } catch (failure: RuntimeException) {
                resources?.uncertain()
                credit?.cancelBeforeStart()
                throw failure
            }
        }
    }

    companion object {
        private val providerAdmission = ProviderAdmission()
    }
}

/**
 * Copies nonempty provider bytes within the image staging byte budget and before [deadline], the
 * [android.os.SystemClock.elapsedRealtime] instant at which the read's limit, counted from admission, ends.
 * A blocking read can outlive the deadline; provider cancellation is handled by the watchdog.
 */
private fun copyBoundedSource(
    source: java.io.InputStream,
    writer: java.io.OutputStream,
    deadline: Long,
): Boolean {
    val chunk = ByteArray(MediaDecodePolicy.STAGING_CHUNK_BYTES)
    var total = 0L
    var count = source.read(chunk)
    while (count > 0) {
        total += count
        if (total > MediaDecodePolicy.MAX_INPUT_BYTES ||
            android.os.SystemClock.elapsedRealtime() > deadline
        ) {
            return false
        }
        writer.write(chunk, 0, count)
        count = source.read(chunk)
    }
    // Checked here too, because the timer that cancels the read can itself be held up by another provider.
    return count < 0 && total > 0L && android.os.SystemClock.elapsedRealtime() <= deadline
}

/** Kernel access mode (`O_RDONLY`, `O_WRONLY` or `O_RDWR`) of [input], or null when it cannot be read. */
private fun descriptorAccessMode(input: ParcelFileDescriptor): Int? =
    runCatching { Os.fcntlInt(input.fileDescriptor, OsConstants.F_GETFL, 0) and OsConstants.O_ACCMODE }.getOrNull()

/** Only an unmodified, whole, read-only descriptor may reach a worker; anything else is staged. */
internal fun canLendWholeDescriptor(
    offset: Long,
    length: Long,
    statSize: Long,
    accessMode: Int?,
): Boolean = offset == 0L && length == statSize && accessMode == OsConstants.O_RDONLY
