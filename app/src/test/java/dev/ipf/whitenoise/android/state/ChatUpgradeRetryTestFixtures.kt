package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.state.InviteAcceptanceTestData.ACCOUNT
import dev.ipf.whitenoise.android.state.InviteAcceptanceTestData.OTHER_ACCOUNT
import org.junit.Assert.assertTrue
import org.robolectric.Shadows.shadowOf
import java.time.Duration
import java.util.concurrent.TimeUnit

/** Substitute each affected notification store while keeping the platform channel and other stores real. */
internal fun appWithChatUpgradeNotificationStores(
    stores: Map<String, SharedPreferences>,
    additionalAccounts: List<AccountSummaryFfi> = emptyList(),
): WhiteNoiseAppState {
    val context =
        object : ContextWrapper(ApplicationProvider.getApplicationContext<Context>()) {
            override fun getApplicationContext(): Context = this

            override fun getSharedPreferences(
                name: String,
                mode: Int,
            ): SharedPreferences = stores[name] ?: super.getSharedPreferences(name, mode)
        }
    return WhiteNoiseAppState(
        context = context,
        draftStore = DraftStore(InMemoryDraftPersistence()),
        accountIdHexResolver = { null },
        accounts =
            listOf(
                StateRecords.accountSummary(ACCOUNT, "aa"),
                StateRecords.accountSummary(OTHER_ACCOUNT, "bb"),
            ) + additionalAccounts,
        activeAccountRef = ACCOUNT,
    )
}

/** Advances queued Android work until the persisted choice is visible. */
internal fun awaitChatUpgradeMigration(
    description: String,
    complete: () -> Boolean,
) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    while (!complete()) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
        assertTrue(description, System.nanoTime() < deadline)
        Thread.sleep(10L)
    }
}
