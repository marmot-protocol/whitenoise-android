package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InFlightMediaUploadsTest {
    /** Cancelling every conversation cancels each tracked job and stops tracking it. */
    @Test
    fun cancelWhereCancelsTrackedJobsAndClearsRegistry() {
        val registry = InFlightMediaUploads()
        val first = Job()
        val second = Job()

        registry.track("acct-a\u0000group-1", "msg:first", first)
        registry.track("acct-a\u0000group-1", "msg:second", second)

        assertEquals(2, registry.cancelWhere { true })
        assertTrue(first.isCancelled)
        assertTrue(second.isCancelled)
        assertEquals(0, registry.cancelWhere { true })
    }

    /** A job shared by several uploads is cancelled once. */
    @Test
    fun cancelWhereCancelsEachCoroutineOnlyOnceWhenSeveralUploadsShareAJob() {
        val registry = InFlightMediaUploads()
        val batchJob = Job()

        registry.track("acct-a\u0000group-1", "msg:first", batchJob)
        registry.track("acct-a\u0000group-1", "msg:second", batchJob)

        assertEquals(1, registry.cancelWhere { true })
        assertTrue(batchJob.isCancelled)
    }

    /** A finished job does not untrack the newer job that replaced it under the same key. */
    @Test
    fun completedStaleJobDoesNotRemoveReplacementForSameUploadKey() {
        val registry = InFlightMediaUploads()
        val stale = Job()
        val replacement = Job()

        registry.track("acct-a\u0000group-1", "msg:slot", stale)
        registry.track("acct-a\u0000group-1", "msg:slot", replacement)
        stale.complete()

        assertEquals(1, registry.cancelWhere { true })
        assertFalse(stale.isCancelled)
        assertTrue(replacement.isCancelled)
    }

    /** Only the selected conversations are cancelled; the others stay tracked. */
    @Test
    fun cancelWhereEndsOnlyTheSelectedConversationsAndKeepsTrackingTheRest() {
        val registry = InFlightMediaUploads()
        val ended = Job()
        val kept = Job()

        registry.track("acct-a\u0000group-1", "msg:ended", ended)
        registry.track("acct-a\u0000group-2", "msg:kept", kept)

        assertEquals(1, registry.cancelWhere { it == "acct-a\u0000group-1" })
        assertTrue(ended.isCancelled)
        assertFalse(kept.isCancelled)
        assertFalse(registry.hasUploads("acct-a\u0000group-1"))
        assertTrue(registry.tracks("acct-a\u0000group-2", "msg:kept"))
    }
}
