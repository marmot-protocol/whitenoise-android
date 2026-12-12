package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.state.DisappearingMessageSweep.FOREGROUND_EXPIRED_RETRY_DELAY_MS
import dev.ipf.whitenoise.android.state.DisappearingMessageSweep.FOREGROUND_SWEEP_MAX_DELAY_MS
import dev.ipf.whitenoise.android.state.DisappearingMessageSweep.LocalExpiryRow
import dev.ipf.whitenoise.android.state.DisappearingMessageSweep.hasLocalExpiry
import dev.ipf.whitenoise.android.state.DisappearingMessageSweep.isLocallyExpired
import dev.ipf.whitenoise.android.state.DisappearingMessageSweep.nextForegroundSweepDelayMillis
import dev.ipf.whitenoise.android.state.DisappearingMessageSweep.shouldRunForegroundSweepAfterWake
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure Android decisions around the #745 disappearing-message sweep. */
class DisappearingMessageSweepTest {
    @Test
    fun projectedRowWithoutPinnedRetentionNeverExpires() {
        val row = LocalExpiryRow(timelineAtSeconds = 1uL)
        assertFalse(hasLocalExpiry(row))
        assertFalse(isLocallyExpired(Long.MAX_VALUE, row))
    }

    @Test
    fun readAnchorCannotRetroactivelyCreateAPrePolicyDeadline() {
        val row = LocalExpiryRow(timelineAtSeconds = 1uL, readAnchoredAtSeconds = 10uL)
        assertFalse(hasLocalExpiry(row))
        assertFalse(isLocallyExpired(Long.MAX_VALUE, row))
    }

    @Test
    fun optimisticSendSnapshotOwnsItsFallbackDeadline() {
        val row = retainedRow(940uL)
        assertFalse(isLocallyExpired(999_999L, row))
        assertTrue(isLocallyExpired(1_000_000L, row))
    }

    @Test
    fun foregroundLocalExpiryMatchesPublishFilterBoundary() {
        assertFalse(isLocallyExpired(nowMillis = 999_999L, row = retainedRow(940uL)))
        assertTrue(isLocallyExpired(nowMillis = 1_000_000L, row = retainedRow(940uL)))
    }

    @Test
    fun foregroundSweepDelayIgnoresUnpinnedAndEmptyWindows() {
        assertEquals(FOREGROUND_SWEEP_MAX_DELAY_MS, sweepDelay(1_000_000L, LocalExpiryRow(940uL)))
        assertEquals(FOREGROUND_SWEEP_MAX_DELAY_MS, sweepDelay(1_000_000L))
    }

    @Test
    fun foregroundSweepDelayTargetsEarliestLoadedExpiry() {
        assertEquals(750L, sweepDelay(999_250L, retainedRow(980uL), retainedRow(940uL)))
    }

    @Test
    fun foregroundSweepTimeoutTargetsLoadedExpiryBoundary() {
        assertEquals(1L, sweepDelay(999_999L, retainedRow(940uL)))
        assertTrue(shouldSweep(wakeSignal = false, nowMillis = 1_000_000L, lastSweep = 999_000L, retainedRow(940uL)))
        assertTrue(isLocallyExpired(nowMillis = 1_000_000L, row = retainedRow(940uL)))
    }

    @Test
    fun foregroundSweepDelayCapsFarFutureExpiry() {
        assertEquals(FOREGROUND_SWEEP_MAX_DELAY_MS, sweepDelay(1_000_000L, retainedRow(10_000uL)))
    }

    @Test
    fun foregroundSweepDelayRetriesOnlyNearBoundaryExpiredRows() {
        assertEquals(FOREGROUND_EXPIRED_RETRY_DELAY_MS, sweepDelay(1_000_000L, retainedRow(940uL)))
        assertEquals(FOREGROUND_SWEEP_MAX_DELAY_MS, sweepDelay(1_001_000L, retainedRow(940uL)))
    }

    @Test
    fun foregroundRescheduleSignalSweepsNewlyExpiredLoadedRow() {
        assertTrue(shouldSweep(wakeSignal = true, nowMillis = 1_000_000L, lastSweep = 998_999L, retainedRow(940uL)))
    }

    @Test
    fun foregroundRescheduleSignalOnlyReschedulesWhenNoLoadedRowExpired() {
        assertFalse(shouldSweep(wakeSignal = true, nowMillis = 1_000_000L, lastSweep = 998_999L, retainedRow(941uL)))
        assertFalse(shouldSweep(wakeSignal = true, nowMillis = 1_000_000L, lastSweep = 998_999L))
    }

    @Test
    fun foregroundRescheduleSignalRespectsNearBoundaryRetryGuard() {
        assertFalse(shouldSweep(wakeSignal = true, nowMillis = 1_000_000L, lastSweep = 999_001L, retainedRow(940uL)))
        assertTrue(shouldSweep(wakeSignal = true, nowMillis = 1_000_000L, lastSweep = 999_000L, retainedRow(940uL)))
    }

    @Test
    fun foregroundSweepDelayIgnoresExpiryThatCannotFitInMillis() {
        assertEquals(FOREGROUND_SWEEP_MAX_DELAY_MS, sweepDelay(1_000_000L, retainedRow(940uL, ULong.MAX_VALUE)))
    }

