package dev.ipf.whitenoise.android.ui.conversation.share

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import org.junit.Test
import org.robolectric.annotation.Config

/** Contact actions stay readable before download, during progress and after failure. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class ContactMessageBubbleScreenshotTest : ShotsComposeV2Test() {
    @Test fun readyLight() = capture("contact_card_ready_light")

    @Test fun readyDark() = capture("contact_card_ready_dark", dark = true)

    @Test fun readyAmoled() = capture("contact_card_ready_amoled", dark = true, amoled = true)

    @Test fun loading() = capture("contact_card_loading", busy = true)

    @Test fun failed() = capture("contact_card_failed", error = "Could not load")

    /** Large RTL controls stay on one row with full accessible action names. */
    @Test
    @Config(sdk = [36], qualifiers = "ar-ldrtl-w320dp-h780dp-mdpi")
    fun largeRtl() = capture("contact_card_rtl_large", rtl = true, large = true)

    /** Captures synthetic contact data only. */
    @Suppress("LongParameterList")
    private fun capture(
        name: String,
        dark: Boolean = false,
        amoled: Boolean = false,
        busy: Boolean = false,
        error: String? = null,
        rtl: Boolean = false,
        large: Boolean = false,
    ) {
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = amoled, fontScale = if (large) 2f else 1f, rtl = rtl) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
                    Column {
                        ContactMessageBubble(
                            contact = SharedContact("Ada Example", "+123456789", "ada@example.org"),
                            busy = busy,
                            error = error,
                            onView = {},
                            onAdd = {},
                            onSave = {},
                        )
                    }
                }
            }
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }
}
