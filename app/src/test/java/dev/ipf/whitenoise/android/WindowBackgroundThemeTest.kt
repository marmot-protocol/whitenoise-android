package dev.ipf.whitenoise.android

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Color
import android.os.Build
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.window.SplashScreen
import dev.ipf.whitenoise.android.state.AppThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowActivity
import java.lang.reflect.Proxy

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class WindowBackgroundThemeTest {
    @Test
    fun launcherThemeUsesLightFallbackByDefault() {
        assertThemeFallback(
            style = R.style.Theme_WhiteNoise,
            expectedColor = PreComposeLightBackground,
            lightSystemBars = true,
        )
    }

    @Test
    fun launcherThemeUsesDarkFallbackInNightMode() {
        assertThemeFallback(
            style = R.style.Theme_WhiteNoise,
            expectedColor = PreComposeDarkBackground,
            lightSystemBars = false,
            nightMode = true,
        )
    }

    @Test
    fun launcherSplashUsesAThemeAwareHighContrastMark() {
        val light =
            ContextThemeWrapper(
                RuntimeEnvironment.getApplication().withNightMode(false),
                R.style.Theme_WhiteNoise_Starting,
            )
        val dark =
            ContextThemeWrapper(
                RuntimeEnvironment.getApplication().withNightMode(true),
                R.style.Theme_WhiteNoise_Starting,
            )

        assertEquals(
            R.drawable.ic_splash_mark,
            light.resolveResourceAttr(android.R.attr.windowSplashScreenAnimatedIcon),
        )
        assertEquals(
            R.drawable.ic_splash_mark,
            dark.resolveResourceAttr(android.R.attr.windowSplashScreenAnimatedIcon),
        )
        assertEquals(Color.BLACK, light.getColor(R.color.startup_splash_mark))
        assertEquals(Color.WHITE, dark.getColor(R.color.startup_splash_mark))
    }

    @Test
    fun explicitThemeVariantsMatchComposeFirstFrameSurface() {
        assertThemeFallback(
            style = R.style.Theme_WhiteNoise_Light,
            expectedColor = PreComposeLightBackground,
            lightSystemBars = true,
        )
        assertThemeFallback(
            style = R.style.Theme_WhiteNoise_Dark,
            expectedColor = PreComposeDarkBackground,
            lightSystemBars = false,
        )
        assertThemeFallback(
            style = R.style.Theme_WhiteNoise_Amoled,
            expectedColor = Color.BLACK,
            lightSystemBars = false,
        )
    }

    @Test
    fun persistedThemeModeSelectsMatchingFallbackTheme() {
        assertEquals(R.style.Theme_WhiteNoise_Light, preComposeThemeFor(AppThemeMode.System, systemDarkTheme = false))
        assertEquals(R.style.Theme_WhiteNoise_Dark, preComposeThemeFor(AppThemeMode.System, systemDarkTheme = true))
        assertEquals(R.style.Theme_WhiteNoise_Light, preComposeThemeFor(AppThemeMode.Light, systemDarkTheme = true))
        assertEquals(R.style.Theme_WhiteNoise_Dark, preComposeThemeFor(AppThemeMode.Dark, systemDarkTheme = false))
        assertEquals(R.style.Theme_WhiteNoise_Amoled, preComposeThemeFor(AppThemeMode.Amoled, systemDarkTheme = false))
    }

    @Test
    fun runtimeWindowBackgroundFollowsPersistedThemeMode() {
        assertEquals(PreComposeLightBackground, preComposeWindowBackgroundFor(AppThemeMode.System, systemDarkTheme = false))
        assertEquals(PreComposeDarkBackground, preComposeWindowBackgroundFor(AppThemeMode.System, systemDarkTheme = true))
        assertEquals(PreComposeLightBackground, preComposeWindowBackgroundFor(AppThemeMode.Light, systemDarkTheme = true))
        assertEquals(PreComposeDarkBackground, preComposeWindowBackgroundFor(AppThemeMode.Dark, systemDarkTheme = false))
        assertEquals(Color.BLACK, preComposeWindowBackgroundFor(AppThemeMode.Amoled, systemDarkTheme = false))
    }

    /** Explicit themes carry contrast-locked splash icons even when system night mode is opposite (#5662). */
    @Test
    fun explicitThemeVariantsKeepContrastLockedSplashIconsAcrossSystemModes() {
        val darkOnLightSystem =
            ContextThemeWrapper(RuntimeEnvironment.getApplication().withNightMode(false), R.style.Theme_WhiteNoise_Dark)
        val amoledOnLightSystem =
            ContextThemeWrapper(
                RuntimeEnvironment.getApplication().withNightMode(false),
                R.style.Theme_WhiteNoise_Amoled,
            )
        val lightOnDarkSystem =
            ContextThemeWrapper(RuntimeEnvironment.getApplication().withNightMode(true), R.style.Theme_WhiteNoise_Light)

        assertEquals(
            PreComposeDarkBackground,
            darkOnLightSystem.resolveColorAttr(android.R.attr.windowSplashScreenBackground),
        )
        assertEquals(
            R.drawable.ic_splash_mark_dark,
            darkOnLightSystem.resolveResourceAttr(android.R.attr.windowSplashScreenAnimatedIcon),
        )
        assertEquals(
            Color.BLACK,
            amoledOnLightSystem.resolveColorAttr(android.R.attr.windowSplashScreenBackground),
        )
        assertEquals(
            R.drawable.ic_splash_mark_dark,
            amoledOnLightSystem.resolveResourceAttr(android.R.attr.windowSplashScreenAnimatedIcon),
        )
        assertEquals(
            PreComposeLightBackground,
            lightOnDarkSystem.resolveColorAttr(android.R.attr.windowSplashScreenBackground),
        )
        assertEquals(
            R.drawable.ic_splash_mark_light,
            lightOnDarkSystem.resolveResourceAttr(android.R.attr.windowSplashScreenAnimatedIcon),
        )
    }

    /** Theme changes write the matching platform splash theme on API 33+ and leave API 30-32 untouched (#5662). */
    @Test
    fun splashScreenThemeWritesMatchingStyleOnlyOnApi33AndAbove() {
        val written = mutableListOf<Int>()
        for (sdk in listOf(Build.VERSION_CODES.R, Build.VERSION_CODES.S, Build.VERSION_CODES.S_V2)) {
            applySplashScreenTheme(AppThemeMode.Dark, sdkInt = sdk) { written += it }
            applySplashScreenTheme(AppThemeMode.Amoled, sdkInt = sdk) { written += it }
            applySplashScreenTheme(AppThemeMode.Light, sdkInt = sdk) { written += it }
            applySplashScreenTheme(AppThemeMode.System, sdkInt = sdk) { written += it }
        }
        assertTrue("API 30-32 must not call setSplashScreenTheme", written.isEmpty())

        applySplashScreenTheme(AppThemeMode.Dark, sdkInt = Build.VERSION_CODES.TIRAMISU) { written += it }
        applySplashScreenTheme(AppThemeMode.Amoled, sdkInt = Build.VERSION_CODES.TIRAMISU) { written += it }
        applySplashScreenTheme(AppThemeMode.Light, sdkInt = Build.VERSION_CODES.TIRAMISU) { written += it }
        applySplashScreenTheme(AppThemeMode.System, sdkInt = Build.VERSION_CODES.TIRAMISU) { written += it }
        assertEquals(
            listOf(
                R.style.Theme_WhiteNoise_Dark,
                R.style.Theme_WhiteNoise_Amoled,
                R.style.Theme_WhiteNoise_Light,
                Resources.ID_NULL,
            ),
            written,
        )
    }

    /** Activity pre-Compose window sync writes, deduplicates, and re-applies API 33+ splash themes on recreation. */
    @Test
    @Config(sdk = [36], shadows = [RecordingSplashShadowActivity::class])
    fun activityPreComposeWindowThemeSyncsSplashThemeAcrossTransitions() {
        RecordingSplashShadowActivity.reset()
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val activity = controller.get()
            activity.applyPreComposeWindowTheme(AppThemeMode.Dark, systemDarkTheme = false)
            // Repeating the same theme mode with toggled system mode deduplicates the platform IPC.
            activity.applyPreComposeWindowTheme(AppThemeMode.Dark, systemDarkTheme = true)
            activity.applyPreComposeWindowTheme(AppThemeMode.Amoled, systemDarkTheme = false)
            activity.applyPreComposeWindowTheme(AppThemeMode.Light, systemDarkTheme = true)
            activity.applyPreComposeWindowTheme(AppThemeMode.System, systemDarkTheme = false)
            activity.applyPreComposeWindowTheme(AppThemeMode.System, systemDarkTheme = true)

            assertEquals(
                listOf(
                    R.style.Theme_WhiteNoise_Dark,
                    R.style.Theme_WhiteNoise_Amoled,
                    R.style.Theme_WhiteNoise_Light,
                    Resources.ID_NULL,
                ),
                RecordingSplashShadowActivity.writtenSplashThemes,
            )
            assertEquals(
                Resources.ID_NULL,
                activity.window.decorView.getTag(R.id.applied_splash_screen_theme),
            )
        }

        // A recreated Activity writes once on its fresh decor view.
        RecordingSplashShadowActivity.reset()
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val recreated = controller.get()
            recreated.applyPreComposeWindowTheme(AppThemeMode.Dark, systemDarkTheme = false)
            recreated.applyPreComposeWindowTheme(AppThemeMode.Dark, systemDarkTheme = false)
            assertEquals(listOf(R.style.Theme_WhiteNoise_Dark), RecordingSplashShadowActivity.writtenSplashThemes)
        }
    }

    /** API 30-32 leave the platform splash untouched and do not write a deduplication tag (#5662). */
    @Test
    @Config(sdk = [30, 32], shadows = [RecordingSplashShadowActivity::class])
    fun activityPreComposeWindowThemeSkipsSplashApiBeforeApi33() {
        RecordingSplashShadowActivity.reset()
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val activity = controller.get()
            activity.applyPreComposeWindowTheme(AppThemeMode.Dark, systemDarkTheme = false)
            activity.applyPreComposeWindowTheme(AppThemeMode.Amoled, systemDarkTheme = false)
            assertEquals(0, RecordingSplashShadowActivity.splashScreenLookups)
            assertTrue(RecordingSplashShadowActivity.writtenSplashThemes.isEmpty())
            assertNull(activity.window.decorView.getTag(R.id.applied_splash_screen_theme))
        }
    }

    /** Shadow intercepting final [Activity.getSplashScreen] to record [SplashScreen.setSplashScreenTheme] calls. */
    @Implements(Activity::class)
    class RecordingSplashShadowActivity : ShadowActivity() {
        /** Records splash-screen access and returns the recording proxy on API 31+. */
        @Implementation
        override fun getSplashScreen(): SplashScreen {
            splashScreenLookups++
            return recordingSplash
        }

        companion object {
            var splashScreenLookups: Int = 0
            val writtenSplashThemes = mutableListOf<Int>()

            private val recordingSplash: SplashScreen by lazy {
                Proxy.newProxyInstance(
                    SplashScreen::class.java.classLoader,
                    arrayOf(SplashScreen::class.java),
                ) { _, method, args ->
                    if (method.name == "setSplashScreenTheme") {
                        writtenSplashThemes += args[0] as Int
                    }
                    null
                } as SplashScreen
            }

            /** Clears recorded splash invocations between Activity lifecycles. */
            fun reset() {
                splashScreenLookups = 0
                writtenSplashThemes.clear()
            }
        }
    }

    private fun assertThemeFallback(
        style: Int,
        expectedColor: Int,
        lightSystemBars: Boolean,
        nightMode: Boolean = false,
    ) {
        val context = ContextThemeWrapper(RuntimeEnvironment.getApplication().withNightMode(nightMode), style)
        assertEquals(expectedColor, context.resolveColorAttr(android.R.attr.windowBackground))
        assertEquals(expectedColor, context.resolveColorAttr(android.R.attr.colorBackground))
        assertEquals(expectedColor, context.resolveColorAttr(android.R.attr.windowSplashScreenBackground))
        assertEquals(expectedColor, context.resolveColorAttr(android.R.attr.statusBarColor))
        assertEquals(expectedColor, context.resolveColorAttr(android.R.attr.navigationBarColor))
        if (lightSystemBars) {
            assertTrue(context.resolveBooleanAttr(android.R.attr.windowLightStatusBar))
            assertTrue(context.resolveBooleanAttr(android.R.attr.windowLightNavigationBar))
        } else {
            assertFalse(context.resolveBooleanAttr(android.R.attr.windowLightStatusBar))
            assertFalse(context.resolveBooleanAttr(android.R.attr.windowLightNavigationBar))
        }
    }

    private fun Context.resolveColorAttr(attr: Int): Int {
        val value = resolveAttr(attr)
        if (value.resourceId != 0) return getColor(value.resourceId)
        assertTrue(value.type in TypedValue.TYPE_FIRST_COLOR_INT..TypedValue.TYPE_LAST_COLOR_INT)
        return value.data
    }

    private fun Context.resolveBooleanAttr(attr: Int): Boolean = resolveAttr(attr).data != 0

    /** Resolves a resource-valued theme attribute for exact drawable assertions. */
    private fun Context.resolveResourceAttr(attr: Int): Int = resolveAttr(attr).resourceId

    private fun Context.withNightMode(nightMode: Boolean): Context {
        val nightFlag =
            if (nightMode) {
                Configuration.UI_MODE_NIGHT_YES
            } else {
                Configuration.UI_MODE_NIGHT_NO
            }
        val config = Configuration(resources.configuration)
        config.uiMode = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or nightFlag
        return createConfigurationContext(config)
    }

    private fun Context.resolveAttr(attr: Int): TypedValue {
        val value = TypedValue()
        assertTrue(theme.resolveAttribute(attr, value, true))
        return value
    }

    private companion object {
        const val PreComposeLightBackground = 0xFFECEEEE.toInt()
        const val PreComposeDarkBackground = 0xFF0F1112.toInt()
    }
}
