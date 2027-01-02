package dev.ipf.whitenoise.android.translation

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import java.security.MessageDigest

internal const val OFFLINE_TRANSLATOR_PACKAGE = "dev.davidv.translator"
internal const val OFFLINE_TRANSLATOR_ACTION = "dev.davidv.translator.ITranslationService"
internal const val OFFLINE_TRANSLATOR_SIGNER = "2b3806e745d809018a51be58d0635ffc74cc9733439407ab1ed0424a4db3e1fb"

/** [engineVersion] determines which known language directions are available to requests. */
internal data class VerifiedTranslationService(
    val component: ComponentName,
    val identity: TranslationEngineIdentity,
    val engineVersion: String,
)

/** An installed app can be replaced while its finished translation waits to be sent. */
internal data class TranslationProviderInstallation(
    val firstInstallTime: Long,
    val lastUpdateTime: Long,
    val versionCode: Long,
    val enabled: Boolean,
)

/** Read the selected app's lifetime without resolving or binding its service. */
internal fun Context.translationProviderInstallation(provider: TranslationProvider): TranslationProviderInstallation? =
    runCatching {
        val info =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(provider.packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                packageManager.getPackageInfo(provider.packageName, 0)
            }
        TranslationProviderInstallation(
            firstInstallTime = info.firstInstallTime,
            lastUpdateTime = info.lastUpdateTime,
            versionCode = info.longVersionCode,
            enabled = info.applicationInfo?.enabled == true,
        )
    }.getOrNull()

/** Never uses another package or trusts a self-declared local capability. */
internal fun discoverOfflineTranslator(
    context: Context,
    provider: TranslationProvider = TranslationProvider.OFFLINE_TRANSLATOR,
): VerifiedTranslationService {
    val manager = context.packageManager
    val info = installedTranslatorPackage(manager, provider.packageName)
    validateTranslatorPackage(info, provider)
    val intent = Intent(provider.action).setPackage(provider.packageName)
    val service =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            manager.resolveService(intent, PackageManager.ResolveInfoFlags.of(0))?.serviceInfo
        } else {
            manager.resolveService(intent, 0)?.serviceInfo
        }
    if (!compatibleTranslatorService(service, provider)) {
        throw TranslationException(TranslationFailure.INCOMPATIBLE_ENGINE)
    }
    checkNotNull(service)
    return VerifiedTranslationService(
        ComponentName(service.packageName, service.name),
        TranslationEngineIdentity(provider.packageName, provider.signer, info.longVersionCode),
        checkNotNull(info.versionName),
    )
}

/** Read the package and its current signer using the platform API for this Android release. */
private fun installedTranslatorPackage(
    manager: PackageManager,
    packageName: String,
): PackageInfo =
    try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            manager.getPackageInfo(
                packageName,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
            )
        } else {
            manager.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        }
    } catch (_: PackageManager.NameNotFoundException) {
        throw TranslationException(TranslationFailure.MISSING_ENGINE)
    }

/** Match exactly one current signing certificate. */
private fun hasTranslatorSigner(
    info: PackageInfo,
    signer: String,
): Boolean {
    val signers = info.signingInfo?.apkContentsSigners.orEmpty()
    return signers.size == 1 && certificateHash(signers.single().toByteArray()) == signer
}

/** True when the installed package is signed solely by the selected provider's pinned certificate. */
internal fun hasVerifiedOfflineTranslatorPackage(
    context: Context,
    provider: TranslationProvider = TranslationProvider.OFFLINE_TRANSLATOR,
): Boolean =
    runCatching {
        hasTranslatorSigner(installedTranslatorPackage(context.packageManager, provider.packageName), provider.signer)
    }.getOrDefault(false)

/** Disallow unsigned, differently signed and pre-AIDL releases before resolving their service. */
private fun validateTranslatorPackage(
    info: PackageInfo,
    provider: TranslationProvider,
) {
    if (!hasTranslatorSigner(info, provider.signer)) {
        throw TranslationException(TranslationFailure.UNVERIFIED_ENGINE)
    }
    val version = OfflineTranslatorVersion.parseSupported(info.versionName)
    val minimum =
        when (provider) {
            TranslationProvider.OFFLINE_TRANSLATOR -> OfflineTranslatorVersion.minimum
            TranslationProvider.PERFECT_OFFLINE_TRANSLATOR -> OfflineTranslatorVersion(1, 5, 8)
        }
    if (version == null || version < minimum) {
        throw TranslationException(TranslationFailure.INCOMPATIBLE_ENGINE)
    }
}

/** Require an enabled public service inside the pinned package, and the known component for Perfect. */
private fun compatibleTranslatorService(
    service: ServiceInfo?,
    provider: TranslationProvider,
): Boolean {
    if (service?.packageName != provider.packageName) return false
    if (!service.permission.isNullOrEmpty() || !service.exported || !service.enabled) return false
    return provider != TranslationProvider.PERFECT_OFFLINE_TRANSLATOR ||
        service.name == "app.offlinetranslator.service.OfflineTranslationService"
}

internal fun certificateHash(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
        "%02x".format(it)
    }
