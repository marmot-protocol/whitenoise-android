package dev.ipf.whitenoise.android.state

import android.content.Context
import android.os.Build
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.notifications.NotificationStreamForegroundService

internal const val APP_LANGUAGE_PREFERENCES_NAME = "whitenoise"
internal const val APP_LANGUAGE_TAG_KEY = "language_tag"

internal fun persistedApplicationLanguageTag(context: Context): String =
    context
        .getSharedPreferences(APP_LANGUAGE_PREFERENCES_NAME, Context.MODE_PRIVATE)
        .getString(APP_LANGUAGE_TAG_KEY, null)
        .orEmpty()
        .trim()

internal fun applyApplicationLanguageTag(tag: String) {
    val normalized = tag.trim()
    if (AppCompatDelegate.getApplicationLocales().toLanguageTags() == normalized) return

    AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(normalized))
}

/**
 * Brings notifications in line with a language just chosen in the app. From API 33 Android reports that change to
 * the application and its services itself.
 */
internal fun Context.onAppLanguageApplied() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
    NotificationStreamForegroundService.activeHost?.foreground?.refreshConnectionPresentation()
    (applicationContext as? WhiteNoiseApplication)?.notificationLanguage?.refreshIfChanged()
}
