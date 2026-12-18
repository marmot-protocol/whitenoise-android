package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.state.MediaQuality

private const val HOST_PREFS_NAME = "whitenoise"
private const val MEDIA_QUALITY_PREF_KEY = "media_quality"

/** Target CameraX video quality and encoding bitrate derived from the user's [MediaQuality]. */
internal data class CameraVideoEncodingSpec(
    val preferredQuality: Quality,
    val targetBitrateBps: Int?,
) {
    fun qualitySelector(): QualitySelector {
        val fallback = FallbackStrategy.lowerQualityOrHigherThan(preferredQuality)
        return QualitySelector.from(preferredQuality, fallback)
    }
}

/** Maps [quality] to a right-sized CameraX resolution and bitrate cap without altering Original captures. */
internal fun cameraVideoEncodingSpec(quality: MediaQuality): CameraVideoEncodingSpec =
    when (quality) {
        MediaQuality.Low -> CameraVideoEncodingSpec(Quality.SD, quality.cameraVideoBitrateBps)
        MediaQuality.Standard -> CameraVideoEncodingSpec(Quality.HD, quality.cameraVideoBitrateBps)
        MediaQuality.High -> CameraVideoEncodingSpec(Quality.FHD, quality.cameraVideoBitrateBps)
        MediaQuality.Original -> CameraVideoEncodingSpec(Quality.HIGHEST, quality.cameraVideoBitrateBps)
    }

/** Builds the CameraX [Recorder] configured for [quality]. */
internal fun buildCameraVideoRecorder(quality: MediaQuality): Recorder {
    val spec = cameraVideoEncodingSpec(quality)
    return Recorder
        .Builder()
        .setQualitySelector(spec.qualitySelector())
        .apply {
            spec.targetBitrateBps?.let(::setTargetVideoEncodingBitRate)
        }.build()
}

/**
 * Resolves the active [MediaQuality] from the initialized app state, falling back to the persisted
 * host preference without initializing the app runtime, or [MediaQuality.DEFAULT] when absent.
 */
internal fun resolveCameraMediaQuality(context: Context): MediaQuality {
    val appContext = context.applicationContext
    val lowData =
        dev.ipf.whitenoise.android.state.BandwidthSaverPolicy
            .isLowDataModeEnabled(appContext)
    val initialized = (appContext as? WhiteNoiseApplication)?.initializedAppState()?.mediaQuality
    return when {
        lowData -> MediaQuality.Low
        initialized != null -> initialized
        else -> {
            val persisted =
                runCatching {
                    appContext
                        .getSharedPreferences(HOST_PREFS_NAME, Context.MODE_PRIVATE)
                        .getString(MEDIA_QUALITY_PREF_KEY, null)
                }.getOrNull()
            MediaQuality.fromPreference(persisted)
        }
    }
}
