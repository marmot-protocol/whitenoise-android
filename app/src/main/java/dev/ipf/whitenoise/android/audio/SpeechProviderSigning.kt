package dev.ipf.whitenoise.android.audio

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.security.MessageDigest

internal const val OFFLINE_SPEECH_TO_TEXT_PACKAGE = "app.offlinespeechtotext"

// Verified against production APKs. A new distribution signing key requires separate verification.
internal const val OFFLINE_SPEECH_TO_TEXT_SIGNER = "3f23b7b5920072e9f1dd4e49c9c051e5c2c374504a644f693be4093ab86638ff"

internal val offlineSpeechRecognitionService: ComponentName by lazy {
    ComponentName(OFFLINE_SPEECH_TO_TEXT_PACKAGE, "dev.notune.transcribe.VoiceRecognitionService")
}

/** Installation metadata used to notice provider changes across an asynchronous speech hand-off. */
internal data class SpeechProviderInstallation(
    val signer: String?,
    val firstInstallTime: Long,
    val lastUpdateTime: Long,
    val versionCode: Long,
)

@Suppress("DEPRECATION")
internal fun PackageManager.speechProviderInstallation(packageName: String): SpeechProviderInstallation? =
    runCatching {
        val installed = getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        val currentSigner = installed.signingInfo?.apkContentsSigners?.singleOrNull()
        val signer =
            currentSigner?.let { signature ->
                MessageDigest.getInstance("SHA-256").digest(signature.toByteArray()).joinToString("") {
                    "%02x".format(it)
                }
            }
        SpeechProviderInstallation(
            signer,
            installed.firstInstallTime,
            installed.lastUpdateTime,
            installed.longVersionCode,
        )
    }.getOrNull()

/** Recovery guidance shown when no usable speech recognition provider is ready for dictation. */
internal enum class DictationProviderRecoveryGuidance {
    MissingOfflineProvider,
    VerifiedOfflineSetupNeeded,
    GenericUnavailable,
}

/**
 * Picks dictation recovery guidance from the user's [chosenPackage] and [offlineInstallation],
 * recommending setup only for the signer-verified offline provider.
 */
internal fun dictationProviderRecoveryGuidance(
    chosenPackage: String?,
    offlineInstallation: SpeechProviderInstallation?,
): DictationProviderRecoveryGuidance =
    when {
        chosenPackage != null && chosenPackage != OFFLINE_SPEECH_TO_TEXT_PACKAGE ->
            DictationProviderRecoveryGuidance.GenericUnavailable
        offlineInstallation == null -> DictationProviderRecoveryGuidance.MissingOfflineProvider
        offlineInstallation.isVerifiedOfflineSpeech() -> DictationProviderRecoveryGuidance.VerifiedOfflineSetupNeeded
        else -> DictationProviderRecoveryGuidance.GenericUnavailable
    }

internal fun SpeechProviderInstallation.isVerifiedOfflineSpeech(): Boolean = signer == OFFLINE_SPEECH_TO_TEXT_SIGNER

internal fun PackageManager.verifiedOfflineSpeechProvider(): SpeechProviderInstallation? =
    speechProviderInstallation(OFFLINE_SPEECH_TO_TEXT_PACKAGE)?.takeIf { it.isVerifiedOfflineSpeech() }

internal fun PackageManager.hasVerifiedOfflineSpeechProvider(): Boolean = verifiedOfflineSpeechProvider() != null

/** Verified, enabled Offline Speech to Text new enough to transcribe received audio files on this Android. */
internal fun offlineSpeechReadyForAttachments(context: Context): Boolean {
    val providers =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching { discoverConversationDictationProviders(context) }.getOrNull()
        } else {
            null
        }
    val choice =
        providers
            ?.singleOrNull { it.packageName == OFFLINE_SPEECH_TO_TEXT_PACKAGE }
            ?.choices
            ?.singleOrNull { it.service == offlineSpeechRecognitionService && it.verifiedOffline }
    return choice != null && choice.versionCode >= MIN_FILE_AUDIO_VERSION
}