    @Test
    fun unreadReceivedRowsDeferSendTimeLocalExpiry() {
        val row = LocalExpiryRow(timelineAtSeconds = 940uL, retentionAtSendSeconds = 60uL, deferSendTimeExpiry = true)
        assertFalse(isLocallyExpired(nowMillis = 10_000_000L, row = row))
    }

    @Test
    fun readAnchoredExpiryUsesDisplayAnchorPlusRetention() {
        val row = LocalExpiryRow(100uL, retentionAtSendSeconds = 60uL, readAnchoredAtSeconds = 1_000uL)
        assertFalse(isLocallyExpired(nowMillis = 1_059_000L, row = row))
        assertTrue(isLocallyExpired(nowMillis = 1_060_000L, row = row))
    }

    @Test
    fun readAnchorOutranksEngineSendTimeExpiry() {
        val row =
            LocalExpiryRow(
                timelineAtSeconds = 100uL,
                readAnchoredAtSeconds = 1_000uL,
                expiresAtLocalSeconds = 160uL,
                retentionAtSendSeconds = 60uL,
            )
        assertFalse(isLocallyExpired(nowMillis = 1_000_000L, row = row))
        assertTrue(isLocallyExpired(nowMillis = 1_060_000L, row = row))
    }

    @Test
    fun unreadDeferralOutranksEngineSendTimeExpiry() {
        val row =
            LocalExpiryRow(
                timelineAtSeconds = 100uL,
                expiresAtLocalSeconds = 160uL,
                retentionAtSendSeconds = 60uL,
                deferSendTimeExpiry = true,
            )
        assertFalse(isLocallyExpired(nowMillis = 10_000_000L, row = row))
    }

    @Test
    fun engineExpiryUsesThePinnedSourceEpochDeadline() {
        val row = LocalExpiryRow(timelineAtSeconds = 100uL, expiresAtLocalSeconds = 160uL)
        assertTrue(isLocallyExpired(nowMillis = 160_000L, row = row))
        assertFalse(isLocallyExpired(nowMillis = 159_000L, row = row))
    }

    @Test
    fun mediaCacheKeyGroupPredicateMatchesOnlyItsGroupSlice() {
        val key = mediaCacheKey("account-a", "group-a", "message-a", 0)
        assertTrue(mediaCacheKeyInGroup(key, "account-a", "group-a"))
        assertFalse(mediaCacheKeyInGroup(key, "account-a", "group-b"))
        assertFalse(mediaCacheKeyInGroup(key, "account-b", "group-a"))
    }

    @Test
    fun mediaCacheKeyGroupPredicateRequiresTheFullGroupId() {
        val longerGroupKey = mediaCacheKey("account-a", "group-ab", "message-a", 0)
        assertFalse(mediaCacheKeyInGroup(longerGroupKey, "account-a", "group-a"))
        assertTrue(mediaCacheKeyInGroup(longerGroupKey, "account-a", "group-ab"))
    }

    @Test
    fun mediaCacheKeyGroupPredicateToleratesHexCasingDrift() {
        val key = mediaCacheKey("account-a", "0ABCDEF0", "message-a", 0)
        assertTrue(mediaCacheKeyInGroup(key, "account-a", "0abcdef0"))
        assertTrue(mediaCacheKeyInGroup(mediaCacheKey("account-a", "0abcdef0", "m", 0), "account-a", "0ABCDEF0"))
    }

    @Test
    fun staleGroupSliceKeysDropOnlyUnloadedRowsOfThatGroup() {
        val loadedKey = mediaCacheKey("account-a", "group-a", "message-loaded", 0)
        val trimmedKey = mediaCacheKey("account-a", "group-a", "message-trimmed", 1)
        val otherGroupKey = mediaCacheKey("account-a", "group-b", "message-other", 0)
        val otherAccountKey = mediaCacheKey("account-b", "group-a", "message-other", 0)
        val stale =
            staleGroupMediaCacheKeys(
                listOf(loadedKey, trimmedKey, otherGroupKey, otherAccountKey),
                "account-a",
                "group-a",
                setOf("message-loaded"),
            )
        assertEquals(listOf(trimmedKey), stale)
    }

    @Test
    fun staleGroupSliceKeysMatchLoadedRowsCaseInsensitively() {
        val key = mediaCacheKey("account-a", "group-a", "0MESSAGE0", 0)
        assertTrue(staleGroupMediaCacheKeys(listOf(key), "account-a", "group-a", setOf("0message0")).isEmpty())
    }

    private fun sweepDelay(
        nowMillis: Long,
        vararg rows: LocalExpiryRow,
    ): Long = nextForegroundSweepDelayMillis(nowMillis = nowMillis, rows = rows.toList())

    private fun shouldSweep(
        wakeSignal: Boolean,
        nowMillis: Long,
        lastSweep: Long,
        vararg rows: LocalExpiryRow,
    ): Boolean = shouldRunForegroundSweepAfterWake(wakeSignal, nowMillis, lastSweep, rows.toList())

    private fun retainedRow(
        timelineAtSeconds: ULong,
        retentionAtSendSeconds: ULong = 60uL,
    ) = LocalExpiryRow(timelineAtSeconds = timelineAtSeconds, retentionAtSendSeconds = retentionAtSendSeconds)
}
