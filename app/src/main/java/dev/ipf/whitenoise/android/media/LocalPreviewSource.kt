package dev.ipf.whitenoise.android.media

import android.content.ContentResolver
import android.content.Context
import android.content.res.AssetFileDescriptor
import android.net.Uri
import android.os.CancellationSignal
import android.os.OperationCanceledException
import dev.ipf.whitenoise.android.media.sandbox.MediaSourceAccess
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException

/**
 * Largest GIF or WebP the composer reads to preview a picked or shared source, 8 MiB.
 *
 * A presentation ceiling only: it bounds what Android copies into memory before admission and says
 * nothing about what MDK uploads or acquires.
 */
internal const val LOCAL_PREVIEW_SOURCE_MAX_BYTES: Int = 8 * 1024 * 1024

private const val PREVIEW_SIGNATURE_BYTES = 12
private const val PREVIEW_READ_CHUNK_BYTES = 64 * 1024

/**
 * Which decoder a locally picked or shared image may reach, decided from its bytes alone.
 *
 * Provider MIME types, file names and dimensions are never consulted, so a GIF presented as a JPEG
 * is still admitted or refused as a GIF.
 */
internal sealed interface LocalPreviewSource {
    /** An admitted GIF or animated WebP; [bytes] is the complete source for the animated decoder. */
    class Animation(
        val bytes: ByteArray,
    ) : LocalPreviewSource

    /** Not an animation container, or a still WebP that passed the full walk: the sampled still path may run. */
    data object Still : LocalPreviewSource

    /**
     * A recognized GIF or WebP that is malformed, over an admission limit or over the byte ceiling,
     * or a source that could not be read. No decoder, animated or still, may see it.
     */
    data object Refused : LocalPreviewSource
}

/**
 * Reads [open] just far enough to classify it. Only a GIF or WebP signature leads to reading the whole
 * source, and never more than [maxBytes] of it; every other format costs a twelve-byte header read.
 * The stream is always closed. A source that cannot be opened or read, for any provider failure, is
 * [LocalPreviewSource.Refused]; cancellation is never swallowed. [ensureActive] runs before every chunk so
 * cancellation stops the copy.
 */
@Suppress("TooGenericExceptionCaught") // A content provider can fail with any runtime exception, all meaning refused.
internal fun readLocalPreviewSource(
    open: () -> InputStream?,
    maxBytes: Int = LOCAL_PREVIEW_SOURCE_MAX_BYTES,
    ensureActive: () -> Unit = {},
): LocalPreviewSource =
    try {
        open()?.use { input -> classifyPreviewStream(input, maxBytes, ensureActive) } ?: LocalPreviewSource.Refused
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: IOException) {
        LocalPreviewSource.Refused
    } catch (_: RuntimeException) {
        LocalPreviewSource.Refused
    }

/**
 * Classifies [uri] through the process-wide [MediaSourceAccess] provider admission gate and releases
 * provider admission before returning, so decoder IPC never overlaps provider admission.
 *
 * Coroutine cancellation retires the active [MediaSourceAccess] handle, signalling the provider's
 * [CancellationSignal] and closing any opened descriptor. Local `file://` URIs read the local file
 * directly without occupying content-provider admission.
 */
internal fun readLocalPreviewSource(
    context: Context,
    uri: Uri,
    job: Job? = null,
    maxBytes: Int = LOCAL_PREVIEW_SOURCE_MAX_BYTES,
    withAsset: (
        ContentResolver,
        Uri,
        CancellationSignal,
        (AssetFileDescriptor) -> LocalPreviewSource?,
    ) -> LocalPreviewSource? = ::useProviderAsset,
): LocalPreviewSource =
    if (uri.scheme == "file") {
        uri.path?.let { readFilePreviewSource(File(it), job, maxBytes) } ?: LocalPreviewSource.Refused
    } else {
        readProviderPreviewSource(context, uri, job, maxBytes, withAsset)
    }

/** Classifies a local `file://` preview source directly without occupying content-provider admission. */
@Suppress("TooGenericExceptionCaught") // Local file failure maps to refused just like provider failure.
private fun readFilePreviewSource(
    file: File,
    job: Job?,
    maxBytes: Int,
): LocalPreviewSource =
    try {
        job?.ensureActive()
        file.inputStream().use { input -> classifyPreviewStream(input, maxBytes) { job?.ensureActive() } }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: IOException) {
        LocalPreviewSource.Refused
    } catch (_: RuntimeException) {
        LocalPreviewSource.Refused
    }

/** Opens [uri] with [signal] and hands its descriptor to [block], closing the descriptor on every exit. */
private fun useProviderAsset(
    resolver: ContentResolver,
    uri: Uri,
    signal: CancellationSignal,
    block: (AssetFileDescriptor) -> LocalPreviewSource?,
): LocalPreviewSource? = resolver.openAssetFileDescriptor(uri, "r", signal)?.use(block)

/**
 * Classifies a provider-backed [uri] under [MediaSourceAccess] admission, wiring coroutine cancellation
 * to immediate signal/descriptor retirement and clearing only interrupts delivered by this cancellation hook.
 */
