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
        cache.put(
            key,
            byteArrayOf(9, 8, 7),
            cache.capturePublicationToken(),
            bodyToken = checkNotNull(AttachmentBodyFence.capture(account)),
        )
        cache.put(
            otherKey,
            byteArrayOf(4, 5, 6),
            cache.capturePublicationToken(),
            bodyToken = checkNotNull(AttachmentBodyFence.capture("other-$account")),
        )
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

    /** An account-fenced cache fails closed on null, wrong-account, or retired body tokens. */
    @Test
    fun fencedPutRejectsNullWrongAccountAndRetiredTokens() {
        val account =
            java.util.UUID
                .randomUUID()
                .toString()
        val other = "other-$account"
        val key = "$account|group|message|0"
        val cache =
            DiskByteCache(
                cacheDir = dir,
                maxBytes = 4096,
                keyProvider = keyProvider,
                bodyFenceAccount = ::attachmentCacheAccount,
            )
        val wrongToken = checkNotNull(AttachmentBodyFence.capture(other))
        val retiredToken = checkNotNull(AttachmentBodyFence.capture(account))
        AttachmentBodyFence.advance(account)

        cache.put(key, byteArrayOf(1, 2, 3))
        cache.put(key, byteArrayOf(1, 2, 3), cache.capturePublicationToken(), bodyToken = null)
        cache.put(key, byteArrayOf(1, 2, 3), cache.capturePublicationToken(), bodyToken = wrongToken)
        cache.put(key, byteArrayOf(1, 2, 3), cache.capturePublicationToken(), bodyToken = retiredToken)

        assertFalse(cache.contains(key))
        assertTrue(checkNotNull(dir.listFiles()).isEmpty())

        val validToken = checkNotNull(AttachmentBodyFence.capture(account))
        cache.put(key, byteArrayOf(7, 8, 9), cache.capturePublicationToken(), bodyToken = validToken)
        assertTrue(cache.get(key)!!.contentEquals(byteArrayOf(7, 8, 9)))
    }

    /** Enumeration retries deleting orphaned companion files when the primary .enc file was already unlinked. */
    @Test
    fun checkedEnumerationRetriesOrphanedCompanionFileAfterPartialDelete() {
        var blockTagDelete = true
        val cache =
            DiskByteCache(
                cacheDir = dir,
                maxBytes = 4096,
                keyProvider = keyProvider,
                deleteFile = { file -> if (blockTagDelete && file.name.endsWith(".tag")) false else file.delete() },
            )
        cache.put("tagged", byteArrayOf(1, 2, 3), cache.capturePublicationToken(), ciphertextTag = "a".repeat(64))
        val enc = checkNotNull(dir.listFiles()).single { it.name.endsWith(".enc") }
        val legacyTag = File(dir, enc.name.removeSuffix(".enc") + ".tag").apply { writeText("legacy-tag") }

        assertFalse(cache.checkedForEachStoredEntry { _, _ -> false })
        assertFalse(cache.checkedRemove("tagged"))
        assertFalse(enc.exists())
        assertTrue(legacyTag.exists())
        assertEquals(1, cache.size())

        assertFalse(cache.checkedForEachStoredEntry { _, _ -> true })
        blockTagDelete = false
        assertTrue(cache.checkedForEachStoredEntry { _, _ -> true })
        assertFalse(legacyTag.exists())
        assertEquals(0, cache.size())
    }

    /** Enumeration deletes orphan temp files while preserving active current-token writers. */
    @Test
    fun checkedEnumerationSweepsOrphanTmpWhileKeepingActiveWriter() {
        val account =
            java.util.UUID
                .randomUUID()
                .toString()
        val key = "$account|group|message|0"
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val cache =
            DiskByteCache(
                cacheDir = dir,
                maxBytes = 4096,
                keyProvider = keyProvider,
                bodyFenceAccount = ::attachmentCacheAccount,
                afterTempFileCreated = {
                    entered.countDown()
                    release.await(5, java.util.concurrent.TimeUnit.SECONDS)
                },
            )
        val orphan = File(dir, "orphan-enc-1.tmp").apply { writeText("orphan") }
        val token = checkNotNull(AttachmentBodyFence.capture(account))
        val writer =
            Thread {
                cache.put(key, byteArrayOf(1, 2, 3), cache.capturePublicationToken(), bodyToken = token)
            }
        writer.start()
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertTrue(cache.checkedForEachStoredEntry { _, _ -> true })
        assertFalse(orphan.exists())
        assertTrue(checkNotNull(dir.listFiles()).any { it.name.endsWith(".tmp") })
        release.countDown()
        writer.join(5_000)
        assertTrue(cache.get(key)!!.contentEquals(byteArrayOf(1, 2, 3)))
    }

    /** Enumeration deletes temp files of retired writers and fails closed when their unlink is blocked. */
    @Test
    fun checkedEnumerationSweepsRetiredWriterTmpAndFailsClosedOnBlockedUnlink() {
        val account =
            java.util.UUID
                .randomUUID()
                .toString()
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        var blockTmpDelete = true
        val cache =
            DiskByteCache(
                cacheDir = dir,
                maxBytes = 4096,
                keyProvider = keyProvider,
                bodyFenceAccount = ::attachmentCacheAccount,
                deleteFile = { file -> if (blockTmpDelete && file.name.endsWith(".tmp")) false else file.delete() },
                afterTempFileCreated = {
                    entered.countDown()
                    release.await(5, java.util.concurrent.TimeUnit.SECONDS)
                },
            )
        val retiredToken = checkNotNull(AttachmentBodyFence.capture(account))
        val writer =
            Thread {
                cache.put(
                    "$account|group|retired|0",
                    byteArrayOf(4, 5, 6),
                    cache.capturePublicationToken(),
                    bodyToken = retiredToken,
                )
            }
        writer.start()
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        AttachmentBodyFence.advance(account)
        assertFalse(cache.checkedForEachStoredEntry { _, _ -> true })
        blockTmpDelete = false
        assertTrue(cache.checkedForEachStoredEntry { _, _ -> true })
        assertTrue(checkNotNull(dir.listFiles()).none { it.name.endsWith(".tmp") })
        release.countDown()
        writer.join(5_000)
        assertFalse(cache.contains("$account|group|retired|0"))
    }

    /** Rechecking primary existence under publicationLock prevents evicting a concurrent put. */
    @Test
    fun checkedRemoveIfPrimaryMissingDoesNotEvictLivePrimaryEntry() {
        val cache = DiskByteCache(dir, 4096, keyProvider)
        cache.put("live", byteArrayOf(7, 8, 9))
        val hashed = checkNotNull(dir.listFiles()).single { it.name.endsWith(".enc") }.name
        assertTrue(cache.checkedRemoveStoredEntry(hashed, onlyIfPrimaryMissing = true))
        assertTrue(cache.contains("live"))
        assertTrue(File(dir, hashed).exists())
    }

    /** A writer paused before preparePutContext never creates a `.tmp` file once its body token retires. */
    @Test
    fun retiredBodyTokenBeforePreparePutContextNeverStagesTempFile() {
        val account =
            java.util.UUID
                .randomUUID()
                .toString()
        val paused = java.util.concurrent.CountDownLatch(1)
        val resume = java.util.concurrent.CountDownLatch(1)
        var tempCreated = false
        val cache =
            DiskByteCache(
                cacheDir = dir,
                maxBytes = 4096,
                keyProvider = keyProvider,
                bodyFenceAccount = ::attachmentCacheAccount,
                afterPutEpochCaptured = {
                    paused.countDown()
                    resume.await(5, java.util.concurrent.TimeUnit.SECONDS)
                },
                afterTempFileCreated = { tempCreated = true },
            )
        val key = "$account|group|paused-before-tmp|0"
        val retiredToken = checkNotNull(AttachmentBodyFence.capture(account))
        val writer =
            Thread {
                cache.put(key, byteArrayOf(9, 8, 7), cache.capturePublicationToken(), bodyToken = retiredToken)
            }
        writer.start()
        assertTrue(paused.await(5, java.util.concurrent.TimeUnit.SECONDS))
        AttachmentBodyFence.advance(account)
        assertTrue(cache.checkedForEachStoredEntry { _, _ -> true })
        resume.countDown()
        writer.join(5_000)
        assertFalse(tempCreated)
        assertFalse(cache.contains(key))
        assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".tmp") })
    }
}
