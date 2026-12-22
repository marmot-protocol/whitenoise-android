package dev.ipf.whitenoise.android.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Exercises the common account publication boundary without a native runtime. */
class AttachmentBodyFenceTest {
    /** A failed cleanup releases admission while permanently rejecting its earlier producers. */
    @Test
    fun failedReconciliationReleasesAdmissionWithoutRevivingOldTokens() {
        val account = UUID.randomUUID().toString()
        val before = checkNotNull(AttachmentBodyFence.capture(account))
        val other = checkNotNull(AttachmentBodyFence.capture("$account-other"))
        val changesBefore = AttachmentBodyFence.reconciliationChanges.value
        assertTrue(AttachmentBodyFence.beginReconciliation(account))
        try {
            assertNull(AttachmentBodyFence.capture(account))
            assertFalse(AttachmentBodyFence.beginReconciliation(account))
            assertFalse(AttachmentBodyFence.publish(before) { error("retired producer published") })
            assertTrue(AttachmentBodyFence.isCurrent(other))
        } finally {
            AttachmentBodyFence.endReconciliation(account)
        }
        assertTrue(AttachmentBodyFence.reconciliationChanges.value > changesBefore)
        assertNotNull(AttachmentBodyFence.capture(account))
        assertFalse(AttachmentBodyFence.isCurrent(before))
    }

    /** Removal cannot advance between the final check and publication, even when its thread is ready. */
    @Test
    fun advanceSerializesWithPublication() {
        val account = UUID.randomUUID().toString()
        val token = checkNotNull(AttachmentBodyFence.capture(account))
        val publishing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val advancing = CountDownLatch(1)
        val advanced = CountDownLatch(1)
        val publisher =
            CompletableFuture.supplyAsync {
                AttachmentBodyFence.publish(token) {
                    publishing.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
            }
        check(publishing.await(5, TimeUnit.SECONDS))
        val removal =
            CompletableFuture.runAsync {
                advancing.countDown()
                AttachmentBodyFence.advance(account)
                advanced.countDown()
            }
        try {
            check(advancing.await(5, TimeUnit.SECONDS))
            assertFalse(advanced.await(100, TimeUnit.MILLISECONDS))
        } finally {
            release.countDown()
            assertTrue(publisher.get(5, TimeUnit.SECONDS))
            removal.get(5, TimeUnit.SECONDS)
        }
        assertFalse(AttachmentBodyFence.isCurrent(token))
        assertFalse(AttachmentBodyFence.publish(token) { error("late producer published") })
    }

    /** Key decoding strips only known tuple suffixes and preserves account labels containing pipes. */
    @Test
    fun accountExtractionPreservesAccountDelimiters() {
        assertEquals("account|label", attachmentCacheAccount("account|label|group|message|12"))
        assertEquals("account", attachmentCacheAccount("account|group|message|0"))
    }
}
