package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.audio.tts.TtsEngineHandle
import dev.ipf.whitenoise.android.audio.tts.TtsEngineResolver
import dev.ipf.whitenoise.android.audio.tts.TtsResolutionResult
import dev.ipf.whitenoise.android.audio.tts.resolveTtsOnDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Finds the engine to read with and adds every connection it opens to [handles]. An installed [saved] engine is
 * connected directly, so a slow or broken default engine cannot hold it up, and White Noise starts no other engine
 * when it fails. Without one, Android's default engine is started to learn which engine to use; when that fails, the
 * result still lists the installed engines, so a later start can try again. The second value is true when engines are
 * installed but the user still has to choose one.
 */
internal suspend fun TtsEngineResolver.findEngine(
    saved: String?,
    handles: MutableList<TtsEngineHandle>,
): Pair<TtsResolutionResult, Boolean> {
    var connectedDirectly = false
    val first =
        resolveTtsOnDispatcher {
            val direct = saved?.let { resolveInstalled(it) }
            connectedDirectly = direct != null
            direct ?: resolve(enginePackage = null)
        }
    first.handle?.let(handles::add)
    if (connectedDirectly) return first to false
    val preferredPackage = preferredEnginePackage(first.engines, first.defaultEnginePackage, saved)
    val replacement =
        when (preferredPackage) {
            null -> {
                val answered = first.hasUsableEngine
                val installed = if (answered) null else withContext(Dispatchers.IO) { installedWithoutConnection() }
                installed ?: first.copy(handle = null)
            }
            first.handle?.enginePackage -> first
            else -> {
                val selected = resolveTtsOnDispatcher { resolve(preferredPackage) }
                selected.handle?.let(handles::add)
                if (selected.handle?.enginePackage == preferredPackage) selected else first.copy(handle = null)
            }
        }
    return replacement to (preferredPackage == null && first.hasUsableEngine)
}

/**
 * [confirmTtsPlaybackTrust] for a start the person asked for: a search that failed earlier runs once more first.
 * Automatic reads must not use this, or every arriving message would retry a failed search. A language recheck that
 * is still due searches again for any start.
 */
internal suspend fun AppReadAloud.confirmTappedTtsPlayback(
    locale: Locale,
    current: () -> Boolean,
): Boolean {
    // A language recheck that is due already searches again inside the ordinary check.
    if (current() && !ttsVoiceCheckIsStale()) {
        refreshTtsAvailability(onlyIfUnresolved = true, failedSearch = ttsSearches)
    }
    return confirmTtsPlaybackTrust(locale, current)
}

/** [confirmTtsPlaybackTrust] for a start the person asked for, which searches again when no engine was found. */
internal suspend fun WhiteNoiseAppState.confirmTappedTtsPlayback(
    locale: Locale,
    current: () -> Boolean,
): Boolean = readAloud.confirmTappedTtsPlayback(locale, current)
