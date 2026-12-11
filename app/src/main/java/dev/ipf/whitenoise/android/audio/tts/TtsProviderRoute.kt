package dev.ipf.whitenoise.android.audio.tts

import android.content.ComponentName
import android.content.Context
import android.content.pm.ResolveInfo
import android.provider.Settings
import dev.ipf.whitenoise.android.audio.SpeechProviderInstallation
import dev.ipf.whitenoise.android.audio.speechProviderInstallation

/** Tracks package changes that retire consent without claiming to identify the connected engine. */
internal class TtsProviderRoute(
    private val context: Context,
    private val bindableEngines: (() -> Set<String>)?,
    private val requestedEngine: String?,
) {
    val bindableBefore: Set<String>?
    private val before: Snapshot?

    init {
        val (bindable, snapshot) = capturePair()
        bindableBefore = bindable
        before = snapshot
    }

    fun isCurrent(): Boolean = before != null && before == capturePair().second

    private fun capturePair(): Pair<Set<String>?, Snapshot?> {
        val services =
            if (bindableEngines == null) {
                runCatching { androidTtsServices(context) }.getOrNull() ?: return null to null
            } else {
                null
            }
        val bindable =
            if (services != null) {
                runCatching { androidBindableEnginePackages(context, services) }.getOrNull()
            } else {
                runCatching { requireNotNull(bindableEngines).invoke() }.getOrNull()
            }
        return bindable to capture(bindable, services)
    }

    private fun capture(
        bindable: Set<String>?,
        preloadedServices: List<ResolveInfo>? = null,
    ): Snapshot? {
        if (bindable == null) return null
        return runCatching {
            val defaultEngine = Settings.Secure.getString(context.contentResolver, Settings.Secure.TTS_DEFAULT_SYNTH)
            val possiblePackages = bindable + setOfNotNull(requestedEngine)
            val resolvedServices = preloadedServices ?: androidTtsServices(context)
            val components =
                resolvedServices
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
