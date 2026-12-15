package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Committed-only reads, persistence, observation and owner cleanup of the scoped settings store. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ScopedSettingsStoreTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val preferences by lazy { context.getSharedPreferences("whitenoise", Context.MODE_PRIVATE) }
    private val alice = SettingOwner("alice", "aa")
    private val bob = SettingOwner("bob", "bb")

    /** Starts every test from empty preferences. */
    @Before
    fun clearPreferences() {
        preferences.edit().clear().commit()
    }

    /** Values persist across store instances, and clearing one level inherits again. */
    @Test
    fun persistsAndClears() =
        runBlocking {
            val store = store()
            store.set(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Device, true).getOrThrow()
            store.set(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Chat(alice, "G1"), false).getOrThrow()

            val reloaded = store()
            assertEquals(false, reloaded.resolve(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Chat(alice, "g1")).value)
            assertTrue(reloaded.resolve(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Chat(bob, "g1")).value)

            reloaded.clear(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Chat(alice, "g1")).getOrThrow()
            val cleared = reloaded.resolve(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Chat(alice, "g1"))
            assertEquals(ResolvedSetting(true, SettingSource.Device, null), cleared)
            assertEquals(setOf("ss1:d:wide_group_messages"), preferences.all.keys)
        }

    /** Observers see each committed change once. */
    @Test
    fun observersSeeCommittedChanges() =
        runBlocking {
            val store = store()
            val scope = SettingScope.Account(alice)
            val next =
                async(Dispatchers.Unconfined) { store.observe(WIDE_GROUP_MESSAGES_SETTING, scope).drop(1).first() }
            yield()

            store.set(WIDE_GROUP_MESSAGES_SETTING, scope, true).getOrThrow()

            assertEquals(ResolvedSetting(true, SettingSource.Account, true), withTimeout(5_000) { next.await() })
        }

    /** A failed commit publishes nothing and puts the previous raw values back. */
    @Test
    fun failedCommitKeepsPreviousValues() =
        runBlocking {
            store().set(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Device, false).getOrThrow()
            preferences.edit().putBoolean(WideGroupMessagesPreferences.KEY_GLOBAL_DEFAULT, true).commit()
            val store = ScopedSettingsStore(FailingScopedCommits(preferences), Mutex(), Dispatchers.Unconfined)

            val result =
                store.edit { _, _ ->
                    ScopedSettingsEdit(
                        puts = mapOf("ss1:d:wide_group_messages" to "true"),
                        removes = setOf(WideGroupMessagesPreferences.KEY_GLOBAL_DEFAULT),
                    )
                }

            assertTrue(result.isFailure)
            assertEquals(false, store.explicit(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Device))
            assertEquals("false", preferences.getString("ss1:d:wide_group_messages", null))
            assertTrue(preferences.getBoolean(WideGroupMessagesPreferences.KEY_GLOBAL_DEFAULT, false))
        }

    /** The customized-chat count is per owner and ignores malformed values. */
    @Test
    fun countsCustomizedChatsPerOwner() =
        runBlocking {
            val store = store()
            store.set(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Chat(alice, "g1"), true).getOrThrow()
            store.set(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Chat(alice, "g2"), false).getOrThrow()
            store.set(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Chat(bob, "g1"), true).getOrThrow()
            store.set(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Account(alice), true).getOrThrow()
            preferences.edit().putString("ss1:c:5:alice:aa:g3:wide_group_messages", "maybe").commit()

            val reloaded = store()
            assertEquals(2, reloaded.overrideCount(alice, setOf(WIDE_GROUP_MESSAGES_SETTING)))
            assertEquals(1, reloaded.overrideCount(bob, setOf(WIDE_GROUP_MESSAGES_SETTING)))
            assertEquals(0, reloaded.overrideCount(SettingOwner("alice", "cc"), setOf(WIDE_GROUP_MESSAGES_SETTING)))
        }

    /** Two accounts sharing a group keep separate values; removing one chat or owner leaves the other. */
    @Test
    fun removesOnlyTheMatchingAccountChatAndOwner() =
        runBlocking {
            val store = store()
            listOf(alice, bob).forEach { owner ->
                store.set(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Chat(owner, "shared"), true).getOrThrow()
                store.set(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Account(owner), false).getOrThrow()
            }
            store.set(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Device, true).getOrThrow()

            store.removeChat("alice", "SHARED").getOrThrow()
            assertNull(store.explicit(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Chat(alice, "shared")))
            assertEquals(true, store.explicit(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Chat(bob, "shared")))
            assertEquals(false, store.explicit(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Account(alice)))

            val wipe = AccountResidueMatch.departing("bob", "bb")
            store.removeOwners(wipe, emptyList(), currentOwners = { listOf(alice) }).getOrThrow()
            assertFalse(preferences.all.keys.any { it.startsWith("ss1:a:3:bob:") || it.startsWith("ss1:c:3:bob:") })
            assertEquals(true, store.explicit(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Device))
            assertEquals(false, store.explicit(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Account(alice)))
        }

    /** Retention keeps only live label and account ID pairs; a wipe removes every binding of its label. */
    @Test
    fun residueMatchIsPairExact() =
        runBlocking {
            val store = store()
            val reused = SettingOwner("alice", "cc")
            listOf(alice, reused, bob).forEach {
                store.set(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Chat(it, "shared"), true).getOrThrow()
            }
            val live = listOf(account("alice", "AA"), account("bob", "bb"))

            val absent = AccountResidueMatch.absentFrom(live)
            store.removeOwners(absent, emptyList(), currentOwners = { listOf(alice, bob) }).getOrThrow()
            assertEquals(setOf(alice, bob), owners(store))

            val wipe = AccountResidueMatch.departing("alice", "aa")
            store.removeOwners(wipe, emptyList(), currentOwners = { listOf(bob) }).getOrThrow()
            assertEquals(setOf(bob), owners(store))
        }

    /** A fresh store over the test preferences that commits on the calling thread. */
    private fun store() = ScopedSettingsStore(preferences, Mutex(), Dispatchers.Unconfined)

    /** Every owner that still has a stored key in [store]. */
    private fun owners(store: ScopedSettingsStore): Set<SettingOwner> {
        val keys = store.snapshot.keys
        return keys.mapNotNullTo(mutableSetOf()) { ScopedPreferenceKey.parse(it)?.owner }
    }

    /** A loaded, running account named [label] with account ID [id]. */
    private fun account(
        label: String,
        id: String,
    ) = StateRecords.accountSummary(label = label, accountIdHex = id, signedOut = false, running = true)
}

/** Preferences whose commits apply in memory but report a failed disk write, like a full disk. */
internal class FailingScopedCommits(
    private val delegate: SharedPreferences,
    private val shouldFail: () -> Boolean = { true },
) : SharedPreferences by delegate {
    /** While the fault is active, returns an editor whose commit applies in memory and then reports failure. */
    override fun edit(): SharedPreferences.Editor = delegate.edit().let { if (shouldFail()) FailingEditor(it) else it }

    private class FailingEditor(
        private val editor: SharedPreferences.Editor,
    ) : SharedPreferences.Editor by editor {
        /** Writes through to the real editor. */
        override fun putString(
            key: String?,
            value: String?,
        ) = apply { editor.putString(key, value) }

        /** Removes through the real editor. */
        override fun remove(key: String?) = apply { editor.remove(key) }

        /** Applies the edit, then reports a failed disk write. */
        override fun commit(): Boolean {
            editor.commit()
            return false
        }
    }
}
