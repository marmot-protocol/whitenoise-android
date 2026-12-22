package dev.ipf.whitenoise.android.media

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/** Verifies account-scoped disk resets preserve other accounts' originals across restarts and fail closed on legacy. */
internal class DiskByteCacheAccountIndexTest : DiskByteCacheTestBase() {
    /** Account-scoped reset deletes target and legacy unmapped entries while keeping other accounts across restart. */
    @Test
    fun checkedClearAccountPreservesOtherAccountsAcrossRestart() {
        val accountA = "acct-a-${UUID.randomUUID()}"
        val accountB = "acct-b-${UUID.randomUUID()}"
        val keyA = "$accountA|grp|msg-a|0"
        val keyB = "$accountB|grp|msg-b|0"
        val legacyCache = DiskByteCache(dir, 4096, keyProvider)
        legacyCache.put("legacy|grp|msg|0", byteArrayOf(9, 9))

        val writer = DiskByteCache(dir, 4096, keyProvider, bodyFenceAccount = ::attachmentCacheAccount)
        val tokenA = checkNotNull(AttachmentBodyFence.capture(accountA))
        val tokenB = checkNotNull(AttachmentBodyFence.capture(accountB))
        writer.put(keyA, byteArrayOf(1, 2, 3), writer.capturePublicationToken(), bodyToken = tokenA)
        writer.put(keyB, byteArrayOf(4, 5, 6), writer.capturePublicationToken(), bodyToken = tokenB)

        val restarted = DiskByteCache(dir, 4096, keyProvider, bodyFenceAccount = ::attachmentCacheAccount)
        assertTrue(restarted.checkedClearAccount(accountB))
        assertFalse(restarted.contains(keyB))
        assertFalse(restarted.contains("legacy|grp|msg|0"))
        assertTrue(restarted.get(keyA)!!.contentEquals(byteArrayOf(1, 2, 3)))
    }
}
