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

    /** Only removals after a load began count for it, under any known message ID but only in its own slot. */
    @Test
    fun removalRecordNamesOnlyTheRemovedSlotSinceTheLoadBegan() {
        val account = UUID.randomUUID().toString()
        val owner = PlaybackAttachmentOwner(account, "group", "display", "source", 0)
        val before = AttachmentBodyFence.removalPosition(account)
        assertTrue(AttachmentBodyFence.beginReconciliation(account))
        AttachmentRemovals.record(account, "GROUP", setOf("SOURCE"), 0)
        val during = AttachmentBodyFence.removalPosition(account)
        AttachmentBodyFence.endReconciliation(account)

        assertTrue(AttachmentRemovals.containsSince(before, owner))
        assertTrue(AttachmentRemovals.containsSince(during, owner))
        assertFalse(AttachmentRemovals.containsSince(AttachmentBodyFence.removalPosition(account), owner))
        assertFalse(AttachmentRemovals.containsSince(before, owner.copy(attachmentIndex = 1)))
        assertFalse(AttachmentRemovals.containsSince(before, owner.copy(groupIdHex = "other")))
        assertFalse(AttachmentRemovals.containsSince(before, owner.copy(account = "$account-other")))
    }

    /** A record that had to forget removals treats every older load as removed, and later loads normally. */
    @Test
    fun forgottenRemovalsCountAsRemoved() {
        val removed = RemovedAttachments()
        val unrelated = PlaybackAttachmentOwner("account", "group", "message", "message", 0)
        repeat(RemovedAttachments.MAX_REMOVALS) { removed.record(1L, "group", setOf("other-$it"), 0) }
        assertFalse(removed.containsSince(0L, unrelated))
        removed.record(2L, "group", setOf("another"), 0)
        assertTrue(removed.containsSince(0L, unrelated))
        assertFalse(removed.containsSince(2L, unrelated))
    }

    /** Key decoding strips only known tuple suffixes and preserves account labels containing pipes. */
    @Test
    fun accountExtractionPreservesAccountDelimiters() {
        assertEquals("account|label", attachmentCacheAccount("account|label|group|message|12"))
        assertEquals("account", attachmentCacheAccount("account|group|message|0"))
    }
}
