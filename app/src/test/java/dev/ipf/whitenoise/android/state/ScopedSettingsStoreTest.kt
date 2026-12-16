package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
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
import java.util.concurrent.atomic.AtomicBoolean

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

    /** A flow observer that wakes on a background commit immediately sees the new Compose policy. */
    @Test
    fun autoReadObserverSeesCommittedOffOnWake() =
        runBlocking {
            val store = ScopedSettingsStore(preferences, Mutex(), Dispatchers.IO)
            val chat = SettingScope.Chat(alice, "g1")
            store.set(TTS_AUTO_READ_SETTING, chat, true).getOrThrow()
            val observed =
                async(Dispatchers.Unconfined) {
                    store.values
                        .drop(1)
                        .map { store.resolve(TTS_AUTO_READ_SETTING, chat).value }
                        .first()
                }

            store.set(TTS_AUTO_READ_SETTING, chat, false).getOrThrow()

            assertFalse(withTimeout(5_000) { observed.await() })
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

    /**
     * A verified successor keeps its own choice and receives the predecessor's other values, including a pending
     * legacy choice. Nothing moves once the owner is stale, and another account ID bound to the label keeps its own.
     */
    @Test
    fun movesChatChoicesToSuccessor() =
        runBlocking {
            val store = store()
            val reused = SettingOwner(alice.label, "cc")
            val wide = WIDE_GROUP_MESSAGES_SETTING
            store.set(wide, SettingScope.Chat(alice, "a1"), true).getOrThrow()
            store.set(wide, SettingScope.Chat(alice, "b2"), false).getOrThrow()
            store.set(wide, SettingScope.Chat(alice, "c3"), true).getOrThrow()
            store.set(wide, SettingScope.Chat(reused, "a1"), true).getOrThrow()
            preferences
                .edit()
                .putBoolean(legacyChat("e5"), false)
                .putBoolean(legacyChat("f6"), true)
                .putBoolean(legacyChat("f7"), false)
                .commit()

            store.moveChat(alice, "a1", "b2", migrations) { false }.getOrThrow()
            assertEquals(true, store.explicit(wide, SettingScope.Chat(alice, "a1")))
            assertEquals(setOf("a1", "b2", "c3"), store.chatIds(alice))
            assertEquals(setOf("a1"), store.chatIds(reused))

            repeat(2) { store.moveChat(alice, " A1", "B2 ", migrations) { true }.getOrThrow() }
            store.moveChat(alice, "c3", "d4", migrations) { true }.getOrThrow()
            store.moveChat(alice, "e5", "e6", migrations) { true }.getOrThrow()
            store.moveChat(alice, "f6", "f7", migrations) { true }.getOrThrow()
            assertEquals(false, store.legacy[legacyChat("e6")])
            assertFalse(legacyChat("e5") in store.legacy)

            val reloaded = store()
            assertNull(reloaded.explicit(wide, SettingScope.Chat(alice, "a1")))
            assertEquals(false, reloaded.explicit(wide, SettingScope.Chat(alice, "b2")))
            assertEquals(true, reloaded.explicit(wide, SettingScope.Chat(alice, "d4")))
            assertEquals(true, reloaded.explicit(wide, SettingScope.Chat(reused, "a1")))
            assertEquals(setOf("b2", "d4"), reloaded.chatIds(alice))
            assertEquals(setOf("a1"), reloaded.chatIds(reused))
            assertFalse(preferences.contains(legacyChat("e5")) || preferences.contains(legacyChat("f6")))
            assertEquals(false, preferences.all[legacyChat("e6")])
            assertEquals(false, preferences.all[legacyChat("f7")])
        }

    /** The successor's own choice wins over the predecessor's in the other format, in either direction. */
    @Test
    fun chatMoveKeepsSuccessorChoiceAcrossFormats() =
        runBlocking {
            val store = store()
            val wide = WIDE_GROUP_MESSAGES_SETTING
            store.set(wide, SettingScope.Chat(alice, "a1"), true).getOrThrow()
            store.set(wide, SettingScope.Chat(alice, "d4"), false).getOrThrow()
            preferences
                .edit()
                .putBoolean(legacyChat("b2"), false)
                .putBoolean(legacyChat("c3"), true)
                .commit()

            store.moveChat(alice, "a1", "b2", migrations) { true }.getOrThrow()
            store.moveChat(alice, "c3", "d4", migrations) { true }.getOrThrow()

            val reloaded = store()
            assertNull(reloaded.explicit(wide, SettingScope.Chat(alice, "b2")))
            assertEquals(false, preferences.all[legacyChat("b2")])
            assertEquals(false, reloaded.explicit(wide, SettingScope.Chat(alice, "d4")))
            assertFalse(preferences.contains(legacyChat("d4")) || preferences.contains(legacyChat("c3")))
            assertEquals(setOf("d4"), reloaded.chatIds(alice))
        }

    /** A failed move leaves the predecessor's values and legacy choice in place, so the next attempt can finish. */
    @Test
    fun failedChatMoveStaysRetryable() =
        runBlocking {
            store().set(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Chat(alice, "a1"), true).getOrThrow()
            preferences.edit().putBoolean(legacyChat("c3"), true).commit()
            val failing = AtomicBoolean(true)
            val commits = FailingScopedCommits(preferences) { failing.get() }
            val store = ScopedSettingsStore(commits, Mutex(), Dispatchers.Unconfined)

            assertTrue(store.moveChat(alice, "a1", "b2", migrations) { true }.isFailure)
            assertTrue(store.moveChat(alice, "c3", "d4", migrations) { true }.isFailure)
            assertEquals(true, store.explicit(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Chat(alice, "a1")))
            assertEquals(true, preferences.all[legacyChat("c3")])
            assertFalse(preferences.contains(legacyChat("d4")))
            assertFalse(preferences.contains("ss1:c:5:alice:aa:b2:wide_group_messages"))

            failing.set(false)
            store.moveChat(alice, "a1", "b2", migrations) { true }.getOrThrow()
            store.moveChat(alice, "c3", "d4", migrations) { true }.getOrThrow()
            assertEquals(setOf("b2"), store().chatIds(alice))
            assertEquals(true, preferences.all[legacyChat("d4")])
            assertFalse(preferences.contains(legacyChat("c3")))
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

    private val migrations = mapOf(WIDE_GROUP_MESSAGES_SETTING.id to WideGroupMessagesPreferences.migration)

    private fun legacyChat(groupIdHex: String): String {
        val prefix = WideGroupMessagesPreferences.CHAT_KEY_PREFIX
        return "$prefix${alice.label}:$groupIdHex"
    }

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
