package dev.ipf.whitenoise.android.audio

import android.content.ComponentName
import android.content.pm.PackageManager
import java.security.MessageDigest

internal const val OFFLINE_SPEECH_TO_TEXT_PACKAGE = "app.offlinespeechtotext"

// Verified against production APKs. A new distribution signing key requires separate verification.
internal const val OFFLINE_SPEECH_TO_TEXT_SIGNER = "3f23b7b5920072e9f1dd4e49c9c051e5c2c374504a644f693be4093ab86638ff"
internal val offlineSpeechRecognitionService =
    ComponentName(OFFLINE_SPEECH_TO_TEXT_PACKAGE, "dev.notune.transcribe.VoiceRecognitionService")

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

internal fun PackageManager.verifiedOfflineSpeechProvider(): SpeechProviderInstallation? =
    speechProviderInstallation(OFFLINE_SPEECH_TO_TEXT_PACKAGE)?.takeIf { it.signer == OFFLINE_SPEECH_TO_TEXT_SIGNER }

internal fun PackageManager.hasVerifiedOfflineSpeechProvider(): Boolean = verifiedOfflineSpeechProvider() != null

/** Verified Offline Speech to Text new enough to transcribe received audio files. */
internal fun PackageManager.offlineSpeechReadyForAttachments(): Boolean {
    val version = verifiedOfflineSpeechProvider()?.versionCode ?: 0L
    return version >= MIN_FILE_AUDIO_VERSION
}
