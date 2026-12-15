package dev.ipf.whitenoise.android.media.sandbox

import android.content.Context
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SharedMemory
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import java.io.FileDescriptor
import java.io.OutputStream
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sqrt

internal object AnimationFrameProtocol {
    const val DESCRIPTOR = "dev.ipf.whitenoise.media.animation.v1"
    const val STATUS_TRANSACTION = IBinder.FIRST_CALL_TRANSACTION + 1
    const val STATUS_PRIMITIVE_BYTES = 20
    const val CODEC_REJECTED = 1
    const val PLAYBACK_COMPLETED = 2
    const val OPEN = 100
    const val PLAY = 101
    const val PAUSE = 102
    const val ACK = 103
    const val MAX_EDGE = 1080
    const val MAX_REPLY_BYTES = 256
    const val MIN_FRAME_DELAY_MS = 32L
    const val FLAG_COUNT = 3
    const val FRAME_PRIMITIVE_BYTES = 36
}

internal data class AnimationFrameInfo(
    val session: Int,
    val sequence: Long,
    val width: Int,
    val height: Int,
    val isolated: Boolean,
    val internetGranted: Boolean,
    val runtimeInitialized: Boolean,
    val privateCanaryErrno: Int,
)

/** Checks sequence and canvas admission before sending the fixed frame primitives in a one-way Binder transaction. */
internal fun writeAnimationFrame(
    callback: IBinder,
    frame: AnimationFrameInfo,
) {
    // One-way Binder does not propagate a receiver's rejection back to the sender.
    // Validate before even obtaining the Parcel; the receiver independently checks untrusted primitives.
    require(frame.sequence > 0 && ViewerAnimationOutput.fromDimensions(frame.width, frame.height) != null)
    val parcel = Parcel.obtain()
    try {
        parcel.writeInterfaceToken(AnimationFrameProtocol.DESCRIPTOR)
        parcel.writeInt(frame.session)
        parcel.writeLong(frame.sequence)
        parcel.writeInt(frame.width)
        parcel.writeInt(frame.height)
        parcel.writeInt(if (frame.isolated) 1 else 0)
        parcel.writeInt(if (frame.internetGranted) 1 else 0)
        parcel.writeInt(if (frame.runtimeInitialized) 1 else 0)
        parcel.writeInt(frame.privateCanaryErrno)
        check(callback.transact(IBinder.FIRST_CALL_TRANSACTION, parcel, null, IBinder.FLAG_ONEWAY))
    } finally {
        parcel.recycle()
    }
}

/** Accepts only the exact frame primitive layout, bounded canvas, positive sequence, and boolean isolation flags. */
internal fun readAnimationFrame(parcel: Parcel): AnimationFrameInfo {
    require(parcel.dataAvail() <= AnimationFrameProtocol.MAX_REPLY_BYTES)
    parcel.enforceInterface(AnimationFrameProtocol.DESCRIPTOR)
    require(parcel.dataAvail() == AnimationFrameProtocol.FRAME_PRIMITIVE_BYTES)
    val session = parcel.readInt()
    val sequence = parcel.readLong()
    val width = parcel.readInt()
    val height = parcel.readInt()
    val flags =
        IntArray(AnimationFrameProtocol.FLAG_COUNT) {
            val value = parcel.readInt()
            require(value in 0..1)
            value
        }
    val canary = parcel.readInt()
    require(sequence > 0 && ViewerAnimationOutput.fromDimensions(width, height) != null)
    require(parcel.dataAvail() == 0)
    return AnimationFrameInfo(session, sequence, width, height, flags[0] == 1, flags[1] == 1, flags[2] == 1, canary)
}

/** Fixed primitive rejection notice; this is never a worker-death acknowledgement. */
internal data class AnimationStatusInfo(
    val session: Int,
    val reason: Int,
    val isolated: Boolean,
    val internetGranted: Boolean,
    val runtimeInitialized: Boolean,
)

