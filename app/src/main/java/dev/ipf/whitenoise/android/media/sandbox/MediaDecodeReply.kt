package dev.ipf.whitenoise.android.media.sandbox

import android.Manifest
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Messenger
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SharedMemory
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import java.io.File
import java.security.MessageDigest
import java.util.Locale

internal const val MEDIA_REPLY_DESCRIPTOR = "dev.ipf.whitenoise.media.pixels.v4"
private const val MIN_MEDIA_REPLY_BYTES = 92

/** Worker replies contain only explicitly read primitives, never arbitrary parcelable objects. */
internal fun sendMediaDecodeReply(
    callback: IBinder,
    id: Int,
    result: Bundle,
    synchronous: Boolean = false,
    transaction: Int = IBinder.FIRST_CALL_TRANSACTION,
) {
    val parcel = Parcel.obtain()
    val response = if (synchronous) Parcel.obtain() else null
    try {
        parcel.writeInterfaceToken(MEDIA_REPLY_DESCRIPTOR)
        parcel.writeInt(id)
        writeMediaDecodePayload(parcel, result)
        val flags = if (synchronous) 0 else IBinder.FLAG_ONEWAY
        val accepted = callback.transact(transaction, parcel, response, flags)
        if (synchronous) {
            val acknowledgement = checkNotNull(response)
            check(accepted && acknowledgement.dataAvail() == 0 && !acknowledgement.hasFileDescriptors())
        }
    } finally {
        parcel.recycle()
        response?.recycle()
    }
}

/**
 * Writes the fixed primitive field order; no Bundle or arbitrary Parcelable crosses this wire.
 */
private fun writeMediaDecodePayload(
    parcel: Parcel,
    result: Bundle,
) {
    parcel.writeInt(if (result.getBoolean("success")) 1 else 0)
    parcel.writeInt(if (result.getBoolean("imageRejected")) 1 else 0)
    parcel.writeInt(if (result.getBoolean("isolated")) 1 else 0)
    parcel.writeInt(if (result.getBoolean("internetGranted")) 1 else 0)
    parcel.writeInt(if (result.getBoolean("runtimeInitialized")) 1 else 0)
    parcel.writeInt(if (result.getBoolean("privateCanaryDenied")) 1 else 0)
    parcel.writeInt(result.getInt("privateCanaryErrno"))
    parcel.writeInt(result.getInt("inputWriteErrno", -1))
    parcel.writeInt(result.getInt("width"))
    parcel.writeInt(result.getInt("height"))
    parcel.writeInt(result.getInt("orientation"))
    parcel.writeString(result.getString("mime").orEmpty().take(MediaDecodePolicy.MAX_MIME_CHARS))
    parcel.writeInt(result.getInt("sourceWidth"))
    parcel.writeInt(result.getInt("sourceHeight"))
    parcel.writeLong(result.getLong("duration"))
    parcel.writeInt(if (result.getBoolean("pixels")) 1 else 0)
    for (key in listOf("pdfStatus", "pdfPages", "pdfWidth", "pdfHeight")) parcel.writeInt(result.getInt(key))
    parcel.writeFloatArray(result.getFloatArray("waveform"))
}

/**
 * Reads and bounds primitive metadata and normalized waveform samples, rejecting trailing bytes.
 * The caller validates transaction identity, descriptor presence and outer parcel size separately.
 */
