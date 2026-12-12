package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Test

/**
 * Theme regression guard. Renders one tiny, stable swatch through
 * [WhiteNoiseTheme] in its three visual modes — light, dark, and AMOLED — so a
 * change to the color roles (e.g. the AMOLED true-black audit, #446/#495) shows
 * up as a pixel diff rather than slipping through. The content is deliberately
 * small and fixed-width so each baseline PNG stays well under 100 KB.
 */
class WhiteNoiseThemeScreenshotTest : ShotsComposeTest() {
    @Test fun lightTheme() = capture("white_noise_theme_light", ShotsLook.Light)

    @Test fun darkTheme() = capture("white_noise_theme_dark", ShotsLook.Dark)

    @Test fun amoledTheme() = capture("white_noise_theme_amoled", ShotsLook.Amoled)

    private fun capture(
        name: String,
        look: ShotsLook,
    ) {
        composeRule.setThemedContent(look) { ThemeSwatch() }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }
}

/**
 * A compact slice of the theme's color roles: the page surface/onSurface, a
 * primary [Button], and a secondaryContainer [Surface]. Defined here in the
 * test source set so production code stays untouched.
 */
@Composable
private fun ThemeSwatch() {
    Surface(
        modifier = Modifier.width(220.dp),
        color = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(text = "White Noise", fontSize = 18.sp)
            Button(onClick = {}) {
                Text(text = "Primary")
            }
            Surface(
                color = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            ) {
                Text(text = "Container", modifier = Modifier.padding(12.dp))
            }
        }
    }
}
