package dev.ipf.whitenoise.android.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.ProviderException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Verifies account-scoped disk resets preserve other accounts, prune evicted owners, and survive Keystore faults. */
internal class DiskByteCacheAccountIndexTest : DiskByteCacheTestBase() {
    /** Account-scoped reset batches deletions into one index rewrite while keeping other accounts across restart. */
    @Test
    fun checkedClearAccountPreservesOtherAccountsAcrossRestart() {
        val accountA = "acct-a-${UUID.randomUUID()}"
        val accountB = "acct-b-${UUID.randomUUID()}"
        val keyA = "$accountA|grp|msg-a|0"
        val legacyCache = DiskByteCache(dir, 16_384, keyProvider)
        legacyCache.put("legacy|grp|msg|0", byteArrayOf(9, 9))

        val writer = DiskByteCache(dir, 16_384, keyProvider, bodyFenceAccount = ::attachmentCacheAccount)
        val tokenA = checkNotNull(AttachmentBodyFence.capture(accountA))
        val tokenB = checkNotNull(AttachmentBodyFence.capture(accountB))
        writer.put(keyA, byteArrayOf(1, 2, 3), writer.capturePublicationToken(), bodyToken = tokenA)
        val keysB = (0 until 5).map { "$accountB|grp|msg-b-$it|0" }
        keysB.forEach { key ->
            writer.put(key, byteArrayOf(4, 5, 6), writer.capturePublicationToken(), bodyToken = tokenB)
        }

        val keyReads = AtomicInteger(0)
        val countingProvider =
            DiskByteCacheKeyProvider {
                keyReads.incrementAndGet()
                keyProvider.getOrCreate()
            }
        val restarted = DiskByteCache(dir, 16_384, countingProvider, bodyFenceAccount = ::attachmentCacheAccount)
        restarted.prepare()
        keyReads.set(0)

        assertTrue(restarted.checkedClearAccount(accountB))
        // Batched removeAll performs a single encrypted owner-index write for all 5 deleted entries, not O(N) writes.
        assertEquals(1, keyReads.get())
        keysB.forEach { assertFalse(restarted.contains(it)) }
        assertFalse(restarted.contains("legacy|grp|msg|0"))
        assertTrue(restarted.get(keyA)!!.contentEquals(byteArrayOf(1, 2, 3)))
        assertEquals(1, restarted.accountOwnerEntryCount())
    }

    /** LRU eviction, remove, tag eviction, discard, hydration trim, and failed rename prune stale owner entries. */
    @Test
    fun evictionAndRemovalPathsPruneOwnerIndexEntries() {
        val account = "acct-prune-${UUID.randomUUID()}"
        val token = checkNotNull(AttachmentBodyFence.capture(account))
        val cache =
            DiskByteCache(dir, maxBytes = 600, keyProvider = keyProvider, bodyFenceAccount = ::attachmentCacheAccount)
        val payload = ByteArray(120) { 3 }
        repeat(6) { idx ->
            cache.put("$account|grp|lru-$idx|0", payload, cache.capturePublicationToken(), bodyToken = token)
        }
        assertEquals(cache.size(), cache.accountOwnerEntryCount())

        cache.remove("$account|grp|lru-5|0")
        assertEquals(cache.size(), cache.accountOwnerEntryCount())

        val tagged = "$account|grp|tagged|0"
        cache.put(tagged, ByteArray(40) { 4 }, cache.capturePublicationToken(), "tag-1", bodyToken = token)
        assertEquals(1, cache.removeByCiphertextTags(setOf("tag-1")))
        assertEquals(cache.size(), cache.accountOwnerEntryCount())

        val discardable = "$account|grp|discard|0"
        val discardBytes = ByteArray(40) { 5 }
        cache.put(discardable, discardBytes, cache.capturePublicationToken(), bodyToken = token)
        cache.discardIfMatches(discardable, discardBytes)
        assertEquals(cache.size(), cache.accountOwnerEntryCount())

        val failingRename =
            DiskByteCache(
                dir,
                maxBytes = 600,
                keyProvider = keyProvider,
                renameFile = { _, _ -> false },
                bodyFenceAccount = ::attachmentCacheAccount,
            )
        val beforeFailedPut = failingRename.accountOwnerEntryCount()
        failingRename.put(
            "$account|grp|no-rename|0",
            byteArrayOf(7, 8),
            failingRename.capturePublicationToken(),
            bodyToken = token,
        )
        assertEquals(beforeFailedPut, failingRename.accountOwnerEntryCount())

        // Hydration with a tighter cap prunes trimmed entries from the owner index too.
        val shrunk =
            DiskByteCache(dir, maxBytes = 250, keyProvider = keyProvider, bodyFenceAccount = ::attachmentCacheAccount)
        shrunk.prepare()
        assertEquals(shrunk.size(), shrunk.accountOwnerEntryCount())
    }