internal fun readMediaDecodeReply(parcel: Parcel): Bundle {
    require(parcel.dataAvail() >= MIN_MEDIA_REPLY_BYTES)
    val result = Bundle()
    result.putBoolean("success", readMediaBoolean(parcel))
    result.putBoolean("imageRejected", readMediaBoolean(parcel))
    result.putBoolean("isolated", readMediaBoolean(parcel))
    result.putBoolean("internetGranted", readMediaBoolean(parcel))
    result.putBoolean("runtimeInitialized", readMediaBoolean(parcel))
    result.putBoolean("privateCanaryDenied", readMediaBoolean(parcel))
    result.putInt("privateCanaryErrno", parcel.readInt())
    result.putInt("inputWriteErrno", parcel.readInt())
    result.putInt("width", parcel.readInt())
    result.putInt("height", parcel.readInt())
    val orientation = parcel.readInt()
    require(orientation == 0 || orientation in 1..MediaDecodePolicy.MAX_EXIF_ORIENTATION)
    result.putInt("orientation", orientation)
    val mime = parcel.readString().orEmpty()
    require(mime.length <= MediaDecodePolicy.MAX_MIME_CHARS)
    result.putString("mime", mime)
    val sourceWidth = parcel.readInt()
    val sourceHeight = parcel.readInt()
    require((sourceWidth == 0 && sourceHeight == 0) || MediaDecodePolicy.sourceAllowed(sourceWidth, sourceHeight))
    result.putInt("sourceWidth", sourceWidth)
    result.putInt("sourceHeight", sourceHeight)
    val duration = parcel.readLong()
    require(duration in 0..MAX_MEDIA_DURATION_MS)
    result.putLong("duration", duration)
    result.putBoolean("pixels", readMediaBoolean(parcel))
    val pdfStatus = parcel.readInt()
    val pdfPages = parcel.readInt()
    val pdfWidth = parcel.readInt()
    val pdfHeight = parcel.readInt()
    require(pdfStatus in 0..1 && pdfPages in 0..PdfPagePolicy.MAX_PAGES)
    require(
        (pdfWidth == 0 && pdfHeight == 0) ||
            PdfPagePolicy.size(
                pdfWidth.toDouble(),
                pdfHeight.toDouble(),
                1,
            ) != null,
    )
    result.putInt("pdfStatus", pdfStatus)
    result.putInt("pdfPages", pdfPages)
    result.putInt("pdfWidth", pdfWidth)
    result.putInt("pdfHeight", pdfHeight)
    val count = parcel.readInt()
    require(count == -1 || count == dev.ipf.whitenoise.android.audio.AudioWaveformExtractor.BARS)
    if (count == dev.ipf.whitenoise.android.audio.AudioWaveformExtractor.BARS) {
        require(parcel.dataAvail() == count * Float.SIZE_BYTES)
        val waveform = FloatArray(count) { parcel.readFloat() }
        require(waveform.all { it.isFinite() && it in 0f..1f })
        result.putFloatArray("waveform", waveform)
    }
    require(parcel.dataAvail() == 0)
    return result
}

/**
 * Accepts only the wire integers zero and one; malformed boolean values throw.
 */
private fun readMediaBoolean(parcel: Parcel): Boolean = parcel.readInt().also { require(it in 0..1) } == 1

/** Actual isolated-UID callback corruption for debug instrumentation, never a production command. */
@Suppress("MagicNumber") // Four controlled malformed-frame fixtures, available only through debug dispatch.
internal fun sendMalformedMediaReply(
    callback: IBinder,
    id: Int,
    mode: Int,
) {
    val parcel = Parcel.obtain()
    try {
        parcel.writeInterfaceToken(MEDIA_REPLY_DESCRIPTOR)
        parcel.writeInt(if (mode == 1) id + 1 else id)
        when (mode) {
            2 -> parcel.writeInt(1) // Truncated primitive frame.
            3 -> parcel.writeByteArray(ByteArray(MediaDecodePolicy.MAX_REPLY_BYTES))
            4 -> {
                // Keep the rest of the frame complete so rejection reaches the boolean guard.
                val start = parcel.dataPosition()
                writeMediaDecodePayload(parcel, Bundle().apply { putBoolean("isolated", true) })
                val end = parcel.dataPosition()
                parcel.setDataPosition(start)
                parcel.writeInt(7)
                parcel.setDataPosition(end)
            }
        }
        callback.transact(IBinder.FIRST_CALL_TRANSACTION, parcel, null, IBinder.FLAG_ONEWAY)
    } finally {
        parcel.recycle()
    }
}

