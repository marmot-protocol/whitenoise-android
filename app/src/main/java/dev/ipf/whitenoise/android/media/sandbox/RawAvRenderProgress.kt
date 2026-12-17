package dev.ipf.whitenoise.android.media.sandbox

import android.media.AudioAttributes
import kotlinx.coroutines.CancellationException

/** Snapshot of current source/control generations and presentation settings for the renderer. */
internal data class RawAvPlaybackIntent(
    val alive: Boolean,
    val playing: Boolean,
    val activation: Long,
    val seek: Long,
    val positionUs: Long,
    val speed: Float,
    val gain: Float,
    val attributes: AudioAttributes,
)

/** Stream contract owned by [RawAvRenderSession]; production adapts [IsolatedAvStream]. */
internal interface RawAvStream {
    val info: AvStreamInfo

    /** Attaches playback diagnostics for [activation] once the stream is open. */
    fun observeReady(
        observation: RawAvPlaybackObservation,
        activation: Long,
    )

    /** Reads one decoded frame from [track], borrowing video bitmaps from [bitmaps]. */
    fun read(
        track: Int,
        bitmaps: RawVideoBitmaps,
    ): AvStreamFrame

    /** Seeks the stream to [positionUs] microseconds. */
    fun seek(positionUs: Long)

    /** Parks the idle stream for up to [idleMs] milliseconds for warm resume. */
    fun park(idleMs: Long)

    /** Claims a parked stream if still alive; returns false when already retired. */
    fun unpark(): Boolean

    /** Closes the stream and releases its underlying worker resources. */
    fun close()
}

/** Adapts the production isolated decoder stream to [RawAvStream]. */
internal class IsolatedRawAvStream(
    private val delegate: IsolatedAvStream,
) : RawAvStream {
    override val info: AvStreamInfo get() = delegate.info

    /** Forwards diagnostics readiness to the isolated stream. */
    override fun observeReady(
        observation: RawAvPlaybackObservation,
        activation: Long,
    ) = delegate.observeReady(observation, activation)

    /** Forwards a preferred-track read to the isolated stream. */
    override fun read(
        track: Int,
        bitmaps: RawVideoBitmaps,
    ): AvStreamFrame = delegate.read(track, bitmaps)

    /** Forwards a seek request to the isolated stream. */
    override fun seek(positionUs: Long) = delegate.seek(positionUs)

    /** Parks the underlying isolated stream for warm resume. */
    override fun park(idleMs: Long) = delegate.park(idleMs)

    /** Unparks the underlying isolated stream if still healthy. */
    override fun unpark(): Boolean = delegate.unpark()

    /** Closes the underlying isolated stream. */
    override fun close() = delegate.close()
}

/** Waits for preparation; a stopped activation's cancelled future exits without failing playback. */
internal fun awaitPreparedIfCurrent(
    owner: RawAvRenderOwner,
    activation: Long,
    isCurrent: (Long) -> Boolean,
): Boolean =
    try {
        owner.awaitPrepared()
        isCurrent(activation)
    } catch (cancelled: CancellationException) {
        if (isCurrent(activation)) throw cancelled
        false
    }

/** One frozen reserve through the presentation horizon, with extra lead for the mixer when available. */
internal class RawAvAudioReserve(
    presentationTargetUs: Long,
    mixerTargetUs: Long,
) {
    private val minimumUs = presentationTargetUs.coerceAtMost(AvStreamProtocol.MAX_DURATION_US)
    val targetUs = maxOf(minimumUs, mixerTargetUs).coerceAtMost(AvStreamProtocol.MAX_DURATION_US)

    fun trackFor(bufferedUs: Long): Int =
        if (bufferedUs < minimumUs) {
            AvStreamProtocol.AUDIO_TRACK
        } else {
            AvStreamProtocol.AUDIO_RESERVE_TRACK
        }
}

/** Holds one bounded PCM write until the audio device accepts its frames and any preceding gap. */
internal class RawAvPendingPcm(
    val frame: AvStreamFrame.Audio,
    var offset: Int,
    val limit: Int,
    val timestampUs: Long,
    var gapFrames: Long,
    var silence: ByteArray? = null,
) {
    val initialOffset = offset
}

/** Tracks decoded output owned by one render pass, including the frames around its seek target. */
internal class RawAvRenderProgress(
    var targetUs: Long,
    var videoEnded: Boolean,
    var audioEnded: Boolean,
) {
    var lastVideoPts = -1L
    var lastVideoDelta = 33_333L
    var audioEndUs = targetUs
    var audioReserveDeferred = false
    var prerollAudioUs = Long.MIN_VALUE
    var video: AvStreamFrame.Video? = null
    private var preroll: AvStreamFrame.Video? = null
    private var followingVideo: AvStreamFrame.Video? = null
    var audio: RawAvPendingPcm? = null

    /** Keep the nearest preceding frame until the next timestamp confirms its display interval. */
    fun replacePreroll(frame: AvStreamFrame.Video?) {
        preroll?.bitmap?.recycle()
        preroll = frame
    }

    /** A frame exactly at the target replaces preroll. A later frame establishes coverage. */
    fun queueVideo(frame: AvStreamFrame.Video) {
        val covering = if (frame.timestampUs > targetUs) takePreroll() else null
        replacePreroll(null)
        video = covering ?: frame
        followingVideo = frame.takeIf { covering != null }
    }

    /** Promotes the following frame after the covering frame is presented. */
    fun advanceVideo() {
        video = followingVideo
        followingVideo = null
    }

    /** Releases every owned bitmap when the render pass advances to a new seek or ends. */
    fun clearVideo() {
        video?.bitmap?.recycle()
        followingVideo?.bitmap?.recycle()
        video = null
        followingVideo = null
        replacePreroll(null)
    }

    /** Transfers ownership of the retained covering frame to the caller. */
    fun takePreroll(): AvStreamFrame.Video? = preroll.also { preroll = null }
}
