package dev.ipf.whitenoise.android.ui.conversation.media

import dev.ipf.whitenoise.android.functionBody
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Received inline image surfaces promote through one local-only, lifecycle-bound isolated playback owner. Behavior
 * tests own the rest: `InlineAttachmentImageTest` (one grant, focus, lifecycle, visibility, account, runtime and
 * pause gates), `MediaImageBubbleLatencyTest` (an image bubble animates from local bytes without a still-cache trap),
 * `InlineGiphyPlaybackScreenshotTest` (the GIPHY card animates) and `AttachmentMediaContainmentCoverageTest` (no
 * platform image parser outside the isolated worker).
 */
class InlineAnimationCoverageTest {
    /** The GIPHY row hands its card an animation source that reads only the shared local byte cache. */
    @Test
    fun giphyRowAnimatesOnlyFromItsLocalByteCache() {
        val giphy = source("RemoteGiphyMediaBubble.kt")
        assertTrue("rememberInlineAnimationSource(" in giphy.functionBody("RemoteGiphyMediaBubble"))
        assertTrue("imageRequest?.url?.let(giphyByteCache::get)" in giphy)
    }

    /** Promotion asks for decorative, thumbnail-sized admission, fetches nothing and fences publication on cancel. */
    @Test
    fun sharedOwnerKeepsCodecAndLifetimeBoundaries() {
        val source = source("InlineAttachmentImage.kt")
        assertTrue(
            "MediaPipeline.decodeAnimatedDrawable(bytes, INLINE_ANIMATION_MAX_EDGE_PX, decorative = true)" in source,
        )
        assertTrue("currentCoroutineContext().ensureActive()" in source)
        assertFalse("SafeHttpsGet" in source)
    }

    /** Resolves the source under Gradle's app directory or a repository-root runner. */
    private fun source(name: String): String =
        listOf(File("src/main/java"), File("app/src/main/java"))
            .map { File(it, "dev/ipf/whitenoise/android/ui/conversation/media/$name") }
            .first(File::exists)
            .readText()
}
