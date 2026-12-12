package dev.ipf.whitenoise.android.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Ordering rules that keep a committed rename on screen without outranking newer engine state. */
class LocalGroupFieldAuthorityTest {
    @Test
    fun stalePreRenameSnapshotKeepsTheCommittedName() {
        val authority = LocalGroupFieldAuthority().apply { record(GROUP, "Old", "New") }
        assertEquals("New", authority.reconcile(GROUP, "Old"))
    }

    @Test
    fun agreeingSnapshotRetiresTheRecord() {
        val authority = LocalGroupFieldAuthority().apply { record(GROUP, "Old", "New") }
        assertEquals("New", authority.reconcile(GROUP, "New"))
        assertEquals("Old", authority.reconcile(GROUP, "Old"))
    }

    @Test
    fun newerAuthoritativeCommitWins() {
        val authority = LocalGroupFieldAuthority().apply { record(GROUP, "Old", "New") }
        assertEquals("Renamed elsewhere", authority.reconcile(GROUP, "Renamed elsewhere"))
        assertEquals("Old", authority.reconcile(GROUP, "Old"))
    }

    @Test
    fun rapidRenamesConvergeOnTheNewestName() {
        val authority =
            LocalGroupFieldAuthority().apply {
                record(GROUP, "One", "Two")
                record(GROUP, "Two", "Three")
            }
        assertEquals("Three", authority.reconcile(GROUP, "One"))
        assertEquals("Three", authority.reconcile(GROUP, "Two"))
    }

    @Test
    fun renamingBackToAnEarlierNameRetiresOnAgreement() {
        val authority =
            LocalGroupFieldAuthority().apply {
                record(GROUP, "A", "B")
                record(GROUP, "B", "A")
            }
        assertNull(authority.retainedFor(GROUP, "A"))
        assertEquals("A", authority.reconcile(GROUP, "B"))
        assertEquals("A", authority.reconcile(GROUP, "A"))
        assertEquals("B", authority.reconcile(GROUP, "B"))
    }

    @Test
    fun laterRemoteRenameWinsAfterACycleSettles() {
        val authority =
            LocalGroupFieldAuthority().apply {
                record(GROUP, "A", "B")
                record(GROUP, "B", "A")
            }
        assertEquals("A", authority.reconcile(GROUP, "A"))
        assertNull(authority.retainedFor(GROUP, "B"))
        assertEquals("B", authority.reconcile(GROUP, "B"))
    }

    @Test
    fun unchangedNameIsNotRecorded() {
        val authority = LocalGroupFieldAuthority().apply { record(GROUP, "Same", "Same") }
        assertNull(authority.retainedFor(GROUP, "Same"))
    }

    @Test
    fun groupIdsMatchRegardlessOfHexCase() {
        val authority = LocalGroupFieldAuthority().apply { record(GROUP.uppercase(), "Old", "New") }
        assertEquals("New", authority.reconcile(GROUP, "Old"))
    }

    @Test
    fun forgettingAGroupReleasesItsRetention() {
        val authority =
            LocalGroupFieldAuthority().apply {
                record(GROUP, "Old", "New")
                forget(GROUP)
            }
        assertEquals("Old", authority.reconcile(GROUP, "Old"))
    }

    @Test
    fun blankGroupIdIsIgnored() {
        val authority = LocalGroupFieldAuthority().apply { record(" ", "Old", "New") }
        assertEquals("Old", authority.reconcile(" ", "Old"))
    }

    @Test
    fun retainedForDoesNotRetireTheRecord() {
        val authority = LocalGroupFieldAuthority().apply { record(GROUP, "Old", "New") }
        assertEquals("New", authority.retainedFor(GROUP, "Old"))
        assertEquals("New", authority.retainedFor(GROUP, "Old"))
        assertNull(authority.retainedFor(GROUP, "New"))
    }

    @Test
    fun clearOutlivesAnAgreeingBlankRow() {
        val authority = LocalGroupFieldAuthority(holdClearAfterAgreement = true).apply { record(GROUP, "Old", "") }
        assertEquals("", authority.reconcile(GROUP, ""))
        assertEquals("", authority.reconcile(GROUP, "Old"))
        assertEquals("", authority.reconcileRecord(GROUP, "Old"))
        assertEquals("Remote", authority.reconcile(GROUP, "Remote"))
        assertEquals("Old", authority.reconcile(GROUP, "Old"))
    }

    @Test
    fun clearRetiresOnceBothStreamsAgree() {
        val authority = LocalGroupFieldAuthority(holdClearAfterAgreement = true).apply { record(GROUP, "Old", "") }
        assertEquals("", authority.reconcileRecord(GROUP, ""))
        assertEquals("", authority.reconcile(GROUP, "Old"))
        assertEquals("", authority.reconcile(GROUP, ""))
        assertEquals("Old", authority.reconcileRecord(GROUP, "Old"))
        assertEquals("Old", authority.reconcile(GROUP, "Old"))
    }

    @Test
    fun agreeingBlankSnapshotRetiresAnUnheldClear() {
        val authority = LocalGroupFieldAuthority().apply { record(GROUP, "Old", "") }
        assertEquals("", authority.reconcile(GROUP, ""))
        assertEquals("Old", authority.reconcile(GROUP, "Old"))
    }

    private companion object {
        const val GROUP = "ab" + "cd"
    }
}
