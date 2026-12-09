package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.TimelineThreadRefFfi
import dev.ipf.whitenoise.android.core.ChatListMessageSearch
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #797: a message that visibly expired stops answering searches before the engine prunes it. */
class SearchRetentionExpiryTest {
    /** A row past its engine-projected deadline is out, and the same row before it is still in. */
    @Test
    fun anExpiredRowLeavesSearchAtItsDeadline() {
        val record = record(timelineAtSeconds = 1_000uL, expiresAtSeconds = 2_000uL)
        assertFalse(isRetentionExpiredForSearch(record, nowMillis = 1_999_000L))
        assertTrue(isRetentionExpiredForSearch(record, nowMillis = 2_000_000L))
        assertTrue(isRetentionExpiredForSearch(record, nowMillis = 9_000_000L))
    }

    /** Without an engine deadline the send time plus the retention duration decides. */
    @Test
    fun sendTimePlusRetentionDecidesWhenNoDeadlineIsProjected() {
        val record = record(timelineAtSeconds = 1_000uL, retentionSeconds = 60uL)
        assertFalse(isRetentionExpiredForSearch(record, nowMillis = 1_059_000L))
        assertTrue(isRetentionExpiredForSearch(record, nowMillis = 1_060_000L))
    }

    /** Retention off must never read as expired, however the engine spells it. */
    @Test
    fun rowsWithoutRetentionNeverLeaveSearch() {
        val noRetention = record(timelineAtSeconds = 1_000uL)
        val zeroed = record(timelineAtSeconds = 1_000uL, expiresAtSeconds = 0uL, retentionSeconds = 0uL)
        assertFalse(isRetentionExpiredForSearch(noRetention, nowMillis = Long.MAX_VALUE / 2))
        assertFalse("zero is retention off, not the epoch", isRetentionExpiredForSearch(zeroed, nowMillis = 9_000_000L))
    }

    /** A kind-1111 row MDK placed under a parent is searchable like chat; the same row without `thread` is not. */
    @Test
    fun aProjectedThreadMessageIsSearchableOnlyWithItsThread() {
        val app = timelineAppMessage("t1").copy(kind = 1111uL, plaintext = "marmot thread reply")
        val projected = requireNotNull(projectedTimelineMessage(app).projected)
        val placed = projected.copy(thread = TimelineThreadRefFfi(rootMessageIdHex = "root", parentMessageIdHex = "p"))
        assertTrue(ChatListMessageSearch.isEligibleMatch(searchableTimelineRecord(placed), "marmot"))
        assertFalse(ChatListMessageSearch.isEligibleMatch(searchableTimelineRecord(projected), "marmot"))
    }

    private fun record(
        timelineAtSeconds: ULong,
        expiresAtSeconds: ULong? = null,
        retentionSeconds: ULong? = null,
    ) = timelineRecord(messageId = "message", timelineAt = timelineAtSeconds).copy(
        retentionSeconds = retentionSeconds,
        retentionExpiresAt = expiresAtSeconds,
    )
}
