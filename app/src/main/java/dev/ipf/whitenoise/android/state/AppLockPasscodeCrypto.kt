package dev.ipf.whitenoise.android.state

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import android.util.Base64
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.MessageDigest
import java.security.ProviderException
import java.security.SecureRandom
import java.text.Normalizer
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/** User-chosen input format for a White Noise passcode; stored only as a keyboard hint. */
enum class AppLockPasscodeKind(
    val preferenceValue: String,
) {
    Pin("pin"),
    Passphrase("passphrase"),
    ;

    companion object {
        /** Reject an unknown credential kind instead of guessing how to normalize its input. */
        fun fromPreference(value: String?): AppLockPasscodeKind? = entries.firstOrNull { it.preferenceValue == value }
    }
}

/** Validation outcome for a newly entered PIN or passphrase. */
internal enum class PasscodeValidationError {
    TooShort,
    TooLong,
    DigitsOnlyRequired,
    BlankNotAllowed,
}

/** Persisted verifier metadata; never holds the passcode or raw PBKDF2 output. */
internal data class AppLockPasscodeVerifierRecord(
    val version: Int,
    val kind: AppLockPasscodeKind,
    val saltBase64: String,
    val iterations: Int,
    val macBase64: String,
)

/** Abstraction for the non-exportable HMAC-SHA256 key that binds the verifier to this device. */
internal interface PasscodeHmacProvider {
    /** Computes HMAC-SHA256 over [data] using the existing key, or creates it when [createIfMissing] is true. */
    fun sign(
        data: ByteArray,
        createIfMissing: Boolean,
    ): ByteArray

    /** Deletes the device HMAC key when passcode lock is intentionally turned off or replaced. */
    fun deleteKey()

    /** Checks whether the existing verifier key is available without generating one. */
    fun hasKey(): Boolean
}

/**
 * Android Keystore HMAC-SHA256 provider.
 *
 * Initial key creation prefers StrongBox and falls back to the platform's Android Keystore provider.
 * Once a verifier key exists, transient Keystore faults are surfaced and never silently rotate the key.
 */
internal class AndroidKeystorePasscodeHmacProvider(
    private val alias: String = KEY_ALIAS,
) : PasscodeHmacProvider {
    override fun sign(
        data: ByteArray,
        createIfMissing: Boolean,
    ): ByteArray {
        val key = loadKey(createIfMissing)
        val mac = Mac.getInstance(HMAC_ALGORITHM)
        mac.init(key)
        return mac.doFinal(data)
    }

    override fun deleteKey() {
        runCatching {
            val keystore = loadKeystore()
            if (keystore.containsAlias(alias)) keystore.deleteEntry(alias)
        }
    }

    override fun hasKey(): Boolean = runCatching { loadKey(createIfMissing = false) }.isSuccess

    /** Only setup can create a missing key. Unlock must use the original key. */
    private fun loadKey(createIfMissing: Boolean): SecretKey {
        val keystore = loadKeystore()
        if (keystore.containsAlias(alias)) {
            return keystore.getKey(alias, null) as? SecretKey
                ?: throw GeneralSecurityException("Passcode HMAC alias $alias is not a secret key")
        }
        if (!createIfMissing) throw GeneralSecurityException("Passcode HMAC key $alias is missing")
        return generateKey()
    }

    /** Prefer StrongBox when supported and otherwise use the platform Keystore. */
    private fun generateKey(): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, ANDROID_KEYSTORE)
        val strongBoxKey =
            try {
                generator.init(buildKeySpec(strongBox = true))
                generator.generateKey()
            } catch (_: StrongBoxUnavailableException) {
                null
            } catch (_: ProviderException) {
                null
            }
        if (strongBoxKey != null) return strongBoxKey
        generator.init(buildKeySpec(strongBox = false))
        return generator.generateKey()
    }

    /** Constrain the verifier key to signing with SHA-256. */
    private fun buildKeySpec(strongBox: Boolean): KeyGenParameterSpec =
        KeyGenParameterSpec
            .Builder(alias, KeyProperties.PURPOSE_SIGN)
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setKeySize(HMAC_KEY_BITS)
            .setUserAuthenticationRequired(false)
            .apply { if (strongBox) setIsStrongBoxBacked(true) }
            .build()

    /** Load the app’s Keystore namespace on the worker thread. */
    private fun loadKeystore(): KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    companion object {
        const val KEY_ALIAS = "whitenoise.app_lock.passcode_mac.v1"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val HMAC_ALGORITHM = "HmacSHA256"
        private const val HMAC_KEY_BITS = 256
    }
}

