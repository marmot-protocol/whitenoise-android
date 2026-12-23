package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.audio.tts.TtsEngineHandle
import dev.ipf.whitenoise.android.audio.tts.TtsEngineResolver
import dev.ipf.whitenoise.android.audio.tts.TtsResolutionResult
import dev.ipf.whitenoise.android.audio.tts.resolveTtsOnDispatcher

/**
 * Finds the engine to read with and adds every connection it opens to [handles]. An installed [saved] engine is
 * connected directly, so a slow or broken default engine cannot hold it up, and White Noise starts no other engine
 * when it fails. Without one, Android's default engine is started to learn which engine to use. The second value is
 * true when engines are installed but the user still has to choose one.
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
            null -> first.copy(handle = null)
            first.handle?.enginePackage -> first
            else -> {
                val selected = resolveTtsOnDispatcher { resolve(preferredPackage) }
                selected.handle?.let(handles::add)
                if (selected.handle?.enginePackage == preferredPackage) selected else first.copy(handle = null)
            }
        }
    return replacement to (preferredPackage == null && first.hasUsableEngine)
}
