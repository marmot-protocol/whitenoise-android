package dev.ipf.whitenoise.android.state

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.media.sandbox.installLocalStoreTestKeys
import org.junit.Assert.assertTrue
import java.security.ProviderException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * The real "Delete for me" store behind a Keystore key a test can lock, for #5909. [seal] writes a hide list that no
 * read has decrypted yet, so the next read must reach the key, and [backgroundKeyReads] counts the reads that reached
 * it off the main thread, which are the recovery's scheduled rereads. A test waits on that count instead of on time.
 */
internal class LockableHiddenMessageStore(
    keySeed: Int,
) {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    val securePreferences =
        context.getSharedPreferences(MessageHideSecureStore.SECURE_PREFERENCES_NAME, Context.MODE_PRIVATE)
    private val mainPreferences = context.getSharedPreferences(LEGACY_FILE, Context.MODE_PRIVATE)
    val locked = AtomicBoolean(false)

    /** Answers with a new key, as Android does once the old one is gone, so a sealed payload never opens again. */
    val keyLost = AtomicBoolean(false)
    val backgroundKeyReads = AtomicInteger(0)
    private val keyProvider =
        object : SecureStoreKeyProvider {
            private val key = SecretKeySpec(ByteArray(32) { (it + keySeed).toByte() }, "AES")
            private val replacementKey = SecretKeySpec(ByteArray(32) { (it + keySeed + 1).toByte() }, "AES")

            /** The sealing key, its replacement once lost, or the failure a locked Keystore raises. */
            override fun secretKey(): SecretKey {
                if (Looper.myLooper() != Looper.getMainLooper()) backgroundKeyReads.incrementAndGet()
                if (locked.get()) throw ProviderException("locked")
                return if (keyLost.get()) replacementKey else key
            }
        }

    /** Installs the lockable key and starts from an empty store. */
    fun install() {
        securePreferences.edit().clear().commit()
        MessageHideSecureStore.installKeyProvider(keyProvider)
    }

    /** Removes the sealed payload and restores the shared test keys. */
    fun restore() {
        securePreferences.edit().clear().commit()
        installLocalStoreTestKeys()
    }

    /**
     * Seals [hidden] for [accountRef] and [groupIdHex] through a non-caching store and copies the ciphertext into the
     * real store file, so the process-wide decrypted cache has never seen it. Returns the stored payload.
     */
    fun seal(
        accountRef: String,
        groupIdHex: String,
        hidden: Set<String>,
    ): String {
        val scratch = context.getSharedPreferences(SEAL_FILE, Context.MODE_PRIVATE)
        val sealer = KeystoreSecureStore(null, SEAL_FILE, keyProvider, backingPreferences = scratch)
        val key = checkNotNull(MessageHidePreferences.preferenceKey(accountRef, groupIdHex))
        assertTrue(sealer.replaceAllDurably(mapOf(key to checkNotNull(encodeJsonStringSet(hidden)))))
        val payload = checkNotNull(scratch.getString(PAYLOAD_KEY, null))
        scratch.edit().clear().commit()
        securePreferences.edit().putString(PAYLOAD_KEY, payload).commit()
        return payload
    }

    /** Leaves [hidden] in the plaintext entry an older version wrote, which the store imports once it opens. */
    fun leaveUnmigrated(
        accountRef: String,
        groupIdHex: String,
        hidden: Set<String>,
    ) {
        val key = checkNotNull(MessageHidePreferences.preferenceKey(accountRef, groupIdHex))
        assertTrue(mainPreferences.edit().putStringSet(key, hidden).commit())
    }

    /** The ciphertext the real store file holds now. */
    fun payload(): String? = securePreferences.getString(PAYLOAD_KEY, null)

    private companion object {
        const val LEGACY_FILE = "whitenoise"
        const val SEAL_FILE = "hidden-message-lockable-seal"
        const val PAYLOAD_KEY = "payload"
    }
}