/** Worker side: sends a one-way rejection notice for [AnimationStatusInfo.session] on the status transaction. */
internal fun writeAnimationStatus(
    callback: IBinder,
    status: AnimationStatusInfo,
) {
    // A one-way callback cannot return the host's rejection of an unsupported status reason.
    require(
        status.reason == AnimationFrameProtocol.CODEC_REJECTED ||
            status.reason == AnimationFrameProtocol.PLAYBACK_COMPLETED,
    )
    val parcel = Parcel.obtain()
    try {
        parcel.writeInterfaceToken(AnimationFrameProtocol.DESCRIPTOR)
        parcel.writeInt(status.session)
        parcel.writeInt(status.reason)
        parcel.writeInt(if (status.isolated) 1 else 0)
        parcel.writeInt(if (status.internetGranted) 1 else 0)
        parcel.writeInt(if (status.runtimeInitialized) 1 else 0)
        check(callback.transact(AnimationFrameProtocol.STATUS_TRANSACTION, parcel, null, IBinder.FLAG_ONEWAY))
    } finally {
        parcel.recycle()
    }
}

/**
 * Host side: parses a status reply, rejecting oversized or malformed parcels, any reason other than
 * [AnimationFrameProtocol.CODEC_REJECTED], non-boolean flags and trailing bytes.
 */
internal fun readAnimationStatus(parcel: Parcel): AnimationStatusInfo {
    require(parcel.dataAvail() <= AnimationFrameProtocol.MAX_REPLY_BYTES)
    parcel.enforceInterface(AnimationFrameProtocol.DESCRIPTOR)
    require(parcel.dataAvail() == AnimationFrameProtocol.STATUS_PRIMITIVE_BYTES)
    val session = parcel.readInt()
    val reason = parcel.readInt()
    require(
        reason == AnimationFrameProtocol.CODEC_REJECTED ||
            reason == AnimationFrameProtocol.PLAYBACK_COMPLETED,
    )
    val flags = IntArray(3) { parcel.readInt().also { require(it in 0..1) } }
    require(parcel.dataAvail() == 0)
    return AnimationStatusInfo(session, reason, flags[0] == 1, flags[1] == 1, flags[2] == 1)
}

/**
 * The quarantined source keys of one image session, each until its expiry, holding at most [limit] keys with
 * the oldest dropped first. Every domain lane checks and records refusals at once, so each access holds the
 * ledger's own lock — no admission semaphore serializes them any longer.
 */
internal class MediaRefusalLedger(
    private val limit: Int = MediaDecodePolicy.MAX_REFUSALS,
) {
    private val lock = Any()
    private val expiries = LinkedHashMap<String, Long>()

    /** Whether [key] is still quarantined at [now]. */
    fun refused(
        key: String,
        now: Long,
    ): Boolean = synchronized(lock) { (expiries[key] ?: 0L) > now }

    /** Quarantines [key] until [until] as the newest entry, then drops the oldest keys beyond the bound. */
    fun refuse(
        key: String,
        until: Long,
    ) {
        synchronized(lock) {
            expiries.remove(key)
            expiries[key] = until
            val oldest = expiries.keys.iterator()
            while (expiries.size > limit) {
                oldest.next()
                oldest.remove()
            }
        }
    }

    /** How many keys are held, quarantined or expired. */
    fun size(): Int = synchronized(lock) { expiries.size }

    /** Drops every key for the content whose digest the key ends with [suffix]. */
    private fun forgiveSuffix(suffix: String) {
        synchronized(lock) { expiries.keys.removeAll { it.endsWith(suffix) } }
    }

    init {
        synchronized(live) { live += this }
    }

    companion object {
        // Every session's ledger, held weakly so a retired session's ledger is collected with it.
        private val live: MutableSet<MediaRefusalLedger> = Collections.newSetFromMap(WeakHashMap())

        /**
         * Forgives the content with plaintext digest [sha256Hex] in every session, for a deliberate user Retry: its
         * next decode runs again instead of failing at once for the rest of the cooldown, and a failure quarantines it
         * anew. Automatic decodes of any other content keep their quarantine (#4902).
         */
        fun forgive(sha256Hex: String) {
            val suffix = ":" + sha256Hex.lowercase()
            val ledgers = synchronized(live) { live.toList() }
            ledgers.forEach { it.forgiveSuffix(suffix) }
        }
    }
}