@Suppress("TooGenericExceptionCaught") // A content provider can fail with any runtime exception, all meaning refused.
private fun readProviderPreviewSource(
    context: Context,
    uri: Uri,
    job: Job?,
    maxBytes: Int,
    withAsset: (
        ContentResolver,
        Uri,
        CancellationSignal,
        (AssetFileDescriptor) -> LocalPreviewSource?,
    ) -> LocalPreviewSource?,
): LocalPreviewSource {
    job?.ensureActive()
    val resolver = context.contentResolver
    MediaSourceAccess(context).use { sources ->
        val threadLock = Any()
        var runningThread: Thread? = Thread.currentThread()
        var interruptedByCancellation = false
        // Child job completes as soon as the caller enters Cancelling, even while the blocking IO call is in flight.
        val cancellationWatcher = job?.let { Job(parent = it) }
        val cancelHook =
            cancellationWatcher?.invokeOnCompletion { cause ->
                if (cause == null) return@invokeOnCompletion
                sources.close()
                synchronized(threadLock) {
                    val thread = runningThread ?: return@synchronized
                    interruptedByCancellation = true
                    thread.interrupt()
                }
            }
        return try {
            val classified =
                sources.withProviderDeadline { signal, opened ->
                    job?.ensureActive()
                    openAndClassifyProviderAsset(resolver, uri, maxBytes, signal, opened, job, withAsset)
                }
            job?.ensureActive()
            classified ?: LocalPreviewSource.Refused
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: InterruptedException) {
            job?.ensureActive()
            LocalPreviewSource.Refused
        } catch (_: IOException) {
            job?.ensureActive()
            LocalPreviewSource.Refused
        } catch (_: RuntimeException) {
            job?.ensureActive()
            LocalPreviewSource.Refused
        } finally {
            val shouldClearInterrupt =
                synchronized(threadLock) {
                    runningThread = null
                    interruptedByCancellation
                }
            cancelHook?.dispose()
            cancellationWatcher?.complete()
            // Clear only an interrupt we delivered for coroutine cancellation so caller interrupts stay intact.
            if (shouldClearInterrupt) Thread.interrupted()
        }
    }
}

/** Opens the provider descriptor under [signal], tracks it in [opened], and classifies its stream. */
@Suppress("LongParameterList") // Internal provider-classification helper forwarding open, signal, and job hooks.
private fun openAndClassifyProviderAsset(
    resolver: ContentResolver,
    uri: Uri,
    maxBytes: Int,
    signal: CancellationSignal,
    opened: AtomicReference<AutoCloseable?>,
    job: Job?,
    withAsset: (
        ContentResolver,
        Uri,
        CancellationSignal,
        (AssetFileDescriptor) -> LocalPreviewSource?,
    ) -> LocalPreviewSource?,
): LocalPreviewSource? =
    withAsset(resolver, uri, signal) { asset ->
        opened.set(asset)
        if (signal.isCanceled) return@withAsset null
        asset.createInputStream().use { input ->
            opened.set(input)
            if (signal.isCanceled) return@use null
            classifyPreviewStream(input, maxBytes) {
                if (signal.isCanceled) throw OperationCanceledException()
                job?.ensureActive()
            }
        }
    }

/** Classifies an open [input]; the caller owns closing it. */
private fun classifyPreviewStream(
    input: InputStream,
    maxBytes: Int,
    ensureActive: () -> Unit,
): LocalPreviewSource {
    val header = ByteArray(PREVIEW_SIGNATURE_BYTES)
    var headerLength = 0
    while (headerLength < header.size) {
        val read = input.read(header, headerLength, header.size - headerLength)
        if (read < 0) break
        headerLength += read
    }
    val prefix = header.copyOf(headerLength)
    val animationCandidate = isGif(prefix) || isWebp(prefix)
    val source = if (animationCandidate) readBoundedSource(input, prefix, maxBytes, ensureActive) else null
    return when {
        !animationCandidate -> LocalPreviewSource.Still
        source == null -> LocalPreviewSource.Refused
        else ->
            when (admitAnimationSource(source)) {
                is AnimationSourceAdmission.Admitted -> LocalPreviewSource.Animation(source)
                is AnimationSourceAdmission.Refused -> LocalPreviewSource.Refused
                AnimationSourceAdmission.NotAnimation -> LocalPreviewSource.Still
            }
    }
}

/** Reads the rest of [input] after [prefix], or null as soon as the source would pass [maxBytes]. */
private fun readBoundedSource(
    input: InputStream,
    prefix: ByteArray,
    maxBytes: Int,
    ensureActive: () -> Unit,
): ByteArray? {
    val source = ByteArrayOutputStream(minOf(maxBytes, PREVIEW_READ_CHUNK_BYTES))
    source.write(prefix)
    val chunk = ByteArray(PREVIEW_READ_CHUNK_BYTES)
    var withinCeiling = source.size() <= maxBytes
    while (withinCeiling) {
        ensureActive()
        val read = input.read(chunk)
        if (read < 0) break
        withinCeiling = source.size() + read <= maxBytes
        if (withinCeiling) source.write(chunk, 0, read)
    }
    return source.toByteArray().takeIf { withinCeiling }
}

/** Runs [decode] on the animated decoder only for an admitted animation; any other source returns null. */
internal fun <T : Any> decodeLocalPreviewAnimation(
    source: LocalPreviewSource,
    decode: (ByteArray) -> T?,
): T? = (source as? LocalPreviewSource.Animation)?.let { decode(it.bytes) }

/**
 * Runs [decode] on the sampled still decoder unless the source was refused. An admitted animation may
 * still reach it, which shows the first frame of an already admitted canvas.
 */
internal fun <T : Any> decodeLocalPreviewStill(
    source: LocalPreviewSource,
    decode: () -> T?,
): T? = if (source === LocalPreviewSource.Refused) null else decode()