/**
 * Validates a newly chosen PIN or passphrase.
 *
 * PINs require 6..64 ASCII digits. Passphrases are NFC-normalized, require 6..128 Unicode code points,
 * and must contain at least one non-whitespace character (exact whitespace is preserved if non-blank).
 */
internal fun validatePasscodeInput(
    raw: String,
    kind: AppLockPasscodeKind,
): PasscodeValidationError? =
    when (kind) {
        AppLockPasscodeKind.Pin ->
            when {
                raw.any { it !in '0'..'9' } -> PasscodeValidationError.DigitsOnlyRequired
                raw.length < MIN_PASSCODE_LENGTH -> PasscodeValidationError.TooShort
                raw.length > MAX_PIN_LENGTH -> PasscodeValidationError.TooLong
                else -> null
            }
        AppLockPasscodeKind.Passphrase -> {
            val normalized = Normalizer.normalize(raw, Normalizer.Form.NFC)
            val codePoints = normalized.codePointCount(0, normalized.length)
            when {
                normalized.isBlank() -> PasscodeValidationError.BlankNotAllowed
                codePoints < MIN_PASSCODE_LENGTH -> PasscodeValidationError.TooShort
                codePoints > MAX_PASSPHRASE_CODE_POINTS -> PasscodeValidationError.TooLong
                else -> null
            }
        }
    }

/**
 * Derives and verifies device-bound White Noise passcode verifiers.
 *
 * Format v1:
 * 1. NFC-normalize input and encode to UTF-8 (note: JVM String normalization is immutable, so zeroization is
 *    best-effort on intermediate ByteArray/CharArray buffers).
 * 2. Compute `pre = HMAC-SHA256(key = salt, data = "white-noise-app-lock-v1\u0000" || utf8)` and lowercase-hex it
 *    to 64 pure-ASCII chars so PBKDF2-HMAC-SHA256 produces identical output across Android Conscrypt and JVM JCE
 *    for arbitrary Unicode passphrases.
 * 3. Stretch with `PBKDF2WithHmacSHA256` (default 600,000 iterations, 256-bit output).
 * 4. Bind to this device by signing `"white-noise-passcode-verifier-v1\u0000" || version || "\u0000" || kind ||
 *    "\u0000" || iterations || "\u0000" || salt || derived` with the non-exportable Keystore HMAC-SHA256 key.
 * 5. Compare fixed-length 32-byte tags with constant-time [MessageDigest.isEqual].
 */
