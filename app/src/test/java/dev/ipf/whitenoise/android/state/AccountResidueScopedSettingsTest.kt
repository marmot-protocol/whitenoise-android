package dev.ipf.whitenoise.android.state

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import androidx.work.testing.WorkManagerTestInitHelper
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.share.PrivateShareFiles
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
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

            assertTrue(state.finishWipe())

            assertNull(explicit(state, LEAVING))
            assertEquals(true, explicit(state, STAYING))
        }

    /** A wipe before the upgrade import copies a shared legacy choice to the surviving owner before retiring it. */
    @Test
    fun wipeBeforeImportPreservesTheSurvivingAliasChoice() =
        runBlocking {
            val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            val alias = "$LEAVING "
            val keptChat = SettingScope.Chat(SettingOwner(alias, accountId(alias)), "group-1")
            val wipedChat = SettingScope.Chat(SettingOwner(LEAVING, accountId(LEAVING)), "group-1")
            val legacyKey = "${WideGroupMessagesPreferences.CHAT_KEY_PREFIX}$LEAVING:group-1"
            preferences.edit().putBoolean(legacyKey, true).commit()
            val state = appState(preferences, listOf(account(LEAVING), account(alias)))
            state.scopedSettings.set(WIDE_GROUP_MESSAGES_SETTING, wipedChat, false).getOrThrow()

            assertTrue(state.finishWipe())

            assertFalse(preferences.contains(legacyKey))
            val reloaded = appState(preferences, listOf(account(alias)))
            reloaded.migrateScopedSettings().getOrThrow()
            assertNull(reloaded.scopedSettings.explicit(WIDE_GROUP_MESSAGES_SETTING, wipedChat))
            assertEquals(true, reloaded.scopedSettings.explicit(WIDE_GROUP_MESSAGES_SETTING, keptChat))
        }

    /** An isolated preference write failure retains the wipe receipt and blocks reuse of only the wiped label. */
    @Test
    fun failedScopedWipeStaysOwedUntilActivationCanRetry() =
        runBlocking {
            val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            val refusing = AtomicBoolean(false)
            val alias = "$LEAVING "
            val keptChat = SettingScope.Chat(SettingOwner(alias, accountId(alias)), "group-1")
            val wipedChat = SettingScope.Chat(scope(LEAVING).owner, "group-1")
            val legacyKey = "${WideGroupMessagesPreferences.CHAT_KEY_PREFIX}$LEAVING:group-1"
            preferences.edit().putBoolean(legacyKey, true).commit()
            val loaded = listOf(account(LEAVING), account(alias))
            val scopedPreferences = FailingScopedCommits(preferences, refusing::get)
            val state = appState(scopedPreferences, loaded)
            state.scopedSettings.set(WIDE_GROUP_MESSAGES_SETTING, scope(LEAVING), true).getOrThrow()

            refusing.set(true)
            assertFalse(state.finishWipe())
            assertTrue(state.readAccountWipeCleanup { pendingFor(LEAVING) }?.removed == true)
            state.accounts = loaded
            assertFalse(state.clearWipedDrafts(LEAVING))
            assertTrue(state.clearWipedDrafts(alias))
            assertEquals(true, explicit(state, LEAVING))
            assertTrue(preferences.contains(legacyKey))

            val reloaded = appState(scopedPreferences, loaded)
            assertFalse(reloaded.clearWipedDrafts(LEAVING))
            assertTrue(reloaded.clearWipedDrafts(alias))
            assertEquals(alias, reloaded.successorAfterWipe())
            refusing.set(false)
            assertEquals(LEAVING, reloaded.successorAfterWipe())
            assertNull(reloaded.readAccountWipeCleanup { pendingFor(LEAVING) })
            assertNull(explicit(reloaded, LEAVING))
            assertFalse(preferences.contains(legacyKey))
            reloaded.migrateScopedSettings().getOrThrow()
            assertNull(reloaded.scopedSettings.explicit(WIDE_GROUP_MESSAGES_SETTING, wipedChat))
            assertEquals(true, reloaded.scopedSettings.explicit(WIDE_GROUP_MESSAGES_SETTING, keptChat))
        }

    /**
     * Another host preference writer can hold the commit lock while it waits for Main. Retention that waited for that
     * lock inside the account-list monitor blocked Main's next account-list publication until the writer finished,
     * which it never could. Here Main publishes a new list from inside retention's commit, which only completes when
     * retention holds no monitor there, and the stale retention then removes nothing.
     */
    @Test
    fun retentionWaitingForTheCommitLockNeverBlocksTheAccountList() =
        runBlocking {
            lateinit var state: WhiteNoiseAppState
            val published = AtomicReference<Boolean?>()
            val preferences =
                CommitReadHook(context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)) {
                    if (published.get() == null) {
                        val publisher = thread { state.accountListLifetime.advance() }
                        publisher.join(2_000)
                        published.set(!publisher.isAlive)
                    }
                }
            state = appState(preferences)
            seed(state)
            // Completed imports keep the migration that retention schedules from committing during the test.
            state.migrateScopedSettings().getOrThrow()
            preferences.armed = true

            val stale = state.accountListLifetime.advance()
            state.scheduleAccountResidueReconciliation(listOf(account(STAYING)), stale)
            withTimeout(5_000) { while (published.get() == null) delay(10) }
            state.scopedSettings.edit { _, _ -> null }.getOrThrow()

            assertEquals("account list publication waited for retention's commit", true, published.get())
            assertEquals(true, explicit(state, LEAVING))

            val current = state.accountListLifetime.advance()
            state.scheduleAccountResidueReconciliation(listOf(account(STAYING)), current)
            withTimeout(5_000) { while (explicit(state, LEAVING) != null) delay(10) }
            assertEquals(true, explicit(state, STAYING))
        }

    /**
     * Preferences that run [onCommitRead] once [armed] whenever a scoped settings commit reads them, which it does
     * while holding the commit lock.
     */
    private class CommitReadHook(
        private val base: SharedPreferences,
        private val onCommitRead: () -> Unit,
    ) : SharedPreferences by base {
        @Volatile var armed = false

        override fun getAll(): MutableMap<String, *> =
            base.all.also {
                val committing = Thread.currentThread().stackTrace.any { frame -> frame.className.startsWith(STORE) }
                if (armed && committing) onCommitRead()
            }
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

    /** Models the successful native wipe between preparing its receipt and attempting local cleanup. */
    private suspend fun WhiteNoiseAppState.finishWipe(): Boolean {
        val shareAccount = accountId(LEAVING)
        assertTrue(prepareAccountWipeCleanup(LEAVING, shareAccount, retireSession = false))
        accounts = accounts.filterNot { it.label == LEAVING }
        return finishAccountWipeCleanup(
            AccountWipeCleanup(LEAVING, shareAccount, removed = true),
            PrivateShareFiles(context),
        )
    }

    /** A different active account was then wiped, so both loaded profiles are possible successors. */
    private suspend fun WhiteNoiseAppState.successorAfterWipe(): String? =
        nextActiveAfterWipe(accounts, wipedRef = STAYING, inView = STAYING) { candidate ->
            clearWipedDrafts(candidate, reportFailure = false)
        }

    /** Two loaded accounts over [preferences], or the app's own preferences when null. */
    private fun appState(
        preferences: SharedPreferences? = null,
        accounts: List<AccountSummaryFfi> = listOf(account(LEAVING), account(STAYING)),
    ) = WhiteNoiseAppState(
        context = context,
        draftStore = DraftStore.forContext(context),
        accountIdHexResolver = { null },
        accounts = accounts,
        activeAccountRef = LEAVING,
        preferences = preferences,
    )

    /** A loaded, running account named [label]. */
    private fun account(label: String) = StateRecords.accountSummary(label, accountId(label))

    /** A fixed account ID per test account. */
    private fun accountId(label: String) = if (label == LEAVING) "aa" else "bb"

    private companion object {
        const val LEAVING = "account-a"
        const val STAYING = "account-b"
        const val PREFERENCES = "whitenoise"
        val STORE: String = ScopedSettingsStore::class.java.name
    }
}
