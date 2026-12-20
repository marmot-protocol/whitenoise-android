package dev.ipf.whitenoise.android

import android.app.Activity
import android.content.Context
import android.content.res.Resources
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.Window
import androidx.annotation.StyleRes
import dev.ipf.whitenoise.android.state.AppThemeMode

private const val PRE_COMPOSE_BACKGROUND_LIGHT = 0xFFECEEEE.toInt()
private const val PRE_COMPOSE_BACKGROUND_DARK = 0xFF0F1112.toInt()

/** Selects the explicit pre-Compose Activity theme resource matching [themeMode] and [systemDarkTheme]. */
internal fun preComposeThemeFor(
    themeMode: AppThemeMode,
    systemDarkTheme: Boolean,
): Int =
    when (themeMode) {
        AppThemeMode.System -> if (systemDarkTheme) R.style.Theme_WhiteNoise_Dark else R.style.Theme_WhiteNoise_Light
        AppThemeMode.Light -> R.style.Theme_WhiteNoise_Light
        AppThemeMode.Dark -> R.style.Theme_WhiteNoise_Dark
        AppThemeMode.Amoled -> R.style.Theme_WhiteNoise_Amoled
    }

/**
 * Selects the API 33+ platform splash screen theme override for [themeMode].
 * [AppThemeMode.System] returns [Resources.ID_NULL] to clear any override so Android dynamically
 * follows system night mode via `Theme.WhiteNoise.Starting` (#5662).
 */
@StyleRes
internal fun splashScreenThemeFor(themeMode: AppThemeMode): Int =
    when (themeMode) {
        AppThemeMode.System -> Resources.ID_NULL
        AppThemeMode.Light -> R.style.Theme_WhiteNoise_Light
        AppThemeMode.Dark -> R.style.Theme_WhiteNoise_Dark
        AppThemeMode.Amoled -> R.style.Theme_WhiteNoise_Amoled
    }

/** Writes the persisted splash theme override on API 33+, leaving API 30-32 unchanged (#5662). */
internal fun applySplashScreenTheme(
    themeMode: AppThemeMode,
    sdkInt: Int = Build.VERSION.SDK_INT,
    setTheme: (Int) -> Unit,
) {
    if (sdkInt < Build.VERSION_CODES.TIRAMISU) return
    setTheme(splashScreenThemeFor(themeMode))
}

/** Syncs the Activity's API 33+ system splash screen theme with [themeMode], deduplicated per decor view. */
internal fun Activity.applySplashScreenTheme(
    themeMode: AppThemeMode,
    sdkInt: Int = Build.VERSION.SDK_INT,
) {
    if (sdkInt < Build.VERSION_CODES.TIRAMISU) return
    val target = splashScreenThemeFor(themeMode)
    val decor = window?.decorView
    if (decor?.getTag(R.id.applied_splash_screen_theme) == target) return
    applySplashScreenTheme(themeMode, sdkInt) { themeId ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            splashScreen.setSplashScreenTheme(themeId)
        }
    }
    decor?.setTag(R.id.applied_splash_screen_theme, target)
}

/** Syncs both the pre-Compose window background and API 33+ system splash theme with [themeMode]. */
internal fun Activity.applyPreComposeWindowTheme(
    themeMode: AppThemeMode,
    systemDarkTheme: Boolean,
) {
    window.applyPreComposeWindowBackground(themeMode, systemDarkTheme)
    applySplashScreenTheme(themeMode)
}

/** Selects the pre-Compose window background ARGB matching [themeMode] and [systemDarkTheme]. */
internal fun preComposeWindowBackgroundFor(
    themeMode: AppThemeMode,
    systemDarkTheme: Boolean,
): Int =
    when (themeMode) {
        AppThemeMode.System -> if (systemDarkTheme) PRE_COMPOSE_BACKGROUND_DARK else PRE_COMPOSE_BACKGROUND_LIGHT
        AppThemeMode.Light -> PRE_COMPOSE_BACKGROUND_LIGHT
        AppThemeMode.Dark -> PRE_COMPOSE_BACKGROUND_DARK
        AppThemeMode.Amoled -> Color.BLACK
    }

/** Applies the app theme while the first Compose frame is still preparing. */
internal fun Window.applyPreComposeWindowBackground(
    themeMode: AppThemeMode,
    systemDarkTheme: Boolean,
) {
    setBackgroundDrawable(ColorDrawable(preComposeWindowBackgroundFor(themeMode, systemDarkTheme)))
}

/** Reads the persisted [AppThemeMode] directly from app preferences before state initialization. */
internal fun Context.readPersistedThemeMode(): AppThemeMode =
    AppThemeMode.fromPreference(
        getSharedPreferences(APP_PREFERENCES_NAME, Context.MODE_PRIVATE).getString(THEME_MODE_KEY, null),
    )

private const val APP_PREFERENCES_NAME = "whitenoise"
private const val THEME_MODE_KEY = "theme_mode"
