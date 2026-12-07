package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentCategoryFfi
import org.junit.Assert.assertEquals
import org.junit.Test

/** Invariant gate for #3308: every supported attachment type enters receipt scheduling under its own policy row. */
class IncomingAttachmentSchedulingCoverageTest {
    /** Every MDK attachment category reaches exactly one policy row, and every row is reachable. */
    @Test
    fun everyCategoryReachesItsOwnPolicyRow() {
        val rows = AttachmentCategoryFfi.entries.mapNotNull { it.autoDownloadType() }

        assertEquals("a policy row has no category feeding it", MediaAutoDownloadType.entries.toSet(), rows.toSet())
        assertEquals("two categories share a policy row", rows.size, rows.toSet().size)
        assertEquals(1, AttachmentCategoryFfi.entries.count { it.autoDownloadType() == null })
    }
}
