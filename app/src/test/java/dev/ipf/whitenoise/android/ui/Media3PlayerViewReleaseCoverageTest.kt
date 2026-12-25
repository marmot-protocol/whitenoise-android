package dev.ipf.whitenoise.android.ui

import dev.ipf.whitenoise.android.appMainKotlinFiles
import dev.ipf.whitenoise.android.functionBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class Media3PlayerViewReleaseCoverageTest {
    /** Every video view detaches its player, and disposal clears the published handle before release. */
    @Test fun everyVideoPlayerViewDetachesItsPlayerOnRelease() {
        val source = mediaVideoSource()
        val functionName = "VideoViewerPage"
        val body = source.functionBody(functionName)
        assertEquals(
            "$functionName must mount exactly one viewer surface",
            1,
            Regex("VideoViewerSurface\\(").findAll(body).count(),
        )
        assertTrue("$functionName must not mount a second PlayerView", !body.contains("AndroidView("))
        val surface = mediaSource("VideoViewerControls.kt").readText().functionBody("VideoViewerSurface")
        assertEquals(
            "the viewer surface must own exactly one PlayerView",
            1,
            Regex("AndroidView\\(").findAll(surface).count(),
        )
        assertTrue(
            "the viewer surface must detach its exact PlayerView on release",
            Regex("onRelease\\s*=\\s*\\{\\s*playerView\\s*->\\s*playerView\\.player\\s*=\\s*null\\s*}")
                .containsMatchIn(surface),
        )
        assertTrue(
            "$functionName must clear its published player and release that exact player on disposal",
            Regex("""onDispose\s*\{\s*latestOnPlayerChanged\(null\)\s*exo\.release\(\)\s*}""")
                .containsMatchIn(body),
        )
        assertTrue(
            "$functionName must delegate player creation to createVideoViewerPlayer",
            "createVideoViewerPlayer(" in body,
        )
        val factoryBody = source.functionBody("createVideoViewerPlayer")
        assertEquals(
            "the attachment viewer must use the shared local isolated-player factory",
            1,
            Regex("localVideoPlayer\\(").findAll(factoryBody).count(),
        )
        assertLocalFactory(mediaSource("LocalVideoSource.kt").readText())
        assertTrue("attachment viewer must use the isolated decoder", !source.contains("ExoPlayer"))
    }

    /** Draft and referenced Nostr video playback detach their views and release their own isolated players. */
    @Test fun draftAndNetworkViewsDetachWithoutSharingCompressedSourceOwnership() {
        val draft = mediaSource("DraftVideoPreview.kt").readText()
        val retained = draft.functionBody("rememberDraftVideoPlayer")
        assertEquals(1, Regex("localVideoPlayer\\(").findAll(retained).count())
        assertTrue(!draft.contains("ExoPlayer"))
        assertTrue(retained.contains("position = live.currentPosition.coerceAtLeast(0L)"))
        assertTrue(retained.contains("volume = live.volume"))
        assertTrue(retained.contains("speed = live.playbackParameters.speed"))
        assertTrue(Regex("""player\s*=\s*null\s*live\.release\(\)""").containsMatchIn(retained))
        val surface = draft.functionBody("DraftVideoSurface")
        assertEquals(1, Regex("AndroidView\\(").findAll(surface).count())
        assertTrue(
            Regex("""onRelease\s*=\s*\{\s*view\s*->\s*view\.player\s*=\s*null\s*}""")
                .containsMatchIn(surface),
        )
        val network = sourceFile("ui/conversation/nostr/NostrVideoPlayer.kt").readText()
        val owner = network.functionBody("rememberNostrVideoPlayer")
        assertEquals(1, Regex("localVideoPlayer\\(").findAll(owner).count())
        assertTrue(!network.contains("ExoPlayer"))
        assertTrue(Regex("""onDispose\s*\{\s*player\.release\(\)\s*}""").containsMatchIn(owner))
        val networkSurface = network.functionBody("NostrVideoPlayerSurface")
        assertEquals(1, Regex("AndroidView\\(").findAll(networkSurface).count())
        assertTrue(
            Regex("""onRelease\s*=\s*\{\s*playerView\s*->\s*playerView\.player\s*=\s*null\s*}""")
                .containsMatchIn(networkSurface),
        )
    }

    /** Every video surface holds the screen on through its own view, so no owner can release another's hold (#6190). */
    @Test fun everyVideoSurfaceKeepsTheScreenOnThroughItsOwnView() {
        val sources = appMainKotlinFiles().associate { it.name to it.readText() }
        val owner = "ScreenAwakePlayerView.kt"
        assertEquals(
            "a plain PlayerView lets the screen lock during playback",
            setOf(owner),
            sources.filterValues { Regex("""\bPlayerView\(""").containsMatchIn(it) }.keys,
        )
        assertEquals(
            setOf("DraftVideoPreview.kt", "NostrVideoPlayer.kt", "VideoViewerControls.kt"),
            sources.filterValues { "ScreenAwakePlayerView(" in it }.keys - owner,
        )
        assertEquals(
            "only recording may hold the screen on through a shared view",
            setOf(owner, "ConversationCameraActivity.kt", "VoiceRecordingLifecycle.kt"),
            sources.filterValues { Regex("""\bkeepScreenOn\s*=""").containsMatchIn(it) }.keys,
        )
    }

    /** Checks the local video factory delegates compressed parsing to the isolated raw-output player. */
    private fun assertLocalFactory(source: String) {
        assertEquals(1, Regex("IsolatedAttachmentPlayer\\(").findAll(source).count())
        assertTrue(source.contains("if (isLocalVideoUri(uri)) IsolatedAttachmentPlayer(context, uri) else null"))
        assertTrue(source.contains("uri.scheme == \"file\" || uri.scheme == \"content\""))
        assertTrue(!source.contains("ExoPlayer"))
    }

    /** Loads every split video presentation source inspected by the release/ownership regression. */
    private fun mediaVideoSource(): String =
        listOf(
            "MediaVideo.kt",
            "MediaVideoGridTile.kt",
            "MediaVideoCache.kt",
            "MediaVideoViewer.kt",
            "EphemeralVideoLifecycle.kt",
        ).joinToString("\n") { mediaSource(it).readText() }

    /** Loads the selected media source fixture for source-level ownership assertions. */
    private fun mediaSource(name: String): File = sourceFile("ui/conversation/media/$name")

    /** Resolves production source from repository-root and app-module test working directories. */
    private fun sourceFile(relative: String): File =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/$relative"),
            File("app/src/main/java/dev/ipf/whitenoise/android/$relative"),
        ).firstOrNull(File::exists) ?: error("Missing $relative")
}
