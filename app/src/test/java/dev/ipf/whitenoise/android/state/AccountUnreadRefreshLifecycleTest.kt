package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.functionBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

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

    /**
     * The interim publication rechecks the captured account list after the summary read and carries its refresh
     * generation, so a refresh begun on another thread wins. The exact fold, including a failed roster read, logs no
     * throwable, failure text, account or group. Staging these needs a held summary read, a timed race or a failing
     * roster read. `NotificationMarkReadAccountUnreadReconciliationTest` owns the rest of the bulk refresh.
     */
    @Test
    fun interimPublicationIsFencedAndRosterFailuresLogNoDetail() {
        val body = accountUnreadRefreshSource().functionBody("refreshAccountUnreadCounts")
        val summary = body.indexOf("accountAttentionCounts()")
        val guard = body.indexOf("if (!refreshIsCurrent()) return", startIndex = summary)
        val interim = body.indexOf("val interimPublication", startIndex = summary)
        val interimWrite = body.substring(interim).substringBefore("if (!loadMemberRosters) return")

        assertTrue("the list must be rechecked after the summary read", summary >= 0 && guard in summary until interim)
        assertTrue("the interim write carries its generation", "generation = refreshGeneration" in interimWrite)
        val exact = accountUnreadRefreshSource().functionBody("refreshEffectiveAccountUnreadCount")
        assertFalse("exact failure logs must not serialize throwable text", "readableMessage()" in exact)
        assertFalse("exact failure logs must not include account labels", "ref.take" in exact)
        assertFalse("exact failure logs must not include group ids", "groupIdHex.take" in exact)
        assertFalse("throwables may contain account or message payload", "appStateDebug(error)" in exact)
        assertFalse("throwables may contain account or message payload", "appStateDebug(it)" in exact)
        assertTrue(
            "roster failures log a fixed line without the group or failure",
            "onFailure = { _, _ -> appStateDebug { \"account unread member refresh failed\" } }" in
                accountUnreadRefreshSource(),
        )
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

    private fun accountUnreadRefreshSource(): String =
        sequenceOf(
            File("src/main/java/dev/ipf/whitenoise/android/state/AppStateAccountUnread.kt"),
            File("app/src/main/java/dev/ipf/whitenoise/android/state/AppStateAccountUnread.kt"),
        ).firstOrNull(File::isFile)?.readText() ?: error("Missing AppStateAccountUnread.kt")

}