/** Shared IPC, pixel-copy, canary and isolation helpers across isolated media workers and transports. */
internal object MediaDecodeReply {
    private const val CANARY_FILE = "media-containment-canary"
    private const val CANARY_SUFFIX = "/files/$CANARY_FILE"
    private val CANARY_DENIED_ERRNOS = setOf(OsConstants.EACCES, OsConstants.EPERM, OsConstants.ENOENT)

    /** Copies a validated reply's pixels out of [output], or returns null when [current] reports the caller stale. */
    @Suppress("TooGenericExceptionCaught") // Failed copies recycle their allocation before propagation.
    fun copyPixelsFromSharedMemory(
        result: Bundle,
        output: SharedMemory,
        edge: Int,
        current: () -> Boolean = { true },
    ): Bitmap? {
        val width = result.getInt("width")
        val height = result.getInt("height")
        val count = if (current()) MediaDecodePolicy.pixelBytes(width, height, edge, output.size) else null
        if (count == null || !output.setProtect(OsConstants.PROT_READ)) return null
        val pixels = output.mapReadOnly()
        return try {
            pixels.limit(count)
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                check(bitmap.byteCount == count)
                bitmap.copyPixelsFromBuffer(pixels)
                if (current()) bitmap else null.also { bitmap.recycle() }
            } catch (failure: Exception) {
                bitmap.recycle()
                throw failure
            }
        } finally {
            SharedMemory.unmap(pixels)
        }
    }

    /** Whether [result] came from an isolated, network-less worker, and succeeded when [requireSuccess] is set. */
    fun validIsolation(
        result: Bundle,
        requireSuccess: Boolean = false,
    ): Boolean {
        val isolated = result.getInt("uid") != Process.myUid() && result.getBoolean("isolated")
        val restricted = !result.getBoolean("internetGranted") && !result.getBoolean("runtimeInitialized")
        return (!requireSuccess || result.getBoolean("success")) && isolated && restricted
    }

    /** A reply is evidence of rejection only for a still decode whose isolated worker returned an explicit failure. */
    fun rejectedImage(
        request: MediaDecodeRequest,
        result: Bundle,
    ): Boolean =
        request.operation == MediaDecodePolicy.DECODE &&
            !result.getBoolean("success") &&
            result.getBoolean("imageRejected") &&
            validIsolation(result)

    /** Lends the fixed containment canary path to the worker in debug builds only, when the canary exists. */
    fun putDebugCanaryPath(
        bundle: Bundle,
        context: Context,
    ) {
        if (BuildConfig.DEBUG) {
            val canary = File(context.filesDir, CANARY_FILE)
            if (canary.isFile) bundle.putString("canaryPath", canary.absolutePath)
        }
    }

    /** Tests only the fixed debug canary suffix and reports a bounded errno without disclosing file contents. */
    fun readDebugCanaryErrno(path: String?): Int {
        val validPath = path?.takeIf { it.endsWith(CANARY_SUFFIX) }
        if (!BuildConfig.DEBUG || validPath == null) return -1
        return try {
            Os.close(Os.open(validPath, OsConstants.O_RDONLY, 0))
            0
        } catch (failure: ErrnoException) {
            failure.errno
        }
    }

    /** Checks the selected descriptor write denial only for debug qualification; release builds do not write. */
    fun readOnlyInputErrno(input: ParcelFileDescriptor): Int {
        if (!BuildConfig.DEBUG) return -1
        return try {
            Os.write(input.fileDescriptor, byteArrayOf(0), 0, 1)
            0
        } catch (failure: ErrnoException) {
            failure.errno
        }
    }

    /** Collects only fixed isolation and debug denial diagnostics, without user media or account data. */
    fun workerIsolationBundle(
        service: Service,
        canaryPath: String?,
        includeUid: Boolean = false,
    ): Bundle =
        Bundle().apply {
            if (includeUid) putInt("uid", Process.myUid())
            putBoolean("isolated", Process.isIsolated())
            val errno = readDebugCanaryErrno(canaryPath)
            putInt("privateCanaryErrno", errno)
            putBoolean("privateCanaryDenied", errno in CANARY_DENIED_ERRNOS)
            val app = service.application as WhiteNoiseApplication
            putBoolean("runtimeInitialized", app.initializedAppState() != null)
            val permission = service.checkSelfPermission(Manifest.permission.INTERNET)
            putBoolean("internetGranted", permission == PackageManager.PERMISSION_GRANTED)
        }

    /** Builds one decode request bundle; [includeAvFields] selects audio/video fields over the PDF page field. */
    fun decodeRequestBundle(
        context: Context,
        input: ParcelFileDescriptor,
        output: SharedMemory,
        request: MediaDecodeRequest,
        includeAvFields: Boolean = false,
    ): Bundle =
        Bundle().apply {
            putDebugCanaryPath(this, context)
            putInt("version", MediaDecodePolicy.VERSION)
            putInt("operation", request.operation)
            putInt("edge", request.edge)
            putBoolean("oriented", request.option)
            if (includeAvFields) {
                putLong("positionUs", request.positionUs)
                putBoolean("playbackColors", request.playbackColors)
            } else {
                putInt("pdfPage", request.pdfPage)
            }
            putLong("offset", request.offset)
            putLong("length", request.length ?: input.statSize)
            request.svgRegion?.let {
                check(request.operation == MediaDecodePolicy.VIEWER_SVG_REGION && request.region == null)
                putDouble("svgLeft", it.left)
                putDouble("svgTop", it.top)
                putDouble("svgRight", it.right)
                putDouble("svgBottom", it.bottom)
            }
            request.region?.let {
                putInt("left", it.left)
                putInt("top", it.top)
                putInt("right", it.right)
                putInt("bottom", it.bottom)
            }
            putParcelable("input", input)
            putParcelable("output", output)
        }

    /**
     * Receives one reply for [expectedId] while [isAdmitted] holds. The caller owns atomic reply consumption: [onReply]
     * decides whether this reply is accepted.
     */
    fun oneShotReplyMessenger(
        expectedId: Int,
        isAdmitted: () -> Boolean,
        onReply: (Bundle?) -> Boolean,
    ): Messenger =
        Messenger(
            object : Binder() {
                @Suppress("ReturnCount") // Reject unrelated, oversized or retired callback capabilities before parsing.
                override fun onTransact(
                    code: Int,
                    data: Parcel,
                    reply: Parcel?,
                    flags: Int,
                ): Boolean {
                    if (code != IBinder.FIRST_CALL_TRANSACTION) return super.onTransact(code, data, reply, flags)
                    if (!isAdmitted() || data.dataAvail() > MediaDecodePolicy.MAX_REPLY_BYTES) return false
                    val result =
                        try {
                            data.enforceInterface(MEDIA_REPLY_DESCRIPTOR)
                            if (data.readInt() != expectedId) return false
                            readMediaDecodeReply(data).apply { putInt("uid", Binder.getCallingUid()) }
                        } catch (_: RuntimeException) {
                            null
                        }
                    return onReply(result)
                }
            },
        )

    /** Lowercase hex SHA-256 digest of [bytes]. */
    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(Locale.US, it) }

    /**
     * Routes a binding's callbacks: [onConnected] for the endpoint, [onUnavailable] for disconnect and binding
     * death, and [onNull] for a null binding. Callers keep their own generation and retirement policy in these
     * callbacks.
     */
    fun serviceConnection(
        onConnected: (IBinder) -> Unit,
        onUnavailable: () -> Unit,
        onNull: () -> Unit = onUnavailable,
    ): ServiceConnection =
        object : ServiceConnection {
            override fun onServiceConnected(
                name: ComponentName,
                service: IBinder,
            ) = onConnected(service)

            override fun onServiceDisconnected(name: ComponentName) = onUnavailable()

            override fun onBindingDied(name: ComponentName) = onUnavailable()

            override fun onNullBinding(name: ComponentName) = onNull()
        }
}
