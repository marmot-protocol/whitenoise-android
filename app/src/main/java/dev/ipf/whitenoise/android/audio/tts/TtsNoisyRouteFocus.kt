package dev.ipf.whitenoise.android.audio.tts

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import dev.ipf.whitenoise.android.audio.NoisyAudioRouteListener
import dev.ipf.whitenoise.android.audio.NoisyAudioRouteRegistrar
import dev.ipf.whitenoise.android.audio.SpeechProviderInstallation
import dev.ipf.whitenoise.android.audio.speechProviderInstallation

/**
 * Read-aloud holds its focus from a start request until pause or session end, in both focus modes
 * (media mix grants without a platform request). A headphone-disconnect listener follows that hold:
 * a granted request arms it, while a refused request or any release disarms it.
 */
internal class TtsNoisyRouteFocus(
    private val focus: TtsAudioFocus,
    registrar: NoisyAudioRouteRegistrar,
    onNoisy: () -> Unit,
) : TtsAudioFocus {
    private val listener = NoisyAudioRouteListener({ registrar }, onNoisy)

    /** True while a listener is registered; exposed for lifetime tests. */
    val listening: Boolean get() = listener.armed

    override fun acquire(
        onFocusLoss: () -> Unit,
        onOwnerSurrender: () -> Unit,
    ): Boolean = focus.acquire(onFocusLoss, onOwnerSurrender).also(::followGrant)

    override fun acquire(
        mode: TtsAudioFocusMode,
        onFocusLoss: () -> Unit,
        onOwnerSurrender: () -> Unit,
    ): Boolean = focus.acquire(mode, onFocusLoss, onOwnerSurrender).also(::followGrant)

    override fun release() {
        listener.disarm()
        focus.release()
    }

    private fun followGrant(granted: Boolean) {
        if (granted) listener.arm() else listener.disarm()
    }
}

/** Single-use, thread-confined handoff for a fresh post-read [TtsServicesSnapshot]. */
private val postReadServicesSnapshot = ThreadLocal<TtsServicesSnapshot?>()

/**
 * Evaluates [block] so an immediate synchronous [TtsProviderRoute.isCurrent] check on the same thread reuses
 * [snapshot] once without re-querying PackageManager or Settings, clearing it unconditionally in `finally`.
 */
internal inline fun <T> withPostReadServicesSnapshot(
    snapshot: TtsServicesSnapshot?,
    block: () -> T,
): T {
    if (snapshot == null) return block()
    val previous = postReadServicesSnapshot.get()
    postReadServicesSnapshot.set(snapshot)
    return try {
        block()
    } finally {
        if (previous == null) postReadServicesSnapshot.remove() else postReadServicesSnapshot.set(previous)
    }
}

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

    /** Verifies route state synchronously, consuming at most one freshly captured same-route snapshot when present. */
    fun isCurrent(): Boolean {
        val preloaded = postReadServicesSnapshot.get()?.takeIf { it.ownerRoute === this }
        if (preloaded != null) postReadServicesSnapshot.remove()
        return isCurrent(preloaded)
    }

    /** Verifies route state synchronously, optionally reusing [preloaded] services and default-engine values. */
    internal fun isCurrent(preloaded: TtsServicesSnapshot?): Boolean {
        val current = capturePair(preloaded).second
        return before != null && before == current
    }

    private fun capturePair(preloaded: TtsServicesSnapshot? = null): Pair<Set<String>?, Snapshot?> {
        val servicesSnapshot =
            if (bindableEngines == null) {
                preloaded ?: runCatching { captureAndroidTtsServices(context, ownerRoute = this) }.getOrNull()
                    ?: return null to null
            } else {
                null
            }
        val bindable =
            if (servicesSnapshot != null) {
                servicesSnapshot.bindable
            } else {
                runCatching { requireNotNull(bindableEngines).invoke() }.getOrNull()
            }
        return bindable to capture(bindable, servicesSnapshot)
    }

    private fun capture(
        bindable: Set<String>?,
        preloadedSnapshot: TtsServicesSnapshot? = null,
    ): Snapshot? {
        if (bindable == null) return null
        return runCatching {
            val defaultEngine =
                if (preloadedSnapshot != null) {
                    preloadedSnapshot.defaultEngine
                } else {
                    Settings.Secure.getString(context.contentResolver, Settings.Secure.TTS_DEFAULT_SYNTH)
                }
            val possiblePackages = bindable + setOfNotNull(requestedEngine)
            val resolvedServices = preloadedSnapshot?.services ?: androidTtsServices(context)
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
