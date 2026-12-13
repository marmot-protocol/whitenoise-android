package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.core.nostr.NostrEvent
import dev.ipf.whitenoise.android.ui.conversation.nostr.NostrEventRawDataView
import dev.ipf.whitenoise.android.ui.conversation.nostr.toRawData
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "w360dp-h1000dp-mdpi")
class NostrEventRawDataScreenshotTest : ShotsComposeTest() {
    @Test fun gitEventRawDataLight() {
        render(ShotsLook())
        capture("nostr_event_raw_data_light")
    }

    @Test fun gitEventRawDataAmoledRtl() {
        render(ShotsLook(darkTheme = true, amoled = true, rtl = true))
        capture("nostr_event_raw_data_amoled_rtl")
    }

    private fun render(look: ShotsLook) {
        val event =
            NostrEvent(
                id = "a1b2c3d4".repeat(8),
                pubkey = "11223344".repeat(8),
                createdAt = 1_765_000_000L,
                kind = 1617,
                tags =
                    listOf(
                        listOf("subject", "Preserve indentation in replies"),
                        listOf("r", "https://example.invalid/repo"),
                        listOf("x-custom-meta", "alpha", "beta"),
                    ),
                content = "diff --git a/replies.kt b/replies.kt\n-    body.trim()\n+    body.trimEnd()",
                sig = "9f8e7d6c".repeat(16),
            )
        composeRule.setScaledSurface(
            look = look,
            modifier = Modifier.width(360.dp).height(900.dp).testTag(TAG),
        ) {
            NostrEventRawDataView(
                rawData = event.toRawData(),
                onBack = {},
                onCopyJson = {},
            )
        }
    }

    private fun capture(name: String) = composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/$name.png")

    private companion object {
        const val TAG = "nostr-event-raw-data"
    }
}
