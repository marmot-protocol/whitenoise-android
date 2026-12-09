package dev.ipf.whitenoise.android.audio.tts

import android.content.pm.PackageManager
import dev.ipf.whitenoise.android.audio.speechProviderInstallation

/**
 * On-device engines that never send text to a server, keyed by package, with the APK signing-certificate SHA-256
 * values verified against their F-Droid releases. An engine counts as local only when its installed package carries
 * one of these signers; a package name alone proves nothing.
 */
private val localTtsEngineSigners: Map<String, Set<String>> =
    mapOf(
        "com.github.olga_yakovleva.rhvoice.android" to
            setOf("10790273b7c568b3c311354d473d4b83b4820712e1f595e324c4ddb9672bd23a"),
        "com.reecedunn.espeak" to
            setOf("acdee0a53d94886b9824ad748ceae1d7c8d3e15e1de694dc684dfaae62231ea7"),
    )

internal fun PackageManager.isVerifiedLocalTtsEngine(packageName: String): Boolean {
    val allowed = localTtsEngineSigners[packageName] ?: return false
    return speechProviderInstallation(packageName)?.signer in allowed
}
