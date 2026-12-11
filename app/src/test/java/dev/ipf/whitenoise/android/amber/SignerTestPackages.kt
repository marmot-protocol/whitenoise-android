package dev.ipf.whitenoise.android.amber

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ProviderInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import org.robolectric.Shadows.shadowOf

internal val AMBER_CERT = byteArrayOf(1, 2, 3)

internal fun testSigningInfo(vararg certificates: ByteArray): SigningInfo =
    SigningInfo().also { shadowOf(it).setSignatures(certificates.map { bytes -> Signature(bytes) }.toTypedArray()) }

internal fun testProviderInfo(
    packageName: String,
    authority: String,
    enabled: Boolean = true,
    exported: Boolean = true,
    applicationInfo: ApplicationInfo = ApplicationInfo().apply { this.packageName = packageName },
): ProviderInfo =
    ProviderInfo().apply {
        this.packageName = packageName
        this.name = "$packageName.SignerContentProvider"
        this.authority = authority
        this.enabled = enabled
        this.exported = exported
        this.applicationInfo = applicationInfo
    }

internal fun Context.installSigner(
    packageName: String,
    vararg certificates: ByteArray,
    versionName: String = "6.4.0",
    providers: Array<ProviderInfo>? = null,
) {
    val appInfo = ApplicationInfo().apply { this.packageName = packageName }
    shadowOf(packageManager).installPackage(
        PackageInfo().apply {
            this.packageName = packageName
            this.versionName = versionName
            applicationInfo = appInfo
            signingInfo = testSigningInfo(*certificates)
            this.providers = providers
        },
    )
}
