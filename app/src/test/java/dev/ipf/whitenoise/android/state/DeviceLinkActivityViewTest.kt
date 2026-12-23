package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.DeviceLinkAttemptFfi
import dev.ipf.marmotkit.DeviceLinkAttemptStateFfi
import dev.ipf.marmotkit.DeviceLinkEndReasonFfi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The incoming-activity view presents all native states and avoids duplicating missed-request callouts. */
class DeviceLinkActivityViewTest {
    /** Unavailable or empty activity has no section, regardless of separate missed-request history. */
    @Test
    fun unavailableAndEmptyActivityHaveNoView() {
        val missed = listOf(DeviceLinkAttempt("missed", 5L, reviewed = false))
        assertNull(deviceLinkActivityView(null, emptyList()))
        assertNull(deviceLinkActivityView(emptyList(), emptyList()))
        assertNull(deviceLinkActivityView(null, missed))
        assertNull(deviceLinkActivityView(emptyList(), missed))
    }

    /** Every native activity state and end reason reaches the view without being discarded or rewritten. */
    @Test
    fun allNativeStatesRemainVisible() {
        val states =
            listOf(
                DeviceLinkAttemptStateFfi.Pending,
                DeviceLinkAttemptStateFfi.Linking,
                DeviceLinkAttemptStateFfi.Linked,
                DeviceLinkAttemptStateFfi.CannotLink,
            ) + DeviceLinkEndReasonFfi.entries.map { DeviceLinkAttemptStateFfi.Ended(it) }
        val rows = states.mapIndexed { index, state -> attempt(index.toString(), state = state) }
        val displayed = requireNotNull(deviceLinkActivityView(rows, emptyList())).rows
        assertEquals(rows.associateBy { it.attemptId }, displayed.associateBy { it.attemptId })
        assertEquals(states.size, displayed.size)
    }

    /** The most recent native timestamp leads, with opaque IDs making ties deterministic. */
    @Test
    fun rowsAreOrderedNewestFirstThenById() {
        val rows =
            listOf(
                attempt("oldest", 1uL),
                attempt("z-tie", 20uL),
                attempt("newest", 30uL),
                attempt("a-tie", 20uL),
            )
        val view = requireNotNull(deviceLinkActivityView(rows, emptyList()))
        assertEquals(listOf("newest", "a-tie", "z-tie", "oldest"), view.rows.map { it.attemptId })
        assertEquals(listOf("oldest", "z-tie", "newest", "a-tie"), rows.map { it.attemptId })
    }

    /** An opaque ID match suppresses a duplicate even when the native and durable timestamps differ. */
    @Test
    fun missedRequestsAreDeduplicatedById() {
        val duplicate = attempt("missed", state = DeviceLinkAttemptStateFfi.Ended(DeviceLinkEndReasonFfi.TIMED_OUT))
        val visible = attempt("visible")
        val missed =
            listOf(
                DeviceLinkAttempt("missed", 100L, reviewed = false),
                DeviceLinkAttempt("unrelated", 200L, reviewed = false),
            )
        val view = requireNotNull(deviceLinkActivityView(listOf(duplicate, visible), missed))
        assertEquals(listOf(visible), view.rows)
    }

    /** Equal timestamps never hide different requests, and a request without a callout remains visible. */
    @Test
    fun deduplicationDoesNotInferIdentityFromTimestampOrState() {
        val ended = attempt("ended", 5uL, DeviceLinkAttemptStateFfi.Ended(DeviceLinkEndReasonFfi.TIMED_OUT))
        val pending = attempt("pending", 5uL)
        val missed = listOf(DeviceLinkAttempt("different-id", 5L, reviewed = false))
        val view = requireNotNull(deviceLinkActivityView(listOf(pending, ended), missed))
        assertEquals(listOf(ended, pending), view.rows)
    }

    /** Activity consisting entirely of existing missed-request callouts omits the duplicate section. */
    @Test
    fun fullyDeduplicatedActivityHasNoView() {
        val rows = listOf(attempt("one"), attempt("two"))
        val missed = rows.map { DeviceLinkAttempt(it.attemptId, 99L, reviewed = false) }
        assertNull(deviceLinkActivityView(rows, missed))
    }

    /** Android does not silently cap the activity history supplied by the native runtime. */
    @Test
    fun allNativeRowsRemainVisibleWithoutAnArtificialCap() {
        val rows = (1..150).map { attempt("request-$it", it.toULong()) }
        val view = requireNotNull(deviceLinkActivityView(rows, emptyList()))
        assertEquals(rows.reversed(), view.rows)
    }

    private companion object {
        /** Creates a native activity row with only the fields relevant to the scenario varied. */
        fun attempt(
            id: String,
            receivedAt: ULong = 1uL,
            state: DeviceLinkAttemptStateFfi = DeviceLinkAttemptStateFfi.Pending,
        ) = DeviceLinkAttemptFfi(id, receivedAt, state)
    }
}
