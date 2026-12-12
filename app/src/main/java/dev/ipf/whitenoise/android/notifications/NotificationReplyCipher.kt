package dev.ipf.whitenoise.android.notifications

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dev.ipf.whitenoise.android.media.AES_GCM_IV_BYTES
import dev.ipf.whitenoise.android.media.AES_GCM_TAG_BYTES
import dev.ipf.whitenoise.android.media.newAesGcmDecryptCipher
import dev.ipf.whitenoise.android.media.newAesGcmEncryptCipher
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.KeyStore
import java.util.UUID
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

internal data class EncryptedNotificationReply(
    val initializationVector: ByteArray,
    val ciphertext: ByteArray,
) {
    override fun equals(other: Any?): Boolean =
        other is EncryptedNotificationReply &&
            initializationVector.contentEquals(other.initializationVector) &&
            ciphertext.contentEquals(other.ciphertext)

    override fun hashCode(): Int = 31 * initializationVector.contentHashCode() + ciphertext.contentHashCode()
}

/**
 * Seals notification replies before they enter WorkManager's plaintext database.
 * The stable request id and all routing metadata are authenticated as associated
 * data so ciphertext cannot be moved to another work request or destination.
 */
internal class NotificationReplyCipher(
    private val secretKey: SecretKey,
) {
    fun encrypt(
        reply: String,
        requestId: UUID,
        action: NotificationAction,
    ): EncryptedNotificationReply {
        val cipher = newAesGcmEncryptCipher(secretKey, associatedData(requestId, action))
        return EncryptedNotificationReply(cipher.iv, cipher.doFinal(reply.toByteArray(Charsets.UTF_8)))
    }

    fun decrypt(
        encryptedReply: EncryptedNotificationReply,
        requestId: UUID,
        action: NotificationAction,
    ): String {
        require(encryptedReply.initializationVector.size == AES_GCM_IV_BYTES) { "Invalid notification reply IV" }
        require(encryptedReply.ciphertext.size >= AES_GCM_TAG_BYTES) { "Invalid notification reply ciphertext" }
        val cipher =
            newAesGcmDecryptCipher(
                secretKey,
                encryptedReply.initializationVector,
                associatedData(requestId, action),
            )
        return cipher.doFinal(encryptedReply.ciphertext).toString(Charsets.UTF_8)
    }

    companion object {
        private const val AAD_DOMAIN = "whitenoise.notification-reply"
        private const val AAD_VERSION = 1
        private const val KEY_ALIAS = "whitenoise_notification_reply_aes_gcm_v1"
        private const val ANDROID_KEY_STORE = "AndroidKeyStore"
        private const val KEY_SIZE_BITS = 256
        private val KEY_LOCK = Any()

        @Volatile
        private var cachedCipher: NotificationReplyCipher? = null

        fun create(): NotificationReplyCipher =
            cachedCipher ?: synchronized(KEY_LOCK) {
                cachedCipher ?: NotificationReplyCipher(getOrCreateSecretKey()).also { cachedCipher = it }
            }

        private fun getOrCreateSecretKey(): SecretKey {
            val keyStore = KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }
            (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
            check(!keyStore.containsAlias(KEY_ALIAS)) { "Missing notification reply encryption key" }
            val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEY_STORE)
            keyGenerator.init(
                KeyGenParameterSpec
                    .Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(KEY_SIZE_BITS)
                    .build(),
            )
            return keyGenerator.generateKey()
        }

        private fun associatedData(
            requestId: UUID,
            action: NotificationAction,
        ): ByteArray =
            ByteArrayOutputStream().use { bytes ->
                DataOutputStream(bytes).use { output ->
                    output.writeCanonicalString(AAD_DOMAIN)
                    output.writeInt(AAD_VERSION)
                    output.writeLong(requestId.mostSignificantBits)
                    output.writeLong(requestId.leastSignificantBits)
                    output.writeCanonicalString(action.kind.name)
                    output.writeCanonicalString(action.target.accountRef)
                    output.writeCanonicalString(action.target.groupIdHex)
                    output.writeCanonicalNullableString(action.target.messageIdHex)
                    output.writeCanonicalString(action.target.kind.name)
                    output.writeCanonicalString(action.notificationTag)
                    output.writeInt(action.notificationId)
                }
                bytes.toByteArray()
            }

        private fun DataOutputStream.writeCanonicalString(value: String) {
            val encoded = value.toByteArray(Charsets.UTF_8)
            writeInt(encoded.size)
            write(encoded)
        }

        private fun DataOutputStream.writeCanonicalNullableString(value: String?) {
            writeBoolean(value != null)
            if (value != null) writeCanonicalString(value)
        }
    }
}
