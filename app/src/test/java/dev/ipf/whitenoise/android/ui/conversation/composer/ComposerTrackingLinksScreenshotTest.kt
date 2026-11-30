package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The composer's tracking-link notice: removed by default for one and several links, then kept after Keep. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ComposerTrackingLinksScreenshotTest {
    @get:Rule val composeRule = createComposeRule()

    @Test fun noticeLight() = capture("composer_tracking_links_light", dark = false, large = false)

    @Test fun noticeAmoled() = capture("composer_tracking_links_amoled", dark = true, large = false)

    @Test fun noticeLargeRtlLight() = capture("composer_tracking_links_large_rtl_light", dark = false, large = true)

    private fun capture(
        name: String,
        dark: Boolean,
        large: Boolean,
    ) {
        composeRule.setContent {
            val direction = if (large) LayoutDirection.Rtl else LayoutDirection.Ltr
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
                WhiteNoiseTheme(darkTheme = dark, amoled = dark, fontScale = if (large) 2f else 1f) {
                    Surface {
                        Column(Modifier.width(360.dp).padding(vertical = 8.dp)) {
                            listOf(1 to false, 2 to false, 2 to true).forEach { (count, kept) ->
                                ComposerTrackingLinksNotice(
                                    linkCount = count,
                                    kept = kept,
                                    onToggleKeep = {},
                                    modifier = Modifier.padding(start = 12.dp, end = 4.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }
}
