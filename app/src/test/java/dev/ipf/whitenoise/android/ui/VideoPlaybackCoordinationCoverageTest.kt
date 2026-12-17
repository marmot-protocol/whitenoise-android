package dev.ipf.whitenoise.android.ui

import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Keeps every attachment route on the same focus, foreground and page-ownership contract. */
class VideoPlaybackCoordinationCoverageTest {
    /** Media3 owns focus and headphones; video admission pauses the existing voice session. */
    @Test fun everyVideoPlayerOwnsAudioFocusAndPausesVoicePlayback() {
        val source = mediaVideoSource()
        val body = source.functionBody("VideoViewerPage")
        val playerFactory = source.functionBody("createVideoViewerPlayer")
        val activeEffect = source.functionBody("VideoViewerPageActiveEffect")
        assertTrue(
            "VideoViewerPage must build its player via createVideoViewerPlayer",
            "createVideoViewerPlayer(" in body,
        )
        assertTrue("VideoViewerPage must run VideoViewerPageActiveEffect", "VideoViewerPageActiveEffect(" in body)
        assertTrue(
            "the shared video viewer must delegate audio focus to Media3",
            "setAudioAttributes(videoPlaybackAudioAttributes, true)" in playerFactory,
        )
        assertTrue(
            "the shared video viewer must stop voice-note audio before video playback",
            "VoicePlaybackController.pause()" in activeEffect,
        )
        assertTrue(
            "headphone disconnection must use Media3 noisy-route handling",
            "setHandleAudioBecomingNoisy(true)" in playerFactory,
        )
        assertFalse(
            "direct videos must not create a second player outside the shared viewer",
            "FullscreenVideoPlayer" in source,
        )
    }

    /** Neighbour pages cannot consume a decoder or play, including after a background materialization. */
    @Test fun pagerVideoOnlyPreparesWhileItIsCurrent() {
        val source = mediaVideoSource()
        val body = source.functionBody("VideoViewerPage")
        val playerFactory = source.functionBody("createVideoViewerPlayer")
        val playbackEffect =
            source.functionBody("VideoViewerPageActiveEffect").substringAfter("LaunchedEffect(isCurrent, exo)")
        assertTrue(
            "VideoViewerPage must delegate active preparation to VideoViewerPageActiveEffect",
            "VideoViewerPageActiveEffect(" in body,
        )
        assertFalse(
            "pre-composed neighbour pages must not eagerly prepare a decoder",
            "prepare()" in body || "prepare()" in playerFactory,
        )
        assertTrue(
            "the current page must prepare its player",
            "if (isCurrent)" in playbackEffect && "exo.prepare()" in playbackEffect,
        )
        assertTrue("an off-screen page must release its decoder", "exo.stop()" in playbackEffect)
        assertTrue(
            "late materialization must not auto-play behind Home or the lock screen",
            "autoplayAllowed.value && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)" in playbackEffect,
        )
    }

    /** STOP pauses the retained player, while foreground return has no automatic resume path. */
    @Test fun mountedPlayerPausesOnStopAndDetachesItsObserver() {
        val source = mediaVideoSource()
        val body = source.functionBody("VideoViewerPage")
        val observer =
            source
                .functionBody("VideoViewerPlayerLifecycleEffects")
                .substringAfter("DisposableEffect(exo, lifecycle, autoplayAllowed)")
        assertTrue(
            "VideoViewerPage must wire VideoViewerPlayerLifecycleEffects",
            "VideoViewerPlayerLifecycleEffects(" in body,
        )
        assertTrue("the host lifecycle must own the observer", "LocalLifecycleOwner.current.lifecycle" in body)
        val pendingFile = body.substringBefore("if (file == null)")
        assertTrue(
            "a pending file must remember STOP before the unavailable-page return",
            "if (event == Lifecycle.Event.ON_STOP) autoplayAllowed.value = false" in pendingFile,
        )
        assertTrue("STOP must pause the exact player", "if (event == Lifecycle.Event.ON_STOP) exo.pause()" in observer)
        assertTrue("observer must be registered", "lifecycle.addObserver(observer)" in observer)
        assertTrue(
            "observer must be removed on disposal",
            "lifecycle.removeObserver(observer)" in observer.substringAfter("onDispose"),
        )
        assertTrue(
            "replacement must retain the latest play intent",
            "autoplayAllowed.value = playWhenReady" in observer,
        )
        assertTrue("pause listener must be attached", "exo.addListener(pauseListener)" in observer)
        assertTrue(
            "pause listener must be detached",
            "exo.removeListener(pauseListener)" in observer.substringAfter("onDispose"),
        )
        assertTrue(
            "the viewer surface must receive the replacement player",
            "player = exo" in body.substringAfter("VideoViewerSurface("),
        )
        val surface = mainSource("ui/conversation/media/VideoViewerControls.kt").functionBody("VideoViewerSurface")
        assertTrue(
            "the retained view must follow the replacement player",
            "playerView.player = player" in surface.substringAfter("update ="),
        )
        assertFalse(
            "returning to foreground must not play",
            "exo.play(" in observer || "playWhenReady = true" in observer,
        )
    }

    /** Nostr event videos follow the attachment viewer's focus, voice and headphone contract. */
    @Test fun nostrEventVideoPausesWhenHeadphonesDisconnect() {
        val body = mainSource("ui/conversation/nostr/NostrVideoPlayer.kt").functionBody("rememberNostrVideoPlayer")
        assertTrue(
            "the Nostr video player must delegate audio focus to Media3",
            "setAudioAttributes(nostrVideoAudioAttributes, true)" in body,
        )
        assertTrue(
            "the Nostr video player must stop voice-note audio before video playback",
            "VoicePlaybackController.pause()" in body,
        )
        assertTrue(
            "headphone disconnection must use Media3 noisy-route handling",
            "setHandleAudioBecomingNoisy(true)" in body,
        )
    }

    /** Voice notes and read-aloud register the platform headphone-disconnect source in the app graph. */
    @Test fun appAudioOwnersUseThePlatformNoisyRoute() {
        assertTrue(
            "voice playback must listen for headphone disconnection once attached",
            "noisyRoutes = AndroidNoisyAudioRouteRegistrar(context)" in
                mainSource("audio/VoicePlaybackController.kt").functionBody("attach"),
        )
        assertTrue(
            "read-aloud must listen for headphone disconnection",
            "noisyRoutes = AndroidNoisyAudioRouteRegistrar(context)" in
                mainSource("state/TtsTimingPreferences.kt")
                    .substringAfter("fun createAppTtsController(")
                    .substringBefore("class TtsTimingPreferences("),
        )
    }

    /** Reads every split attachment-video source from module and repository test working directories. */
    private fun mediaVideoSource(): String = MEDIA_VIDEO_SOURCES.joinToString("\n") { mainSource("$MEDIA_DIR/$it") }

    private fun mainSource(path: String): String = appModuleSource("$MAIN_SOURCE/$path")

    private companion object {
        const val MAIN_SOURCE = "src/main/java/dev/ipf/whitenoise/android"
        const val MEDIA_DIR = "ui/conversation/media"
        val MEDIA_VIDEO_SOURCES =
            listOf("MediaVideo.kt", "MediaVideoGridTile.kt", "MediaVideoCache.kt", "MediaVideoViewer.kt")
    }
}
