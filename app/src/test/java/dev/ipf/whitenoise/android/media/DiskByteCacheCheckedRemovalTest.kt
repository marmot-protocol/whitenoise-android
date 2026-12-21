package dev.ipf.whitenoise.android.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException

/** Ensures journal acknowledgement can rely on checked deletion even after a failed attempt. */
internal class DiskByteCacheCheckedRemovalTest : DiskByteCacheTestBase() {
    /** Both false returns and exceptions retain the entry and its sibling until a successful retry. */
    @Test
    fun failedUnlinkPreservesTheExactRetryTarget() {
        listOf(false, true).forEach { throws ->
            var fail = true
            val cache =
                DiskByteCache(dir, 4096, keyProvider, deleteFile = { file ->
                    if (fail && file.name.endsWith(".enc")) {
                        if (throws) throw IOException("injected unlink failure")
                        false
                    } else {
                        file.delete()
                    }
                })
            cache.put("removed", byteArrayOf(1, 2))
            cache.put("sibling", byteArrayOf(3, 4))
            assertFalse(cache.checkedRemove("removed"))
            assertTrue(cache.contains("removed"))
            assertTrue(cache.contains("sibling"))
            fail = false
            assertTrue(cache.checkedRemove("removed"))
            assertFalse(cache.contains("removed"))
            assertTrue(cache.contains("sibling"))
            assertTrue(cache.checkedClear())
        }
    }

    /** A reset covers current uploads, legacy opaque entries and orphan artifacts across all accounts. */
    @Test
    fun checkedClearRetriesEveryNamespaceAndOrphan() {
        DiskByteCache(dir, 4096, keyProvider).put("legacy", byteArrayOf(1))
        var fail = true
        val cache =
            DiskByteCache(
                dir,
                4096,
                keyProvider,
                entryNamespace = "local-upload-v2:",
                deleteFile = { file -> if (fail && file.name.endsWith(".enc")) false else file.delete() },
            )
        cache.put("account-a|group|message|0", byteArrayOf(2))
        cache.put("account-b|group|message|0", byteArrayOf(3))
        File(dir, "orphan.tmp").writeText("temporary")
        assertFalse(cache.checkedClear())
        assertEquals(3, cache.size())
        fail = false
        assertTrue(cache.checkedClear())
        assertEquals(0, cache.size())
        assertTrue(checkNotNull(dir.listFiles()).isEmpty())
    }

    /** An unindexed malformed envelope remains a failure until its physical unlink actually succeeds. */
    @Test
    fun checkedEnumerationCannotSkipAnUnindexedFailedDelete() {
        var fail = true
        val cache =
            DiskByteCache(dir, 4096, keyProvider, deleteFile = { file ->
                if (fail) false else file.delete()
            })
        cache.prepare()
        val orphan = File(dir, "unindexed.enc").apply { writeText("invalid envelope") }
        assertFalse(cache.checkedForEachStoredEntry { _, _ -> true })
        assertTrue(orphan.exists())
        fail = false
        assertTrue(cache.checkedForEachStoredEntry { _, _ -> true })
        assertFalse(orphan.exists())
    }

    /** A directory listing failure cannot masquerade as an empty successful reset. */
    @Test
    fun checkedClearReportsUnreadableDirectory() {
        val unreadable =
            object : File(dir.path) {
                override fun listFiles(): Array<File>? = null
            }
        val cache = DiskByteCache(unreadable, 4096, keyProvider)
        assertFalse(cache.checkedClear())
    }

    /** An indexed but corrupt envelope is removed via checked deletion instead of deadlocking enumeration. */
    @Test
    fun checkedEnumerationDeletesCorruptIndexedEnvelope() {
        val cache = DiskByteCache(dir, 4096, keyProvider)
        cache.put("corrupt", byteArrayOf(1, 2, 3, 4))
        val backing = checkNotNull(dir.listFiles()).single { it.name.endsWith(".enc") }
        backing.writeText("corrupted bytes")
        assertTrue(cache.checkedForEachStoredEntry { _, _ -> true })
        assertFalse(backing.exists())
        assertEquals(0, cache.size())
    }

    /** Account-fenced disk reads miss while reconciling and reject results retired mid-read. */
    @Test
    fun bodyFenceMissesReadsWhileReconcilingAndRejectsMidReadAdvancement() {
        val account =
            java.util.UUID
                .randomUUID()
                .toString()
        val key = "$account|group|message|0"
        val otherKey = "other-$account|group|message|0"
        var advanceOnLease = false
        val cache =
            DiskByteCache(
                cacheDir = dir,
                maxBytes = 4096,
                keyProvider = keyProvider,
                bodyFenceAccount = ::attachmentCacheAccount,
                afterLeasePlaintextWritten = {
                    if (advanceOnLease) {
                        advanceOnLease = false
                        AttachmentBodyFence.advance(account)
                    }
                },
            )
        cache.put(key, byteArrayOf(9, 8, 7))
        cache.put(otherKey, byteArrayOf(4, 5, 6))
        assertTrue(AttachmentBodyFence.beginReconciliation(account))
        try {
            assertFalse(cache.contains(key))
            assertFalse(cache.containsAfterHydration(key))
            assertEquals(null, cache.plaintextSizeOf(key))
            assertEquals(null, cache.get(key))
            assertEquals(null, cache.getIfSmall(key))
            assertEquals(null, cache.materialize(key))
            assertTrue(cache.contains(otherKey))
            assertTrue(cache.get(otherKey)!!.contentEquals(byteArrayOf(4, 5, 6)))
        } finally {
            AttachmentBodyFence.endReconciliation(account)
        }
        assertTrue(cache.contains(key))
        advanceOnLease = true
        assertEquals(null, cache.materialize(key))
        assertTrue(checkNotNull(dir.listFiles()).none { it.name.contains("-lease-") })
    }
}
