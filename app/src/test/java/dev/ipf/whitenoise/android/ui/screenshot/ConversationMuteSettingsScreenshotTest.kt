package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.group.ConversationMuteSettingsSwitch
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import org.junit.Rule
import org.junit.Test
import org.robolectric.annotation.Config
import java.util.Locale

/** Mute settings copy stays visible and readable across normal, active, and timed states. */
@Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class ConversationMuteSettingsScreenshotTest : ShotsComposeTest() {
    @get:Rule val clock = ShotsClockRule(locale = Locale.US)

    /** The unmuted subtitle promises the direct-mention exception before mute is selected. */
    @Test fun unmutedLightExplainsTheMentionException() {
        capture("conversation_mute_unmuted_light", isMuted = false)
        composeRule
            .onNodeWithText(
                "Silence ordinary messages. Direct mentions can still notify.",
                useUnmergedTree = true,
            ).assertExists()
    }

    /** The active durable-mute row names the only message type that can still notify. */
    @Test fun mutedDarkShowsOnlyDirectMentions() {
        capture(null, isMuted = true)
        composeRule.onNodeWithText("Only direct mentions while muted.", useUnmergedTree = true).assertExists()
    }

    /** The timed-mute explanation remains visible at 200% text and in RTL. */
    @Test fun timedMuteRtlLargeTextKeepsTheExceptionVisible() {
        capture(
            "conversation_mute_timed_rtl_large",
            isMuted = true,
            expiryMillis = 1_893_456_000_000L,
            fontScale = 2f,
            layoutDirection = LayoutDirection.Rtl,
        )
        composeRule
            .onNodeWithText("direct mentions can notify.", substring = true, useUnmergedTree = true)
            .assertExists()
    }

    /** Render the same settings row used by the production screen at a stable width. */
    private fun capture(
        name: String?,
        isMuted: Boolean,
        expiryMillis: Long? = null,
        darkTheme: Boolean = false,
        fontScale: Float = 1f,
        layoutDirection: LayoutDirection = LayoutDirection.Ltr,
    ) {
        composeRule.setContent {
            ShotsScaledTheme(darkTheme = darkTheme, fontScale = fontScale, layoutDirection = layoutDirection) {
                Surface(modifier = Modifier.width(360.dp).testTag("conversation-mute-settings")) {
                    SettingsGroup {
                        row("mute") { rowContext ->
                            ConversationMuteSettingsSwitch(
                                rowContext = rowContext,
                                isMuted = isMuted,
                                muteExpiryMillis = expiryMillis,
                                muteCommandPending = false,
                                onToggleMute = {},
                            )
                        }
                    }
                }
            }
        }
        if (name != null) {
            composeRule.onNodeWithTag("conversation-mute-settings").captureRoboImage("src/test/snapshots/$name.png")
        }
    }
}
