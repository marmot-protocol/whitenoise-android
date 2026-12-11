package dev.ipf.whitenoise.android.audio.tts

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.provider.Settings
import android.speech.tts.TextToSpeech

/**
 * Thin platform seam for [TextToSpeech] engine enumeration so unit tests can
 * supply deterministic engine lists without constructing real instances.
 */
interface TtsEngineCatalog {
    fun installedEngines(tts: TextToSpeech): List<TextToSpeech.EngineInfo>

    fun defaultEnginePackage(tts: TextToSpeech): String?

    /**
     * Package Android actually connected for this [TextToSpeech] instance, when
     * the public API can report it. Null means the active package cannot be
     * verified (for example after a silent fallback bind).
     */
    fun connectedEnginePackage(
        tts: TextToSpeech,
        requestedPackage: String?,
    ): String?
}

object AndroidTtsEngineCatalog : TtsEngineCatalog {
    override fun installedEngines(tts: TextToSpeech): List<TextToSpeech.EngineInfo> = tts.engines

    override fun defaultEnginePackage(tts: TextToSpeech): String? = tts.defaultEngine

    override fun connectedEnginePackage(
        tts: TextToSpeech,
        requestedPackage: String?,
    ): String? = null
}

/**
 * Every engine Android could bind for a connection that names no engine, or names one it cannot bind: its default
 * engine, or its first-ranked system engine when the default is gone or cannot be bound. Android ranks system engines
 * by declared priority, so this names every system engine sharing the top priority. It may name more engines than
 * Android would use, never fewer. It reads only settings and the package list, so it never waits for a speech engine.
 */
internal fun androidBindableEnginePackages(
    context: Context,
    services: List<ResolveInfo> = androidTtsServices(context),
): Set<String> {
    val installed = services.map { it.serviceInfo.packageName }.toSet()
    val system = services.filter { (it.serviceInfo.applicationInfo?.flags ?: 0) and ApplicationInfo.FLAG_SYSTEM != 0 }
    val topPriority = system.maxOfOrNull { it.priority }
    val firstRanked = system.filter { it.priority == topPriority }.map { it.serviceInfo.packageName }
    val default =
        Settings.Secure
            .getString(context.contentResolver, Settings.Secure.TTS_DEFAULT_SYNTH)
            ?.takeIf { it in installed }
    return setOfNotNull(default) + firstRanked
}

internal fun androidTtsServices(context: Context): List<ResolveInfo> =
    context.packageManager
        .queryIntentServices(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), PackageManager.MATCH_DEFAULT_ONLY)
        .filter { it.serviceInfo != null }

/**
 * Whether a connection that asked for [requested] can only have reached [enginePackage], given [bindable], the engines
 * Android could bind in its place. A connection that asked for no engine reaches one of them, so they must exist.
 */
internal fun reachesOnly(
    bindable: Set<String>?,
    enginePackage: String,
    requested: String?,
): Boolean {
    if (bindable == null || bindable.any { it != enginePackage }) return false
    return requested == enginePackage || bindable.isNotEmpty()
}