/** Kernel callback identity plus a calibrated, signal-free process-absence observation. */
internal class KernelProcessWitness(
    private val ownUid: Int = Process.myUid(),
    private val ownPid: Int = Process.myPid(),
    private val signal: (Int, Int) -> Unit = Os::kill,
) {
    private var identity: Pair<Int, Int>? = null
    private var calibrated = false
    private var gone = false

    /** Called while the synchronous READY sender is blocked and must still be alive. */
    @Synchronized fun admit(
        uid: Int,
        pid: Int,
    ): Boolean {
        val foreignUid = uid > 0 && uid != ownUid
        val foreignPid = pid > 0 && pid != ownPid
        if (identity != null || !foreignUid || !foreignPid) return false
        identity = uid to pid
        calibrated = observe(pid) == Presence.Alive
        return calibrated
    }

    /** Matches the authenticated isolated UID; an uncalibrated witness cannot accept it. */
    @Synchronized fun acceptsUid(uid: Int): Boolean = calibrated && identity?.first == uid

    /** Matches both authenticated UID and PID so another process cannot reuse the reply capability. */
    @Synchronized fun acceptsCaller(
        uid: Int,
        pid: Int,
    ): Boolean = calibrated && identity?.first == uid && identity?.second == pid

    /** PID reuse, zombies, permission denial and unknown errors remain held without a TTL. */
    @Synchronized fun confirmedGone(): Boolean {
        if (!gone) {
            val pid = identity?.second
            if (pid != null && calibrated) gone = observe(pid) == Presence.Gone
        }
        return gone
    }

    /**
     * Observes the exact calibrated process with the kernel witness; Binder death alone is not process
     * absence.
     */
    private fun observe(pid: Int): Presence =
        try {
            signal(pid, 0)
            Presence.Alive
        } catch (failure: ErrnoException) {
            when (failure.errno) {
                OsConstants.ESRCH -> Presence.Gone
                OsConstants.EPERM, OsConstants.EACCES -> Presence.Alive
                else -> Presence.Unknown
            }
        } catch (_: RuntimeException) {
            Presence.Unknown
        } catch (_: LinkageError) {
            Presence.Unknown
        }

    private enum class Presence { Alive, Gone, Unknown }
}

/** One request and its exclusive input/output capabilities. */
internal data class AutomaticAvInput(
    val input: ParcelFileDescriptor,
    val output: SharedMemory,
    val request: MediaDecodeRequest,
) {
    /** Marshal this operation only after the worker's input-free identity was accepted. */
    fun bundle(context: Context): Bundle =
        MediaDecodeReply.decodeRequestBundle(
            context = context,
            input = input,
            output = output,
            request = request,
            includeAvFields = true,
        )
}

/** One validated reply and whether its absence is attributable to a source refusal. */
internal data class AutomaticAvResult(
    val bundle: Bundle?,
    val refused: Boolean,
    val responded: Boolean,
)

/** The first result of a pair is staged separately from its final reply. */
internal object AutomaticAvPairProtocol {
    const val FIRST_RESULT = IBinder.FIRST_CALL_TRANSACTION + 2
    const val SECOND_INPUT = "sameDomainSecondInput"
}

/** Restricts a batch to inputs fixed by one principal that can already access every byte in that batch. */
@ConsistentCopyVisibility
internal data class AutomaticAvDomain private constructor(
    private val scope: MediaTrustDomain,
    private val principal: String,
) {
    override fun toString(): String = "AutomaticAvDomain"

    companion object {
        /** Bind to the signed sender so a membership change cannot mix different authors' bytes. */
        fun received(
            scope: MediaTrustDomain,
            sender: String,
        ): AutomaticAvDomain? {
            val isHex = sender.all { it in '0'..'9' || it in 'a'..'f' }
            return if (scope is MediaTrustDomain.Conversation && sender.length == PUBKEY_HEX_LENGTH && isHex) {
                AutomaticAvDomain(scope, sender)
            } else {
                null
            }
        }

        /** Restrict local voice notes to the authenticated account's own recordings in one conversation. */
        fun voiceReview(
            account: String?,
            conversation: String,
        ): AutomaticAvDomain? {
            val scope = MediaTrustDomain.conversation(account, conversation)
            return (scope as? MediaTrustDomain.Conversation)?.let { AutomaticAvDomain(it, VOICE_REVIEW) }
        }

        private const val PUBKEY_HEX_LENGTH = 64
        private const val VOICE_REVIEW = "private-voice-review"
    }
}