    /** Transient Keystore read fault never wipes another account's persisted attribution on subsequent writes. */
    @Test
    fun transientKeystoreReadFailureDoesNotWipePersistedAttribution() {
        val accountA = "acct-ks-a-${UUID.randomUUID()}"
        val accountB = "acct-ks-b-${UUID.randomUUID()}"
        val keyA = "$accountA|grp|msg-a|0"
        val keyB = "$accountB|grp|msg-b|0"
        val tokenA = checkNotNull(AttachmentBodyFence.capture(accountA))
        val tokenB = checkNotNull(AttachmentBodyFence.capture(accountB))

        val initial = DiskByteCache(dir, 8192, keyProvider, bodyFenceAccount = ::attachmentCacheAccount)
        initial.put(keyA, byteArrayOf(10, 20, 30), initial.capturePublicationToken(), bodyToken = tokenA)
        val slotA = checkNotNull(dir.listFiles()?.firstOrNull { it.name.endsWith(".enc") }?.name)

        val keystoreUnavailable = AtomicBoolean(true)
        val flakyKeyProvider =
            DiskByteCacheKeyProvider {
                if (keystoreUnavailable.get()) throw ProviderException("transient keystore lock")
                keyProvider.getOrCreate()
            }
        val flakyIndex = DiskByteCacheAccountIndex(dir, flakyKeyProvider)
        // Recording during a transient Keystore read fault must not overwrite account-owners.idx on disk.
        flakyIndex.record("slot-b.enc", accountB)
        assertEquals(accountB, flakyIndex.accountFor("slot-b.enc"))
        assertEquals(null, flakyIndex.accountFor(slotA))

        // Once Keystore recovers, in-process lookup merges on-disk attribution and disk resets preserve account A.
        keystoreUnavailable.set(false)
        assertEquals(accountA, flakyIndex.accountFor(slotA))
        assertEquals(accountB, flakyIndex.accountFor("slot-b.enc"))

        val recovered = DiskByteCache(dir, 8192, flakyKeyProvider, bodyFenceAccount = ::attachmentCacheAccount)
        recovered.put(keyB, byteArrayOf(40, 50, 60), recovered.capturePublicationToken(), bodyToken = tokenB)
        assertTrue(recovered.checkedClearAccount(accountB))
        assertFalse(recovered.contains(keyB))
        assertTrue(recovered.get(keyA)!!.contentEquals(byteArrayOf(10, 20, 30)))
    }

    /** Active materialize() leases for one account survive checkedClearAccount for another account until closed. */
    @Test
    fun activeMaterializeLeaseSurvivesOtherAccountsCheckedClear() {
        val accountA = "acct-lease-a-${UUID.randomUUID()}"
        val accountB = "acct-lease-b-${UUID.randomUUID()}"
        val keyA = "$accountA|grp|msg-a|0"
        val keyB = "$accountB|grp|msg-b|0"
        val tokenA = checkNotNull(AttachmentBodyFence.capture(accountA))
        val tokenB = checkNotNull(AttachmentBodyFence.capture(accountB))
        val cache = DiskByteCache(dir, 8192, keyProvider, bodyFenceAccount = ::attachmentCacheAccount)
        cache.put(keyA, byteArrayOf(1, 2, 3, 4), cache.capturePublicationToken(), bodyToken = tokenA)
        cache.put(keyB, byteArrayOf(5, 6, 7, 8), cache.capturePublicationToken(), bodyToken = tokenB)

        val leaseA = checkNotNull(cache.materialize(keyA))
        try {
            assertTrue(leaseA.file.isFile)
            assertTrue(cache.checkedClearAccount(accountB))
            assertTrue(leaseA.file.isFile)
            assertTrue(leaseA.file.readBytes().contentEquals(byteArrayOf(1, 2, 3, 4)))
        } finally {
            leaseA.close()
        }
        assertFalse(leaseA.file.exists())
    }
}
