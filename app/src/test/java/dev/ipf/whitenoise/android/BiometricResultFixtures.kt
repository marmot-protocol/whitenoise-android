package dev.ipf.whitenoise.android

import android.hardware.biometrics.BiometricPrompt
import javax.crypto.Cipher
import javax.crypto.KeyGenerator

/** A framework prompt result as the system would deliver it; the constructor is hidden from the SDK stubs. */
internal fun frameworkAuthenticationResult(
    cipher: Cipher?,
    authenticationType: Int = BiometricPrompt.AUTHENTICATION_RESULT_TYPE_DEVICE_CREDENTIAL,
): BiometricPrompt.AuthenticationResult =
    BiometricPrompt.AuthenticationResult::class.java
        .getConstructor(BiometricPrompt.CryptoObject::class.java, Int::class.javaPrimitiveType)
        .newInstance(cipher?.let(BiometricPrompt::CryptoObject), authenticationType)

/**
 * An initialized software AES/GCM cipher standing in for a Keystore cipher, since Robolectric has no AndroidKeyStore.
 */
internal fun softwareGcmCipher(): Cipher {
    val key = KeyGenerator.getInstance("AES").apply { init(128) }.generateKey()
    return Cipher.getInstance(SOFTWARE_GCM_TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key) }
}

internal const val SOFTWARE_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
