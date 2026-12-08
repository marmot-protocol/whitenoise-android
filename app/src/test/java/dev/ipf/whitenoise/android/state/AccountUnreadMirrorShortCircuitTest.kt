package dev.ipf.whitenoise.android.state

import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountAttentionEntryFfi
import dev.ipf.marmotkit.AccountAttentionSnapshotFfi
import dev.ipf.marmotkit.AccountAttentionStateFfi
import dev.ipf.marmotkit.AccountAttentionTotalFfi
import dev.ipf.marmotkit.AccountAttentionUnavailableFfi
import dev.ipf.marmotkit.AccountSummaryFfi
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A Ready native attention total answers the per-account unread refresh by itself. The app state has no runtime, so
 * any chat-list or roster scan would fail and publish nothing; the mirrored total proves none ran.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AccountUnreadMirrorShortCircuitTest {
    /** The refresh publishes the mirrored badge total without reaching the legacy scan. */
    @Test
    fun readyMirrorTotalAnswersTheRefreshWithoutAScan() =
        runBlocking {
            val state = appState()
            val ready = AccountAttentionStateFfi.Ready(total(unread = 3uL, extra = 2uL))
            state.runtimeMirrors.attention.install(snapshot(ready))

            state.refreshAccountUnreadCount(ACCOUNT)

            assertEquals(5uL, state.confirmedUnreadCountForAccount(ACCOUNT))
        }

    /** Without a Ready total the legacy scan is still attempted, and its failure publishes nothing. */
    @Test
    fun unavailableAccountFallsBackToTheScan() =
        runBlocking {
            val state = appState()
            state.runtimeMirrors.attention.install(
                snapshot(AccountAttentionStateFfi.Unavailable(AccountAttentionUnavailableFfi.RESETTING)),
            )
            assertNull(state.readyMirrorUnreadValue(ACCOUNT_ID))

            state.refreshAccountUnreadCount(ACCOUNT)

            assertEquals(0uL, state.confirmedUnreadCountForAccount(ACCOUNT))
        }

    private fun total(
        unread: ULong,
        extra: ULong,
    ) = AccountAttentionTotalFfi(unread, 0uL, unread, extra)

    private fun snapshot(state: AccountAttentionStateFfi): AccountAttentionSnapshotFfi {
        val entry = AccountAttentionEntryFfi(ACCOUNT_ID, state)
        return AccountAttentionSnapshotFfi("generation", 1uL, listOf(entry))
    }

    private fun appState(): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = ApplicationProvider.getApplicationContext(),
            draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
            accountIdHexResolver = { ACCOUNT_ID },
            accounts = listOf(AccountSummaryFfi(ACCOUNT, ACCOUNT_ID, true, false, false, true, false)),
            activeAccountRef = ACCOUNT,
        )

    private companion object {
        const val ACCOUNT = "personal"
        val ACCOUNT_ID = "ab".repeat(32)
    }
}
