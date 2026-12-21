package dev.ipf.whitenoise.android.ui.conversation.media

import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Invariant gate for #5801: voice and video scroll-in paths must cache durations by stable identity, pass
 * [dev.ipf.whitenoise.android.media.sandbox.AutomaticAvDomain] on received cold voice probes, and defer eager
 * ephemeral decryption when local bytes and cached presentation metadata are already present.
 */
class MediaScrollCacheCoverageTest {
    private val root = "src/main/java/dev/ipf/whitenoise/android"

    /** Voice duration probes key by stable identity and propagate the received trust domain. */
    @Test
    fun voiceDurationCacheAndBubbleDeferScrollInDecryption() {
        val playback = appModuleSource("$root/audio/VoicePlaybackController.kt")
        val probeStart = playback.indexOf("internal suspend fun probeDuration(")
        assertTrue("VoicePlaybackController must declare probeDuration", probeStart >= 0)
        val probeEnd = playback.indexOf("\n\n", probeStart).takeIf { it > probeStart } ?: playback.length
        val probeDecl = playback.substring(probeStart, probeEnd)
        assertTrue(
            "probeDuration must delegate cacheKey and domain to durationCache.probeOrGet",
            "durationCache.probeOrGet(file, cacheKey, domain)" in probeDecl,
        )
        val cache = appModuleSource("$root/audio/VoiceDurationCache.kt").functionBody("probeOrGet")
        assertTrue("probeOrGet must check key before probing", "get(key)" in cache)
        assertTrue(
            "probeOrGet must pass domain to IsolatedMediaDecoder.probe",
            ".probe(file, 1, false, domain)" in cache,
        )

        val voice = appModuleSource("$root/ui/conversation/media/MediaVoice.kt")
        val bubble = voice.functionBody("MediaVoiceBubble")
        assertTrue(
            "MediaVoiceBubble must seed totalDurationMs from cachedDurationMs",
            "cachedDurationMs(durationCacheKey)" in bubble,
        )
        assertTrue(
            "MediaVoiceBubble must compute receivedVoiceTrustDomain",
            "receivedVoiceTrustDomain(" in bubble,
        )
        assertTrue(
            "MediaVoiceBubble must wait for local availability when a cached duration is present",
            "shouldWaitForCachedVoiceAvailability(" in bubble,
        )
        assertTrue(
            "MediaVoiceBubble must defer eager materialization when cached and duration known",
            "deferLocalMaterialization =" in bubble && "voiceReadyDeferred" in bubble,
        )
        assertTrue(
            "MediaVoiceBubble must invalidate cached duration on corrupt cache",
            "clearCachedDuration(durationCacheKey)" in bubble,
        )
    }

    /** Video poster state caches and seeds duration and defers eager scroll-in decryption across bubble and grid. */
    @Test
    fun videoPosterStateCachesDurationAndDefersScrollInDecryption() {
        val poster = appModuleSource("$root/ui/conversation/media/ReceivedVideoPoster.kt")
        val rememberState = poster.functionBody("rememberVideoPosterState")
        assertTrue(
            "rememberVideoPosterState must seed initialDurationMs",
            "initialDurationMs = cached?.durationMs" in rememberState,
        )
        assertTrue(
            "ReceivedVideoPoster must record duration when poster is already cached",
            "recordCachedDuration(" in poster,
        )

        val lifecycle = appModuleSource("$root/ui/conversation/media/EphemeralVideoLifecycle.kt")
        val effect = lifecycle.functionBody("videoMaterializationEffect")
        assertTrue(
            "videoMaterializationEffect must honor deferLocalMaterialization",
            "deferLocalMaterialization" in effect,
        )

        val video = appModuleSource("$root/ui/conversation/media/MediaVideo.kt")
        val loadState = video.functionBody("rememberVideoTileLoadState")
        assertTrue(
            "rememberVideoTileLoadState must compute cachedDeferredReady",
            "canDeferCachedMaterialization(" in loadState,
        )
        assertTrue(
            "VideoTileLoadState.isLocalReady must include cachedDeferredReady",
            "fun isLocalReady(localFile: File?): Boolean = localFile != null || cachedDeferredReady" in video,
        )

        val grid = appModuleSource("$root/ui/conversation/media/MediaVideoGridTile.kt")
        assertTrue(
            "MediaVideoGridTile must check shared load.isLocalReady readiness",
            "load.isLocalReady(localFile)" in grid,
        )
        assertTrue(
            "MediaVideoGridTile must drive play disc from load.readyToPlay",
            "load.readyToPlay(localFile)" in grid,
        )
    }
}
