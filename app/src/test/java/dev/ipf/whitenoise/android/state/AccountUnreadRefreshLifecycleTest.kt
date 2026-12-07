package dev.ipf.whitenoise.android.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountUnreadRefreshLifecycleTest {
    @Test
    fun previousPositive_partialSummary_successfulZeroFoldConvergesWithoutFalseZeroState() {
        val previous = confirmed(unreadCount = 5uL)

        val partial =
            accountUnreadValueAfterRefresh(
                rawCount = null,
                previous = previous,
                exactUnreadCount = null,
                exactHasManualUnread = null,
            )

        assertEquals("retained evidence must not be destroyed", 5uL, partial.unreadCount)
        assertEquals(AccountUnreadFreshness.UNKNOWN, partial.freshness)
        assertEquals("unknown is not a confirmed zero or positive badge", 0uL, partial.confirmedUnreadCount())
        assertFalse(partial.showsUnreadDot())

        val reconciled =
            accountUnreadValueAfterRefresh(
                rawCount = null,
                previous = partial,
                exactUnreadCount = 0uL,
                exactHasManualUnread = false,
            )

        assertEquals(0uL, reconciled.unreadCount)
        assertEquals(AccountUnreadFreshness.CONFIRMED, reconciled.freshness)
        assertEquals(0uL, reconciled.confirmedUnreadCount())
        assertFalse(reconciled.showsUnreadDot())
    }

    @Test
    fun failedThenSuccessfulRefreshDeterministicallyReplacesUnknownValue() {
        val failed =
            accountUnreadValueAfterRefresh(
                rawCount = null,
                previous = confirmed(unreadCount = 2uL),
                exactUnreadCount = null,
                exactHasManualUnread = null,
            )
        val recovered =
            accountUnreadValueAfterRefresh(
                rawCount = 7uL,
                previous = failed,
                exactUnreadCount = null,
                exactHasManualUnread = null,
            )

        assertEquals(AccountUnreadFreshness.UNKNOWN, failed.freshness)
        assertEquals(7uL, recovered.confirmedUnreadCount())
        assertTrue(recovered.showsUnreadDot())
    }

    @Test
    fun genuineUnreadSummaryRemainsConfirmedWhenAnotherAccountIsOmitted() {
        val values =
            rawAccountUnreadValues(
                accounts = listOf(account("active", "aa"), account("background", "bb")),
                rawCountsByAccountId = mapOf("aa" to 3uL),
                previous =
                    mapOf(
                        "active" to confirmed(2uL),
                        "background" to confirmed(4uL),
                    ),
            )

        assertEquals(3uL, values.getValue("active").confirmedUnreadCount())
        assertTrue(values.getValue("active").showsUnreadDot())
        assertEquals(AccountUnreadFreshness.UNKNOWN, values.getValue("background").freshness)
        assertEquals(4uL, values.getValue("background").unreadCount)
        assertEquals(0uL, values.getValue("background").confirmedUnreadCount())
    }

    @Test
    fun coldStateDoesNotResurrectAnUnreadBadgeBeforeSuccessfulLocalEvidence() {
        val cold =
            accountUnreadValueAfterRefresh(
                rawCount = null,
                previous = null,
                exactUnreadCount = null,
                exactHasManualUnread = null,
            )
        val localRows =
            accountUnreadValueAfterRefresh(
                rawCount = null,
                previous = cold,
                exactUnreadCount = 0uL,
                exactHasManualUnread = false,
            )

        assertEquals(AccountUnreadFreshness.UNKNOWN, cold.freshness)
        assertFalse(cold.showsUnreadDot())
        assertEquals(AccountUnreadFreshness.CONFIRMED, localRows.freshness)
        assertFalse(localRows.showsUnreadDot())
    }

    private fun confirmed(unreadCount: ULong) =
        AccountUnreadValue(
            unreadCount = unreadCount,
            freshness = AccountUnreadFreshness.CONFIRMED,
            hasManualUnread = false,
        )

    /** A running, locally signing account with the given label and id. */
    private fun account(
        label: String,
        accountIdHex: String,
    ) = dev.ipf.marmotkit.AccountSummaryFfi(
        label = label,
        accountIdHex = accountIdHex,
        localSigning = true,
        externalSigning = false,
        signedOut = false,
        running = true,
        unlinked = false,
    )
}
