package dev.ipf.whitenoise.android.translation

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import dev.ipf.whitenoise.android.appModuleFile
import java.security.cert.CertificateFactory
import org.robolectric.Shadows.shadowOf

internal fun Context.installTranslationEngine(
    version: String?,
    code: Long,
    signature: Signature = publisherSignature(),
    exported: Boolean = true,
    provider: TranslationProvider = TranslationProvider.OFFLINE_TRANSLATOR,
    serviceName: String =
        when (provider) {
            TranslationProvider.OFFLINE_TRANSLATOR -> "$OFFLINE_TRANSLATOR_PACKAGE.AidlTranslationService"
            TranslationProvider.PERFECT_OFFLINE_TRANSLATOR ->
                "$PERFECT_TRANSLATOR_PACKAGE.service.OfflineTranslationService"
        },
) {
    val application =
        ApplicationInfo().apply {
            packageName = provider.packageName
            enabled = true
        }
    val packages = shadowOf(packageManager)
    val intent = Intent(provider.action).setPackage(provider.packageName)
    packages.installPackage(
        PackageInfo().apply {
            packageName = provider.packageName
            versionName = version
            setLongVersionCode(code)
            applicationInfo = application
            signingInfo = SigningInfo().also { shadowOf(it).setSignatures(arrayOf(signature)) }
        },
    )
    packages.removeResolveInfosForIntent(intent, provider.packageName)
    packages.addResolveInfoForIntent(
        intent,
        ResolveInfo().apply {
            serviceInfo =
                ServiceInfo().apply {
                    packageName = provider.packageName
                    name = serviceName
                    enabled = true
                    this.exported = exported
                    applicationInfo = application
                }
        },
    )
}

/** Use the actual public release certificate from the checked-in fixture. */
internal fun publisherSignature(file: String = "offline-translator-public.crt"): Signature =
    appModuleFile("src/test/resources/translation/$file").inputStream().use {
        Signature(CertificateFactory.getInstance("X.509").generateCertificate(it).encoded)
    }
