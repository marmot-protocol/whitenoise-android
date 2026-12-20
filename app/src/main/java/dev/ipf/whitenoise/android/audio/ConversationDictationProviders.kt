package dev.ipf.whitenoise.android.audio

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.ComponentInfo
import android.content.pm.PackageManager
import android.speech.RecognitionService
import android.view.inputmethod.InputMethodManager
import androidx.core.content.ContextCompat
import androidx.core.content.pm.PackageInfoCompat

internal enum class ConversationDictationSurfaceKind { Service, Activity, Keyboard }

internal enum class ConversationDictationProviderCapability { InApp, Activity, KeyboardOnly, Unknown }

internal data class ConversationDictationSurface(
    val component: ComponentName,
    val versionCode: Long,
    val appName: String,
    val engineName: String,
    val kind: ConversationDictationSurfaceKind,
)

/** Exact installed platform identity. Labels and probe answers are refreshed, never trusted as identity. */
internal data class ConversationDictationProviderChoice(
    val packageName: String,
    val versionCode: Long,
    val appName: String,
    val engineName: String,
    val service: ComponentName? = null,
    val activity: ComponentName? = null,
    val keyboard: ComponentName? = null,
    val callerAudio: ConversationDictationCallerAudioRequirement = ConversationDictationCallerAudioRequirement.Unknown,
    val offlineInstallation: SpeechProviderInstallation? = null,
    val signerSha256: String? = null,
) {
    val component: ComponentName get() = requireNotNull(service ?: activity ?: keyboard)
    val verifiedOffline: Boolean get() = offlineInstallation != null
    val capability: ConversationDictationProviderCapability
        get() =
            when {
                service != null && callerAudio == ConversationDictationCallerAudioRequirement.Supported ->
                    ConversationDictationProviderCapability.InApp
                activity != null -> ConversationDictationProviderCapability.Activity
                service == null && keyboard != null -> ConversationDictationProviderCapability.KeyboardOnly
                else -> ConversationDictationProviderCapability.Unknown
            }

    /**
     * The same provider, ignoring its version and auxiliary surfaces: an ordinary app update keeps a saved
     * choice even when it adds or removes an activity or keyboard. Only the primary component identifies it.
     */
    fun sameComponent(other: ConversationDictationProviderChoice): Boolean {
        val samePackage = packageName == other.packageName
        return samePackage && component == other.component
    }

    /** Exact installation identity: package, version, signer digest, and every surface. */
    fun sameInstallation(other: ConversationDictationProviderChoice): Boolean =
        packageName == other.packageName &&
            versionCode == other.versionCode &&
            service == other.service &&
            activity == other.activity &&
            keyboard == other.keyboard &&
            signerSha256 == other.signerSha256
}

internal data class ConversationDictationProvider(
    val packageName: String,
    val appName: String,
    val choices: List<ConversationDictationProviderChoice>,
)

// Exact compatibility exclusion: FUTO's placeholder is not a transcription engine. Do not infer
// that other providers' classes containing "Dummy", "Test", etc. are unusable.
internal val FUTO_PLACEHOLDER = ComponentName("org.futo.voiceinput", "org.futo.voiceinput.DummyService")

internal const val BIND_RECOGNITION_SERVICE = "android.permission.BIND_RECOGNITION_SERVICE"

@Suppress("MaxLineLength") // The named surface and provider types keep this one-argument transformation explicit.
internal fun conversationDictationProviders(surfaces: List<ConversationDictationSurface>): List<ConversationDictationProvider> =
    surfaces
        .filterNot { it.kind == ConversationDictationSurfaceKind.Service && it.component == FUTO_PLACEHOLDER }
        .distinctBy { it.component to it.kind }
        .groupBy { it.component.packageName }
        .map { (pkg, entries) ->
            val services = entries.filter { it.kind == ConversationDictationSurfaceKind.Service }
            val activities = entries.filter { it.kind == ConversationDictationSurfaceKind.Activity }
            val keyboards = entries.filter { it.kind == ConversationDictationSurfaceKind.Keyboard }
            val primary =
                if (services.isEmpty()) {
                    activities.ifEmpty { keyboards }
                } else {
                    services + activities.takeIf { it.size > 1 }.orEmpty()
                }
            val choices =
                primary.map { entry ->
                    ConversationDictationProviderChoice(
                        packageName = pkg,
                        versionCode = entry.versionCode,
                        appName = entry.appName,
                        engineName = entry.engineName,
                        service = entry.component.takeIf { entry.kind == ConversationDictationSurfaceKind.Service },
                        activity =
                            if (entry.kind == ConversationDictationSurfaceKind.Activity) {
                                entry.component
                            } else {
                                activities.singleOrNull()?.component
                            },
                        keyboard =
                            if (entry.kind == ConversationDictationSurfaceKind.Keyboard) {
                                entry.component
                            } else {
                                keyboards.singleOrNull()?.component
                            },
                    )
                }
            ConversationDictationProvider(pkg, entries.first().appName, choices)
        }.sortedBy { it.appName.lowercase() }

