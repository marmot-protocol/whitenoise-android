package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.staticCompositionLocalOf
import dev.ipf.whitenoise.android.audio.VoicePlaybackController
import dev.ipf.whitenoise.android.audio.VoicePlaybackSource
import dev.ipf.whitenoise.android.media.sandbox.AutomaticAvDomain
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/** External file, codec, and platform-playback boundary used by voice-note presentation. */
internal interface VoiceAttachmentPresentationRuntime {
    /** Process-wide playback state observed by voice rows. */
    val playbackState: StateFlow<VoicePlaybackController.PlaybackState>

    /** Playback failures that require a corrupt cache entry to be invalidated. */
    val playbackFailures: SharedFlow<VoicePlaybackController.PlaybackFailure>

    /** Resolves or publishes the stable local file for one attachment. */
    suspend fun materialize(request: VoiceAttachmentMaterializationRequest): File

    /** Returns a synchronously cached positive duration for [cacheKey], or null if unprobed. */
    fun cachedDurationMs(cacheKey: String): Int? = null

    /** Drops any cached duration for [cacheKey] after corrupt-cache invalidation. */
    fun clearCachedDuration(cacheKey: String) = Unit

    /** Probes the playable duration of [file] in milliseconds. */
    suspend fun durationMs(file: File): Int

    /** Probes [file] duration using a stable [cacheKey] and optional [domain]. */
    suspend fun durationMs(
        file: File,
        cacheKey: String,
        domain: AutomaticAvDomain? = null,
    ): Int = durationMs(file)

    /** Starts or resumes the keyed voice clip. */
    suspend fun play(
        key: String,
        file: File,
        ownerKey: String,
        source: VoicePlaybackSource,
    ): VoicePlaybackController.PlaybackStartResult

    /** Starts or resumes the keyed voice clip, recording live durations under [durationCacheKey]. */
    suspend fun play(
        key: String,
        file: File,
        ownerKey: String,
        source: VoicePlaybackSource,
        durationCacheKey: String,
    ): VoicePlaybackController.PlaybackStartResult = play(key, file, ownerKey, source)

    /** Pauses the active voice clip. */
    fun pause()

    /** Seeks the keyed voice clip to [positionMs]. */
    fun seekTo(
        key: String,
        positionMs: Int,
    )

    /** Advances the process-wide voice speed preference. */
    fun cycleSpeed()
}

private object DefaultVoiceAttachmentPresentationRuntime : VoiceAttachmentPresentationRuntime {
    override val playbackState = VoicePlaybackController.state
    override val playbackFailures = VoicePlaybackController.failures

    /** Materializes the voice attachment through the shared attachment cache. */
    override suspend fun materialize(request: VoiceAttachmentMaterializationRequest): File =
        materializeVoiceAttachment(
            context = request.context,
            controller = request.controller,
            messageIdHex = request.messageIdHex,
            attachmentIndex = request.attachmentIndex,
            reference = request.reference,
            mine = request.mine,
            priority = request.priority,
            materializationOwner = request.presentationOwner,
        )

    /** Returns a synchronously cached positive duration for [cacheKey], or null if unprobed. */
    override fun cachedDurationMs(cacheKey: String): Int? = VoicePlaybackController.cachedDuration(cacheKey)

    /** Drops any cached duration for [cacheKey] after corrupt-cache invalidation. */
    override fun clearCachedDuration(cacheKey: String) = VoicePlaybackController.removeCachedDuration(cacheKey)

    /** Probes the playable duration of [file] in milliseconds. */
    override suspend fun durationMs(file: File): Int = VoicePlaybackController.probeDuration(file)

    /** Probes [file] duration using a stable [cacheKey] and optional [domain]. */
    override suspend fun durationMs(
        file: File,
        cacheKey: String,
        domain: AutomaticAvDomain?,
    ): Int = VoicePlaybackController.probeDuration(file, cacheKey, domain)

    /** Starts or resumes platform playback for [key] from [file]. */
    override suspend fun play(
        key: String,
        file: File,
        ownerKey: String,
        source: VoicePlaybackSource,
    ): VoicePlaybackController.PlaybackStartResult = VoicePlaybackController.play(key, file, ownerKey, source)

    /** Starts or resumes platform playback and records live durations under [durationCacheKey]. */
    override suspend fun play(
        key: String,
        file: File,
        ownerKey: String,
        source: VoicePlaybackSource,
        durationCacheKey: String,
    ): VoicePlaybackController.PlaybackStartResult =
        VoicePlaybackController.play(
            key = key,
            file = file,
            ownerKey = ownerKey,
            source = source,
            durationCacheKey = durationCacheKey,
        )

    /** Pauses the active voice clip. */
    override fun pause() {
        VoicePlaybackController.pause()
    }

    /** Seeks the keyed voice clip to [positionMs]. */
    override fun seekTo(
        key: String,
        positionMs: Int,
    ) {
        VoicePlaybackController.seekTo(key, positionMs)
    }

    /** Advances the process-wide voice speed preference. */
    override fun cycleSpeed() {
        VoicePlaybackController.cycleSpeed()
    }
}

/** Test-injectable external-work boundary; production always uses the default runtime. */
internal val LocalVoiceAttachmentPresentationRuntime =
    staticCompositionLocalOf<VoiceAttachmentPresentationRuntime> { DefaultVoiceAttachmentPresentationRuntime }
