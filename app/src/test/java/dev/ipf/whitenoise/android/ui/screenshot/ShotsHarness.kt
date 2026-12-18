package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import android.provider.Settings
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Rule
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.Locale
import java.util.TimeZone
import androidx.compose.ui.test.junit4.v2.createComposeRule as createV2ComposeRule

/** Screenshot host: native graphics so Compose draws real pixels; subclasses add their qualifiers with @Config. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
abstract class ShotsRobolectricTest

/** [ShotsRobolectricTest] with the junit4 Compose rule. */
abstract class ShotsComposeTest : ShotsRobolectricTest() {
    @get:Rule val composeRule = createComposeRule()
}

/** [ShotsRobolectricTest] with the junit4.v2 Compose rule. */
abstract class ShotsComposeV2Test : ShotsRobolectricTest() {
    @get:Rule val composeRule = createV2ComposeRule()
}

/** [WhiteNoiseTheme] under a left-to-right or right-to-left layout. */
@Composable
internal fun ShotsTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    amoled: Boolean = false,
    fontScale: Float = 1f,
    rtl: Boolean = false,
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr) {
        WhiteNoiseTheme(darkTheme = darkTheme, amoled = amoled, fontScale = fontScale, content = content)
    }
}

/** [WhiteNoiseTheme] under a density whose font scale is [fontScale], unlike [ShotsTheme]'s typography scale. */
@Composable
internal fun ShotsScaledTheme(
    darkTheme: Boolean,
    amoled: Boolean = false,
    fontScale: Float = 1f,
    layoutDirection: LayoutDirection = LayoutDirection.Ltr,
    content: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    CompositionLocalProvider(
        LocalDensity provides Density(density.density, fontScale),
        LocalLayoutDirection provides layoutDirection,
    ) {
        WhiteNoiseTheme(darkTheme = darkTheme, amoled = amoled, content = content)
    }
}

/** Theme, text scale, and layout direction for a screenshot render. */
internal data class ShotsLook(
    val darkTheme: Boolean = false,
    val amoled: Boolean = false,
    val fontScale: Float = 1f,
    val rtl: Boolean = false,
) {
    companion object {
        val Light = ShotsLook()
        val Dark = ShotsLook(darkTheme = true)
        val Amoled = ShotsLook(darkTheme = true, amoled = true)
        val LargeRtl = ShotsLook(fontScale = 2f, rtl = true)
        val DarkLargeRtl = ShotsLook(darkTheme = true, fontScale = 2f, rtl = true)
        val AmoledLargeRtl = ShotsLook(darkTheme = true, amoled = true, fontScale = 2f, rtl = true)
    }
}

/** Renders [content] inside [ShotsTheme] with no extra [Surface] wrapper. */
internal fun ComposeContentTestRule.setThemedContent(
    look: ShotsLook = ShotsLook(),
    content: @Composable () -> Unit,
) = setContent {
    ShotsTheme(darkTheme = look.darkTheme, amoled = look.amoled, fontScale = look.fontScale, rtl = look.rtl) {
        content()
    }
}

/** Renders [content] inside [ShotsTheme] and a [Surface] with optional [surfaceColor]. */
internal fun ComposeContentTestRule.setThemedSurface(
    look: ShotsLook = ShotsLook(),
    modifier: Modifier = Modifier,
    surfaceColor: Color? = null,
    content: @Composable () -> Unit,
) = setThemedContent(look) {
    if (surfaceColor != null) {
        Surface(modifier = modifier, color = surfaceColor, content = content)
    } else {
        Surface(modifier = modifier, content = content)
    }
}

/** Renders [content] inside [ShotsScaledTheme] with no extra [Surface] wrapper. */
internal fun ComposeContentTestRule.setScaledContent(
    look: ShotsLook = ShotsLook(),
    content: @Composable () -> Unit,
) = setContent {
    ShotsScaledTheme(
        darkTheme = look.darkTheme,
        amoled = look.amoled,
        fontScale = look.fontScale,
        layoutDirection = if (look.rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
    ) {
        content()
    }
}

/** Renders [content] inside [ShotsScaledTheme] and a [Surface] with optional [surfaceColor]. */
internal fun ComposeContentTestRule.setScaledSurface(
    look: ShotsLook = ShotsLook(),
    modifier: Modifier = Modifier,
    surfaceColor: Color? = null,
    content: @Composable () -> Unit,
) = setScaledContent(look) {
    if (surfaceColor != null) {
        Surface(modifier = modifier, color = surfaceColor, content = content)
    } else {
        Surface(modifier = modifier, content = content)
    }
}

/** Pins the default zone to UTC, plus the phone's 12/24-hour setting and the default locale when given. */
class ShotsClockRule(
    private val timeFormat: String? = null,
    private val locale: Locale? = null,
) : ExternalResource() {
    private val originalZone = TimeZone.getDefault()
    private val originalLocale = Locale.getDefault()
    private var originalTimeFormat: String? = null

    override fun before() {
        if (timeFormat != null) {
            val resolver = ApplicationProvider.getApplicationContext<Context>().contentResolver
            originalTimeFormat = Settings.System.getString(resolver, Settings.System.TIME_12_24)
            Settings.System.putString(resolver, Settings.System.TIME_12_24, timeFormat)
        }
        locale?.let(Locale::setDefault)
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
    }

    override fun after() {
        try {
            if (timeFormat != null) {
                val resolver = ApplicationProvider.getApplicationContext<Context>().contentResolver
                Settings.System.putString(resolver, Settings.System.TIME_12_24, originalTimeFormat)
            }
            if (locale != null) Locale.setDefault(originalLocale)
        } finally {
            TimeZone.setDefault(originalZone)
        }
    }
}