internal class AppLockPasscodeCrypto(
    private val hmacProvider: PasscodeHmacProvider,
    private val iterations: Int = DEFAULT_PBKDF2_ITERATIONS,
    private val random: SecureRandom = SecureRandom(),
) {
    /** Creates a new salted, device-bound verifier for a validated [raw] passcode. */
    fun createVerifier(
        raw: String,
        kind: AppLockPasscodeKind,
    ): AppLockPasscodeVerifierRecord {
        require(validatePasscodeInput(raw, kind) == null) { "Invalid passcode input" }
        val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
        val mac = computeVerifierMac(raw, kind, salt, iterations, createKeyIfMissing = true)
        return try {
            AppLockPasscodeVerifierRecord(
                version = VERIFIER_VERSION,
                kind = kind,
                saltBase64 = Base64.encodeToString(salt, Base64.NO_WRAP),
                iterations = iterations,
                macBase64 = Base64.encodeToString(mac, Base64.NO_WRAP),
            )
        } finally {
            mac.fill(0)
        }
    }

    /** Rejects incompatible or malformed verifiers before admitting grace or biometric authentication. */
    fun isValidRecord(record: AppLockPasscodeVerifierRecord): Boolean =
        record.version == VERIFIER_VERSION &&
            record.iterations in MIN_ITERATIONS..MAX_ITERATIONS &&
            decodeFixedLength(record.saltBase64, SALT_BYTES) != null &&
            decodeFixedLength(record.macBase64, MAC_BYTES) != null

    /** Checks the record and input format before comparing the two fixed-length MACs in constant time. */
    fun verify(
        candidate: String,
        record: AppLockPasscodeVerifierRecord,
    ): Boolean {
        val salt = decodeFixedLength(record.saltBase64, SALT_BYTES)
        val expectedMac = decodeFixedLength(record.macBase64, MAC_BYTES)
        val supported = record.version == VERIFIER_VERSION && record.iterations in MIN_ITERATIONS..MAX_ITERATIONS
        val valid = supported && validatePasscodeInput(candidate, record.kind) == null
        if (!valid || salt == null || expectedMac == null) return false
        val actualMac = computeVerifierMac(candidate, record.kind, salt, record.iterations, createKeyIfMissing = false)
        return try {
            actualMac.size == MAC_BYTES && MessageDigest.isEqual(actualMac, expectedMac)
        } finally {
            actualMac.fill(0)
            expectedMac.fill(0)
        }
    }

    /** Derive the verifier from normalized input and release temporary byte arrays after use. */
    private fun computeVerifierMac(
        raw: String,
        kind: AppLockPasscodeKind,
        salt: ByteArray,
        iterationCount: Int,
        createKeyIfMissing: Boolean,
    ): ByteArray {
        val utf8 = Normalizer.normalize(raw, Normalizer.Form.NFC).toByteArray(Charsets.UTF_8)
        val preHashed = hmacSha256(key = salt, prefix = PREHASH_DOMAIN, payload = utf8)
        val asciiHex = toLowerHexChars(preHashed)
        val spec = PBEKeySpec(asciiHex, salt, iterationCount, DERIVED_KEY_BITS)
        var derived: ByteArray? = null
        var macInput: ByteArray? = null
        return try {
            derived = SecretKeyFactory.getInstance(PBKDF2_ALGORITHM).generateSecret(spec).encoded
            macInput = buildMacInput(kind, iterationCount, salt, derived)
            hmacProvider.sign(macInput, createIfMissing = createKeyIfMissing)
        } finally {
            utf8.fill(0)
            preHashed.fill(0)
            asciiHex.fill('\u0000')
            spec.clearPassword()
            derived?.fill(0)
            macInput?.fill(0)
        }
    }

    /** Prepare a fixed-length input before adapting the passphrase to the JCE character API. */
    private fun hmacSha256(
        key: ByteArray,
        prefix: ByteArray,
        payload: ByteArray,
    ): ByteArray {
        val mac = Mac.getInstance(HMAC_ALGORITHM)
        mac.init(javax.crypto.spec.SecretKeySpec(key, HMAC_ALGORITHM))
        mac.update(prefix)
        return mac.doFinal(payload)
    }

    /** Bind the verifier to the credential kind, iteration count and salt. */
    private fun buildMacInput(
        kind: AppLockPasscodeKind,
        iterationCount: Int,
        salt: ByteArray,
        derived: ByteArray,
    ): ByteArray {
        val header =
            "$VERIFIER_DOMAIN$VERIFIER_VERSION\u0000${kind.preferenceValue}\u0000$iterationCount\u0000"
                .toByteArray(Charsets.UTF_8)
        return ByteArray(header.size + salt.size + derived.size).apply {
            header.copyInto(this, destinationOffset = 0)
            salt.copyInto(this, destinationOffset = header.size)
            derived.copyInto(this, destinationOffset = header.size + salt.size)
        }
    }

    /** Reject malformed or truncated fields before asking the Keystore to verify a candidate. */
    private fun decodeFixedLength(
        encoded: String,
        expectedBytes: Int,
    ): ByteArray? =
        runCatching { Base64.decode(encoded, Base64.NO_WRAP) }
            .getOrNull()
            ?.takeIf { it.size == expectedBytes }

    /** Use ASCII for consistent PBKDF2 input across Android and JVM providers. */
    private fun toLowerHexChars(bytes: ByteArray): CharArray {
        val out = CharArray(bytes.size * 2)
        for (index in bytes.indices) {
            val value = bytes[index].toInt() and 0xFF
            out[index * 2] = HEX_DIGITS[value ushr BITS_PER_HEX_DIGIT]
            out[index * 2 + 1] = HEX_DIGITS[value and 0x0F]
        }
        return out
    }

    companion object {
        private const val BITS_PER_HEX_DIGIT = 4
        const val VERIFIER_VERSION = 1
        const val DEFAULT_PBKDF2_ITERATIONS = 600_000
        const val MIN_ITERATIONS = 1_000
        const val MAX_ITERATIONS = 5_000_000
        const val SALT_BYTES = 32
        const val MAC_BYTES = 32
        private const val DERIVED_KEY_BITS = 256
        private const val PBKDF2_ALGORITHM = "PBKDF2WithHmacSHA256"
        private const val HMAC_ALGORITHM = "HmacSHA256"
        private val PREHASH_DOMAIN = "white-noise-app-lock-v1\u0000".toByteArray(Charsets.UTF_8)
        private const val VERIFIER_DOMAIN = "white-noise-passcode-verifier-v1\u0000"
        private val HEX_DIGITS = "0123456789abcdef".toCharArray()
    }
}

internal const val MIN_PASSCODE_LENGTH = 6
internal const val MAX_PIN_LENGTH = 64
internal const val MAX_PASSPHRASE_CODE_POINTS = 128
