package dev.ipf.whitenoise.android.ui.screenshot

import android.net.Uri
import androidx.compose.ui.test.isDialog
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.share.ShareImportError
import dev.ipf.whitenoise.android.share.ShareImportProgress
import dev.ipf.whitenoise.android.share.SharePayload
import dev.ipf.whitenoise.android.share.ShareRequest
import dev.ipf.whitenoise.android.ui.share.ShareImportStatus
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "w360dp-h780dp-mdpi")
class ShareImportStatusScreenshotTest : ShotsComposeTest() {
    /** Captures the bounded byte-progress dialog in the light theme using synthetic content. */
    @Test fun progressLight() {
        composeRule.setThemedContent {
            ShareImportStatus(true, ShareImportProgress(1, 2, 16, 32), null, {}) { }
        }
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/share_import_progress_light.png")
    }

    /** Captures an empty interrupted batch in the dark theme, including its close-only recovery action. */
    @Test fun interruptedDark() {
        composeRule.setThemedContent(ShotsLook.Dark) {
            ShareImportStatus(
                false,
                null,
                ShareRequest(
                    SharePayload(null, emptyList(), null, true, listOf(ShareImportError.Interrupted)),
                    null,
                    "request",
                ),
                {},
            ) { }
        }
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/share_import_interrupted_dark.png")
    }

    /** Captures a share with one refused link, whose message says how to send the file instead. */
    @Test fun refusedLinkLight() {
        composeRule.setThemedContent {
            ShareImportStatus(
                false,
                null,
                ShareRequest(
                    SharePayload(null, emptyList(), null, true, listOf(ShareImportError.Scheme), 1),
                    shortcutId = null,
                    requestId = "refused",
                ),
                {},
            ) { }
        }
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/share_import_refused_link_light.png")
    }

    /** Captures partial recovery at large font scale and RTL with both rejection explanations visible. */
    @Test fun partialFailureLargeFontRtl() {
        composeRule.setThemedContent(ShotsLook(fontScale = 1.8f, rtl = true)) {
            ShareImportStatus(
                false,
                null,
                ShareRequest(
                    SharePayload(
                        null,
                        listOf(Uri.parse("content://private/item")),
                        null,
                        true,
                        listOf(ShareImportError.Unreadable, ShareImportError.BatchTooLarge),
                        2,
                    ),
                    shortcutId = null,
                    requestId = "partial",
                ),
                {},
            ) { }
        }
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/share_import_partial_large_rtl.png")
    }
}
