package dev.ipf.whitenoise.android.audio.tts

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import dev.ipf.whitenoise.android.audio.SpeechProviderInstallation
import dev.ipf.whitenoise.android.audio.speechProviderInstallation

/** Tracks package changes that retire consent without claiming to identify the connected engine. */
internal class TtsProviderRoute(
    private val context: Context,
    private val bindableEngines: () -> Set<String>,
    private val requestedEngine: String?,
) {
    val bindableBefore = runCatching(bindableEngines).getOrNull()
    private val before = capture(bindableBefore)

    fun isCurrent(): Boolean = before != null && before == capture(runCatching(bindableEngines).getOrNull())

    private fun capture(bindable: Set<String>?): Snapshot? {
        if (bindable == null) return null
        return runCatching {
            val defaultEngine = Settings.Secure.getString(context.contentResolver, Settings.Secure.TTS_DEFAULT_SYNTH)
            val possiblePackages = bindable + setOfNotNull(requestedEngine)
            val components =
                androidTtsServices(context)
                    .mapNotNull { resolved ->
                        val service = resolved.serviceInfo
                        service.takeIf { it.packageName in possiblePackages }?.let {
                            ComponentName(it.packageName, it.name)
                        }
                    }.toSet()
            Snapshot(
                defaultEngine,
                possiblePackages.associateWith(context.packageManager::speechProviderInstallation),
                components,
            )
        }.getOrNull()
    }

    private data class Snapshot(
        val defaultEngine: String?,
        val installations: Map<String, SpeechProviderInstallation?>,
        val components: Set<ComponentName>,
    )
}