/** A provider subrange becomes its own descriptor capability, without exposing the surrounding file. */
internal fun copySelectedMediaSlice(
    input: FileDescriptor,
    offset: Long,
    length: Long,
    output: OutputStream,
): Boolean {
    val chunk = ByteArray(MediaDecodePolicy.STAGING_CHUNK_BYTES)
    val deadline = SystemClock.elapsedRealtime() + MediaDecodePolicy.DEADLINE_MS
    var copied = 0L
    while (copied < length && SystemClock.elapsedRealtime() <= deadline) {
        val count = Os.pread(input, chunk, 0, minOf(chunk.size.toLong(), length - copied).toInt(), offset + copied)
        if (count <= 0) return false
        output.write(chunk, 0, count)
        copied += count
    }
    return copied == length
}

internal const val VIEWER_SVG_SOURCE_EDGE = 8192
private const val MIN_VIEWER_SVG_EXTENT = 0.000001
private const val SVG_BOTTOM_COMPONENT_INDEX = 3
private const val MAX_VIEWER_SVG_PIXELS = 4_194_304L

/** Fractional original-document units; raster source-pixel regions remain integers. */
internal data class ViewerSvgRegion(
    val left: Double,
    val top: Double,
    val right: Double,
    val bottom: Double,
) {
    val width: Double get() = right - left
    val height: Double get() = bottom - top

    /** The sub-micro-unit floor bounds Canvas transforms, well below a 1-unit document at 1024x zoom. */
    fun validFor(
        sourceWidth: Int,
        sourceHeight: Int,
    ): Boolean =
        left.isFinite() &&
            top.isFinite() &&
            right.isFinite() &&
            bottom.isFinite() &&
            left >= 0.0 &&
            top >= 0.0 &&
            right <= sourceWidth &&
            bottom <= sourceHeight &&
            width >= MIN_VIEWER_SVG_EXTENT &&
            height >= MIN_VIEWER_SVG_EXTENT
}

/** Reject omitted or substituted primitive types rather than using Bundle's zero/default conversions. */
@Suppress("DEPRECATION") // Raw primitive-type validation precedes any typed Bundle read.
internal fun readViewerSvgRegion(data: Bundle): ViewerSvgRegion {
    val names = listOf("svgLeft", "svgTop", "svgRight", "svgBottom")
    val values = names.map { name -> data.get(name).also { require(it is Double) } as Double }
    return ViewerSvgRegion(values[0], values[1], values[2], values[SVG_BOTTOM_COMPONENT_INDEX]).also {
        require(it.validFor(VIEWER_SVG_SOURCE_EDGE, VIEWER_SVG_SOURCE_EDGE))
    }
}

/** A rectangular SVG output budget shared by the host transport and permissionless renderer. */
internal data class ViewerSvgTarget(
    val width: Int,
    val height: Int,
) {
    val capacity: Int get() = width * height * Int.SIZE_BYTES
}

/**
 * Covers the requested long edge without rounding away a screen pixel, then bounds oversized
 * viewports to 4 Mpx (16 MiB ARGB). The cap applies to the rectangle, never an edge-squared buffer.
 * Invalid source coordinates and output edges fail before any shared-memory or bitmap allocation.
 */
internal fun ViewerSvgRegion.targetSize(edge: Int): ViewerSvgTarget? {
    if (edge !in 1..MediaDecodePolicy.MAX_EDGE || !validFor(VIEWER_SVG_SOURCE_EDGE, VIEWER_SVG_SOURCE_EDGE)) return null
    val ratio = edge.toDouble() / maxOf(width, height)
    var pixelsWide = ceil(width * ratio).toInt().coerceIn(1, edge)
    var pixelsHigh = ceil(height * ratio).toInt().coerceIn(1, edge)
    val pixels = pixelsWide.toLong() * pixelsHigh
    if (pixels > MAX_VIEWER_SVG_PIXELS) {
        val factor = sqrt(MAX_VIEWER_SVG_PIXELS.toDouble() / pixels)
        pixelsWide = floor(pixelsWide * factor).toInt().coerceAtLeast(1)
        pixelsHigh = floor(pixelsHigh * factor).toInt().coerceAtLeast(1)
    }
    return ViewerSvgTarget(pixelsWide, pixelsHigh).takeIf {
        pixelsWide.toLong() * pixelsHigh <= MAX_VIEWER_SVG_PIXELS
    }
}
