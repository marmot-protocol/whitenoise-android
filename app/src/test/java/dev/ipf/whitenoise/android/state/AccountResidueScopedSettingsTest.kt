package dev.ipf.whitenoise.android.state

import android.app.Application
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Scoped settings leave with their account on Sign Out & Wipe and on account-list retention, and retention waits for
 * the shared commit lock without holding the account-list monitor that Main takes to publish a new list.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AccountResidueScopedSettingsTest {
    private val context: Application = RuntimeEnvironment.getApplication()

    /** Wipe cleanup cancels work through WorkManager, which needs a test instance. */
    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
    }

    /** Sign Out & Wipe removes the departing account's scoped settings and keeps the other account's. */
    @Test
    fun wipeRemovesOnlyTheDepartingAccountsScopedSettings() =
        runBlocking {
            val state = appState()
            seed(state)

            state.clearWipedAccountResidue(LEAVING, wipedShareAccount = accountId(LEAVING), knownGroupIds = emptySet())

            assertNull(explicit(state, LEAVING))
            assertEquals(true, explicit(state, STAYING))
        }

    /**
     * Another host preference writer can hold the commit lock while it waits for Main. Retention that waited for that
     * lock inside the account-list monitor blocked Main's next account-list publication until the writer finished,
     * which it never could. Now the list advances at once, and the stale retention removes nothing when it resumes.
     */
    @Test
    fun retentionWaitingForTheCommitLockNeverBlocksTheAccountList() =
        runBlocking {
            val state = appState()
            seed(state)
            state.preferences
                .edit()
                .putString(MAIN_KEY, "1")
                .commit()
            val held = CountDownLatch(1)
            val release = CountDownLatch(1)
            val writer = thread { runBlocking { state.scopedSettings.edit { _, _ -> holdLock(held, release) } } }
            assertTrue(held.await(5, TimeUnit.SECONDS))

            val stale = state.accountListLifetime.advance()
            state.scheduleAccountResidueReconciliation(listOf(account(STAYING)), stale)
            withTimeout(5_000) { while (state.preferences.contains(MAIN_KEY)) delay(10) }
            delay(200)
            val publisher = thread { state.accountListLifetime.advance() }
            publisher.join(2_000)
            val published = !publisher.isAlive
            release.countDown()
            writer.join(5_000)
            state.scopedSettings.edit { _, _ -> null }.getOrThrow()

            assertTrue("account list publication waited for the commit lock", published)
            assertEquals(true, explicit(state, LEAVING))

            val current = state.accountListLifetime.advance()
            state.scheduleAccountResidueReconciliation(listOf(account(STAYING)), current)
            withTimeout(5_000) { while (explicit(state, LEAVING) != null) delay(10) }
            assertEquals(true, explicit(state, STAYING))
        }

    /** Holds the commit lock from inside an edit until [release], committing nothing. */
    private fun holdLock(
        held: CountDownLatch,
        release: CountDownLatch,
    ): ScopedSettingsEdit? {
        held.countDown()
        release.await(10, TimeUnit.SECONDS)
        return null
    }

    /** Gives each account an account-level value. */
    private suspend fun seed(state: WhiteNoiseAppState) {
        listOf(LEAVING, STAYING).forEach {
            state.scopedSettings.set(WIDE_GROUP_MESSAGES_SETTING, scope(it), true).getOrThrow()
        }
    }

    /** The account-level value stored for [label], or null. */
    private fun explicit(
        state: WhiteNoiseAppState,
        label: String,
    ): Boolean? = state.scopedSettings.explicit(WIDE_GROUP_MESSAGES_SETTING, scope(label))

    /** The account scope of [label]. */
    private fun scope(label: String) = SettingScope.Account(SettingOwner(label, accountId(label)))

    /** Two loaded accounts over the test preferences. */
    private fun appState() =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore.forContext(context),
            accountIdHexResolver = { null },
            accounts = listOf(account(LEAVING), account(STAYING)),
            activeAccountRef = LEAVING,
        )

    /** A loaded, running account named [label]. */
    private fun account(label: String) = StateRecords.accountSummary(label, accountId(label))

    /** A fixed account ID per test account. */
    private fun accountId(label: String) = if (label == LEAVING) "aa" else "bb"

    private companion object {
        const val LEAVING = "account-a"
        const val STAYING = "account-b"
        val MAIN_KEY = "${LongMessageCollapsePreferences.KEY_PREFIX}$LEAVING:${"ab".repeat(32)}"
    }
}