/** The verified on-device engine White Noise uses when nobody has chosen another provider. */
internal val ConversationDictationProviderChoice.isDefaultOfflineProvider: Boolean
    get() = verifiedOffline && service == offlineSpeechRecognitionService

/**
 * An explicit White Noise choice wins, then verified Offline Speech to Text, then Android's selected service, then a
 * sole provider. Android's system default is not a White Noise choice, so it never outranks the offline engine.
 */
internal fun resolveConversationDictationProvider(
    androidSelected: ComponentName?,
    saved: ConversationDictationProviderChoice?,
    choices: List<ConversationDictationProviderChoice>,
): ConversationDictationProviderChoice? =
    saved?.let { stored -> choices.firstOrNull(stored::sameInstallation) }
        ?: choices.firstOrNull { it.isDefaultOfflineProvider }
        ?: choices.firstOrNull { androidSelected != null && it.service == androidSelected }
        ?: choices.singleOrNull()

/** Short-lived discovery snapshot, with explicit enabled/exported/permission and version checks. */
@Suppress("DEPRECATION")
internal fun discoverConversationDictationProviders(context: Context): List<ConversationDictationProvider> {
    val pm = context.packageManager

    fun surface(
        info: ComponentInfo,
        kind: ConversationDictationSurfaceKind,
    ): ConversationDictationSurface? =
        runCatching {
            if (!pm.isRunnableDictationComponent(info)) return@runCatching null
            val version = PackageInfoCompat.getLongVersionCode(pm.getPackageInfo(info.packageName, 0))
            ConversationDictationSurface(
                ComponentName(info.packageName, info.name),
                version,
                info.applicationInfo.loadLabel(pm).toString(),
                info.loadLabel(pm).toString(),
                kind,
            )
        }.getOrNull()
    val services =
        pm.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0).mapNotNull { resolved ->
            resolved.serviceInfo
                ?.takeIf { it.permission == BIND_RECOGNITION_SERVICE }
                ?.let { surface(it, ConversationDictationSurfaceKind.Service) }
        }
    val activities =
        pm.queryIntentActivities(conversationDictationRecognitionActivityIntent(), 0).mapNotNull { resolved ->
            resolved.activityInfo
                ?.takeIf {
                    it.permission == null ||
                        ContextCompat.checkSelfPermission(context, it.permission) == PackageManager.PERMISSION_GRANTED
                }?.let { surface(it, ConversationDictationSurfaceKind.Activity) }
        }
    val keyboards =
        context.getSystemService(InputMethodManager::class.java)?.inputMethodList.orEmpty().mapNotNull { ime ->
            // Gboard exposes voice typing through its keyboard, not a public RecognitionService.
            // Other IMEs must advertise an explicit voice subtype; installation alone is no proof.
            val voice =
                ime.packageName == "com.google.android.inputmethod.latin" ||
                    (0 until ime.subtypeCount).any { ime.getSubtypeAt(it).mode == "voice" }
            if (voice) surface(ime.serviceInfo, ConversationDictationSurfaceKind.Keyboard) else null
        }
    val prefs = context.getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
    val verdicts = ConversationDictationCallerAudioVerdicts({ prefs.getString(it, null) }, { _, _ -> })
    return conversationDictationProviders(services + activities + keyboards).mapNotNull { provider ->
        pm.attachDiscoveredProviderMetadata(provider, verdicts)
    }
}

/**
 * Attaches signing-certificate metadata and recorded caller-audio verdicts, excluding packages
 * without a single readable signer digest and any unverified `app.offlinespeechtotext` package.
 */
