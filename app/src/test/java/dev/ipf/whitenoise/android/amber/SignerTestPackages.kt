package dev.ipf.whitenoise.android.amber

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import org.robolectric.Shadows.shadowOf

internal val AMBER_CERT = byteArrayOf(1, 2, 3)

internal fun testSigningInfo(vararg certificates: ByteArray): SigningInfo =
    SigningInfo().also { shadowOf(it).setSignatures(certificates.map { bytes -> Signature(bytes) }.toTypedArray()) }

internal fun Context.installSigner(
    packageName: String,
    vararg certificates: ByteArray,
) {
    shadowOf(packageManager).installPackage(
        PackageInfo().apply {
            this.packageName = packageName
            versionName = "6.4.0"
            applicationInfo = ApplicationInfo().apply { this.packageName = packageName }
            signingInfo = testSigningInfo(*certificates)
        },
    )
}
