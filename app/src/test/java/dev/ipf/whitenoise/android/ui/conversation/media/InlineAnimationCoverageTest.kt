package dev.ipf.whitenoise.android.ui.conversation.media

import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.mainSource
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Received inline image surfaces promote through one local-only, lifecycle-bound isolated playback owner. Behavior
 * tests own the rest: `InlineAttachmentImageTest` (one grant, focus, lifecycle, visibility, account, runtime and
 * pause gates), `MediaImageBubbleLatencyTest` (an image bubble animates from local bytes without a still-cache trap),
 * `InlineGiphyPlaybackScreenshotTest` (the GIPHY card animates) and `AttachmentMediaContainmentCoverageTest` (no
 * platform image parser outside the isolated worker).
 */
class InlineAnimationCoverageTest {
    @Test
    fun imageLoadHolderAnimatesOnlyFromLocalBytes() {
        val holder = source("MediaImageBubbles.kt").functionBody("rememberImageLoadState")
        val loadState = source("ImageLoadState.kt")
        assertTrue(
            "The image load holder must bind account/runtime",
            "rememberAttachmentInlineAnimationSource(" in holder && "rememberInlineAnimationSource(" in loadState,
        )
        assertTrue(
            "The image load holder promotion must only read local bytes",
            "localAttachmentBytes(" in loadState,
        )
    }

    @Test
    fun giphyRowAnimatesOnlyFromItsLocalByteCache() {
        val giphy = source("RemoteGiphyMediaBubble.kt")
        assertTrue("rememberInlineAnimationSource(" in giphy.functionBody("RemoteGiphyMediaBubble"))
        assertTrue("imageRequest?.url?.let(giphyByteCache::get)" in giphy)
    }

    /** Promotion decodes decoratively at thumbnail size, only while resumed, fetches nothing and fences cancel. */
    @Test
    fun sharedOwnerKeepsCodecAndLifetimeBoundaries() {
        val source = source("InlineAttachmentImage.kt")
        assertTrue(
            "MediaPipeline.decodeAnimatedDrawable(bytes, INLINE_ANIMATION_MAX_EDGE_PX, decorative = true)" in source,
        )
        assertTrue("currentCoroutineContext().ensureActive()" in source)
        assertTrue("Lifecycle.State.RESUMED" in source)
        assertFalse("SafeHttpsGet" in source)
    }

    /** Over-budget GIFs stay idle until explicit Play and run single-pass in the isolated worker (#5365). */
    @Test
    fun overBudgetGifPlaybackKeepsBubbleAndViewerIdleUntilExplicitSinglePass() {
        val bubble = source("MediaImageBubbles.kt").functionBody("rememberImageLoadState")
        val loadState = source("ImageLoadState.kt")
        val viewer = source("MediaViewerPage.kt").functionBody("ViewerPage")
        val budget = source("ViewerGifPreviewBudget.kt")
        val worker = mainSource("media/sandbox/WorkerAnimation.kt")
        val service = mainSource("media/sandbox/MediaAnimationService.kt")
        val playback = mainSource("media/ViewerGifPlayback.kt")
        val decoder = mainSource("media/sandbox/IsolatedMediaDecoder.kt")
        val session = mainSource("media/sandbox/IsolatedAnimationSession.kt")
        assertTrue("decodeTargetImage(" in bubble && "decodeBubbleAttachmentImage(" in loadState)
        assertTrue("loadViewerPageOutcome(" in viewer)
        assertTrue("ViewerPageLoadOutcome.GifPlaybackFailed" in viewer)
        assertTrue("admitAttachmentAnimation" in budget)
        assertTrue("withContext(Dispatchers.Default)" in budget.functionBody("decodeBubbleAttachmentImage"))
        assertTrue("withContext(Dispatchers.Default)" in budget.functionBody("loadViewerPageOutcome"))
        assertTrue("precomputedAdmission =" in budget)
        assertTrue("decodeViewerGifPlaybackDrawable(" in budget)
        assertTrue("viewerGifPlaybackAnimation(bytes, admission)" in playback)
        assertTrue("viewerAnimation(bytes, admission)" in playback)
        assertTrue("precomputedAdmission = precomputedAdmission" in decoder)
        assertTrue("admitViewerAnimationOutput(bytes, singlePassGifBudget, precomputedAdmission)" in session)
        assertTrue("admitViewerGifAnimationSource(bytes)" in worker)
        assertTrue("drawable.repeatCount = if (singlePass) 0" in worker)
        assertTrue("VIEWER_SINGLE_PASS_MAX_DURATION_MS" in service)
    }

    private fun source(name: String): String = mainSource("ui/conversation/media/$name")
}
