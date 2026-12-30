package dev.ipf.whitenoise.android.ui

import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.motionOwnerSource
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Prevents a chat route from bypassing measured decode admission or coupling full-viewer detail to thumbnail size. */
class ThumbnailSizingCoverageTest {
    /** Both entry points must measure their physical layout and consult resolution-aware cache entries. */
    @Test fun singleAndAlbumImagesUseMeasuredRequests() {
        val source = mediaSource("MediaImageBubbles.kt")
        listOf("MediaImageBubble", "MediaImageGridTile").forEach { name ->
            val body = source.functionBody(name)
            assertTrue(
                "$name must observe physical bounds",
                ".onSizeChanged(load.decodeRequest::onSizeChanged)" in body,
            )
            assertTrue("$name must share the image load holder", "rememberImageLoadState(" in body)
        }
        val holder = source.functionBody("rememberImageLoadState")
        val loadState = mediaSource("ImageLoadState.kt")
        assertTrue(
            "The holder must preserve request provenance",
            "presentationMaxEdgePx >= requestedMaxEdgePx" in holder,
        )
        assertTrue(
            "The holder must admit the requested decode",
            "decodeTargetImage(" in holder && "staticMaxEdgePx = requestedMaxEdgePx" in loadState,
        )
        assertTrue("The holder must read compatible cache entries", "controller.thumbnailEntryFor(" in holder)
        assertFalse("The holder must not force the old maximum", "MediaPipeline.THUMBNAIL_MAX_EDGE_PX" in holder)
    }

    /** The viewer still decodes original bytes with its own limit; thumbnail cache hits are only placeholders. */
    @Test fun fullViewerKeepsItsIndependentDecodeLimit() {
        val viewerPage = mediaSource("MediaViewer.kt").functionBody("ViewerPage")
        assertTrue("Viewer must load through its dedicated outcome helper", "loadViewerPageOutcome(" in viewerPage)
        assertFalse("Viewer must not admit thumbnails as final output", "thumbnailEntryFor(" in viewerPage)
        val helperSource = mediaSource("ViewerGifPreviewBudget.kt")
        val loader = helperSource.functionBody("loadViewerPageOutcome")
        assertTrue(
            "Viewer outcome helper must delegate standard decodes to loadStandardViewerPageOutcome",
            "loadStandardViewerPageOutcome(" in loader,
        )
        val standardLoader = helperSource.functionBody("loadStandardViewerPageOutcome")
        assertTrue(
            "Viewer must retain its own decode limit",
            "staticMaxEdgePx = MediaPipeline.VIEWER_MAX_EDGE_PX" in standardLoader,
        )
        assertFalse("Viewer loader must not admit thumbnails as final output", "thumbnailEntryFor(" in helperSource)
    }

    /** Resolves source identically in module-local and repository-root test runners. */
    private fun mediaSource(name: String): String =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/ui/conversation/media/$name"),
            File("app/src/main/java/dev/ipf/whitenoise/android/ui/conversation/media/$name"),
        ).firstOrNull(File::exists)?.motionOwnerSource() ?: error("Missing $name")
}
