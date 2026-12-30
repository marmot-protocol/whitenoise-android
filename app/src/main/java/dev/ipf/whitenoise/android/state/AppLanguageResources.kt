package dev.ipf.whitenoise.android.state

import android.app.Service
import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import android.os.LocaleList
import androidx.activity.ComponentActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat

/**
 * Supplies a component's text in the language chosen in the app.
 *
 * Android applies that language to the whole process from API 33. Below that AppCompat applies it to activities
 * only, so the application and its services would keep writing notifications in the device's language.
 */
internal class AppLanguageResources {
    /** Resources built for a chosen language and the device languages behind it. */
    private class Localized(
        val chosen: LocaleListCompat,
        val device: LocaleList,
        val resources: Resources,
    )

    @Volatile
    private var localized: Localized? = null

    /** Returns the resources of [base], or a version of them in the app's language where Android does not do it. */
    fun of(base: Context): Resources {
        val device = base.resources
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return device
        val chosen = AppCompatDelegate.getApplicationLocales()
        if (chosen.isEmpty) return device
        val deviceLocales = device.configuration.locales
        localized?.let { if (it.chosen == chosen && it.device == deviceLocales) return it.resources }
        // The device's languages stay as fallbacks. AppCompat also reads them back from the application's resources.
        val tags = "${chosen.toLanguageTags()},${deviceLocales.toLanguageTags()}".split(',').distinct()
        // Every other value stays unset, so these resources follow later display, font and dark mode changes.
        val language = Configuration().apply { setLocales(LocaleList.forLanguageTags(tags.joinToString(","))) }
        val resources = base.createConfigurationContext(language).resources
        localized = Localized(chosen, deviceLocales, resources)
        return resources
    }
}

/** A service whose notifications use the app's language on every supported Android version. */
abstract class AppLanguageService : Service() {
    private val languageResources = AppLanguageResources()

    /** Reads this service's text in the app's language. */
    override fun getResources(): Resources = languageResources.of(baseContext)
}

/**
 * A screen outside AppCompat that shows its text in the app's language on every supported Android version. AppCompat's
 * own activities already do.
 */
abstract class AppLanguageActivity : ComponentActivity() {
    private val languageResources = AppLanguageResources()

    /** Reads this screen's text in the app's language. */
    override fun getResources(): Resources = languageResources.of(baseContext)
}