private fun PackageManager.attachDiscoveredProviderMetadata(
    provider: ConversationDictationProvider,
    verdicts: ConversationDictationCallerAudioVerdicts,
): ConversationDictationProvider? {
    val installation = speechProviderInstallation(provider.packageName)
    val signer = installation?.signer?.takeIf(String::isNotBlank)
    val isPinnedOfflinePackage = provider.packageName == OFFLINE_SPEECH_TO_TEXT_PACKAGE
    val offlineInstallation =
        if (isPinnedOfflinePackage) {
            installation?.takeIf { it.isVerifiedOfflineSpeech() }
        } else {
            null
        }
    // Exclude packages without a single readable signer and any unverified Offline Speech to Text package.
    if (signer == null || (isPinnedOfflinePackage && offlineInstallation == null)) return null
    val choices =
        provider.choices.mapNotNull { choice ->
            val verifiedInstallation = offlineInstallation?.takeIf { it.versionCode == choice.versionCode }
            if (isPinnedOfflinePackage && verifiedInstallation == null) {
                null
            } else {
                choice.copy(
                    offlineInstallation = verifiedInstallation,
                    signerSha256 = signer,
                    callerAudio =
                        choice.service?.let { verdicts.recorded(it, choice.versionCode) }
                            ?: ConversationDictationCallerAudioRequirement.Unknown,
                )
            }
        }
    return provider.copy(choices = choices).takeIf { choices.isNotEmpty() }
}

/**
 * Verifies only [pinned]'s declared service, activity, and keyboard components via targeted
 * PackageManager lookups without scanning unrelated installed packages, labels, or IMEs.
 */
internal fun PackageManager.isPinnedDictationChoiceRunnable(
    context: Context,
    pinned: ConversationDictationProviderChoice,
): Boolean =
    pinned.service.let { it == null || isPinnedServiceRunnable(it) } &&
        pinned.activity.let { it == null || isPinnedActivityRunnable(context, it) } &&
        pinned.keyboard.let { it == null || isPinnedKeyboardRunnable(context, it) }

/** Verifies a pinned recognition service component via direct lookup before any intent fallback. */
@Suppress("DEPRECATION")
private fun PackageManager.isPinnedServiceRunnable(service: ComponentName): Boolean {
    if (service == FUTO_PLACEHOLDER) return false
    val info =
        runCatching { getServiceInfo(service, 0) }.getOrNull()
            ?: queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0)
                .firstOrNull { resolved ->
                    resolved.serviceInfo?.let { ComponentName(it.packageName, it.name) == service } == true
                }?.serviceInfo
    return info != null && info.permission == BIND_RECOGNITION_SERVICE && isRunnableDictationComponent(info)
}

/** Verifies a pinned recognition activity component and its optional launch permission. */
@Suppress("DEPRECATION")
private fun PackageManager.isPinnedActivityRunnable(
    context: Context,
    activity: ComponentName,
): Boolean {
    val info =
        runCatching { getActivityInfo(activity, 0) }.getOrNull()
            ?: queryIntentActivities(conversationDictationRecognitionActivityIntent(), 0)
                .firstOrNull { resolved ->
                    resolved.activityInfo?.let { ComponentName(it.packageName, it.name) == activity } == true
                }?.activityInfo
            ?: return false
    val permitted =
        info.permission == null ||
            ContextCompat.checkSelfPermission(context, info.permission) == PackageManager.PERMISSION_GRANTED
    return permitted && isRunnableDictationComponent(info)
}

/** Verifies a pinned keyboard service component without loading labels or unrelated apps. */
private fun PackageManager.isPinnedKeyboardRunnable(
    context: Context,
    keyboard: ComponentName,
): Boolean {
    val info =
        runCatching { getServiceInfo(keyboard, 0) }.getOrNull()
            ?: context
                .getSystemService(InputMethodManager::class.java)
                ?.inputMethodList
                .orEmpty()
                .firstOrNull { ComponentName(it.serviceInfo.packageName, it.serviceInfo.name) == keyboard }
                ?.serviceInfo
    return info != null && isRunnableDictationComponent(info)
}

/** Reports whether [info] and its owning application are enabled, exported, and not test-only. */
internal fun PackageManager.isRunnableDictationComponent(info: ComponentInfo): Boolean {
    val component = ComponentName(info.packageName, info.name)
    val setting = getComponentEnabledSetting(component)
    val enabled =
        setting == PackageManager.COMPONENT_ENABLED_STATE_ENABLED ||
            (setting == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT && info.enabled)
    val appSetting = getApplicationEnabledSetting(info.packageName)
    val appEnabled =
        appSetting == PackageManager.COMPONENT_ENABLED_STATE_ENABLED ||
            (appSetting == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT && info.applicationInfo.enabled)
    return enabled &&
        appEnabled &&
        info.exported &&
        info.applicationInfo.flags and ApplicationInfo.FLAG_TEST_ONLY == 0
}
