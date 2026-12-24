package dev.ipf.whitenoise.android.notifications

import dev.ipf.whitenoise.android.state.SecureStoreKeyProvider
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Hands out one AES key and counts the requests made on the thread that created it.
 *
 * [PushTokenStore.installKeyProvider] is process-wide, so the application's startup work, or work an earlier test
 * left running, can open its own store with this provider while a test is counting. Those requests get the key
 * but stay out of [count].
 */
internal class OwnThreadKeyUses : SecureStoreKeyProvider {
    private val owner = Thread.currentThread()
    private val key = KeyGenerator.getInstance("AES").apply { init(AES_KEY_BITS) }.generateKey()

    /** Requests made so far on the owning thread. Read it on that thread. */
    var count = 0
        private set

    /** Hands out the key, counting the request when the owning thread made it. */
    override fun secretKey(): SecretKey {
        if (Thread.currentThread() === owner) count++
        return key
    }

    private companion object {
        const val AES_KEY_BITS = 256
    }
}
