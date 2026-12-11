package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateObserver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class ProfileAccountRevisionsTest {
    @Test
    fun normalizedUpdatesOnlyInvalidateTheirAccountAndEvictLeastRecentlyUpdated() {
        val revisions = ProfileAccountRevisions(maxEntries = 2)
        revisions.bump(" A ")
        revisions.bump("b")
        val beforeB = revisions.revision("b")
        revisions.bump("a")
        assertEquals(ProfileAccountRevision(0, 3), revisions.revision(" A "))
        assertEquals(beforeB, revisions.revision("b"))
        revisions.bump("c")
        assertEquals(ProfileAccountRevision(0, 0), revisions.revision("b"))
        assertEquals(ProfileAccountRevision(0, 3), revisions.revision("a"))
    }

    @Test
    fun resetInvalidatesAllAccountsAndRestartsTheSequence() {
        val revisions = ProfileAccountRevisions(maxEntries = 2)
        revisions.bump("a")
        val before = revisions.revision("a")
        revisions.reset()
        assertNotEquals(before, revisions.revision("a"))
        assertEquals(ProfileAccountRevision(1, 0), revisions.revision("a"))
        revisions.bump(" ")
        revisions.bump("a")
        assertEquals(ProfileAccountRevision(1, 1), revisions.revision("a"))
    }

    @Test
    fun snapshotObserverIsolatesUnrelatedAccountsAndSurvivesEviction() {
        val revisions = ProfileAccountRevisions(maxEntries = 1)
        val invalidations = AtomicInteger(0)
        val observer = SnapshotStateObserver { it() }
        observer.start()
        try {
            observer.observeReads(Unit, { invalidations.incrementAndGet() }) {
                revisions.revision("a")
            }
            revisions.bump("other")
            Snapshot.sendApplyNotifications()
            assertEquals("unrelated account bump must not invalidate observed account", 0, invalidations.get())

            revisions.bump("a")
            Snapshot.sendApplyNotifications()
            assertTrue("observed account bump must invalidate observer", invalidations.get() >= 1)

            val afterFirstBump = invalidations.get()
            observer.observeReads(Unit, { invalidations.incrementAndGet() }) {
                revisions.revision("a")
            }
            revisions.bump("evictor")
            Snapshot.sendApplyNotifications()
            assertTrue("evicting observed account must invalidate observer", invalidations.get() > afterFirstBump)
            assertEquals(ProfileAccountRevision(0, 0), revisions.revision("a"))

            val afterEviction = invalidations.get()
            revisions.bump("a")
            Snapshot.sendApplyNotifications()
            assertTrue(
                "re-bumping an evicted observed account must still invalidate it",
                invalidations.get() > afterEviction,
            )
        } finally {
            observer.stop()
        }
    }
}
