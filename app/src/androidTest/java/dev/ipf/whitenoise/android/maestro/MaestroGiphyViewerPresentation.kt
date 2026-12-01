package dev.ipf.whitenoise.android.maestro

import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.ui.conversation.media.DecodedAttachmentPresentation
import dev.ipf.whitenoise.android.ui.conversation.media.RemoteGiphyViewerDialog

/** The production GIPHY viewer dialog with generated pixels in place of cached GIPHY bytes; no network fetch. */
@Composable
@Suppress("FunctionNaming")
internal fun MaestroGiphyViewerPresentation(fixture: MaestroPresentationFixture) {
    RemoteGiphyViewerDialog(
        title = "via GIPHY · Maestro",
        sourceKey = remember { Any() },
        load = { _ ->
            fixture.record("image-load")
            // The dialog recycles what it owns, so the shared fixture bitmap is never handed over.
            DecodedAttachmentPresentation.Static(fixture.bitmap.copy(Bitmap.Config.ARGB_8888, false))
        },
        onDismiss = { fixture.finish("dismiss") },
    )
}
