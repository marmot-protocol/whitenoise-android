package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** One-way import of the legacy wide-group-messages keys into scoped settings. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ScopedSettingsMigrationTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val preferences by lazy { context.getSharedPreferences("whitenoise", Context.MODE_PRIVATE) }
    private val migration = WideGroupMessagesPreferences.migration
    private val alice = SettingOwner("alice", "aa")
    private val bob = SettingOwner(" bob", "bb")

    /** Starts every test from empty preferences. */
    @Before
    fun clearPreferences() {
        preferences.edit().clear().commit()
    }

    /** The device default and each chat choice, explicit Off included, import once and retire their legacy keys. */
    @Test
    fun importsDeviceAndChatsAndRetiresLegacyKeys() =
        runBlocking {
            legacy("wide_group_messages_global" to true)
            legacy("wide_group_messages_chat:alice:g1" to false, "wide_group_messages_chat:alice:g2" to true)
            legacy("wide_group_messages_chat:bob:g1" to true)
            val store = store()

            store.migrate(migration, listOf(alice, bob)).getOrThrow()

            assertEquals(
                mapOf(
                    "ss1:d:wide_group_messages" to "true",
                    "ss1:c:5:alice:aa:g1:wide_group_messages" to "false",
                    "ss1:c:5:alice:aa:g2:wide_group_messages" to "true",
                    "ss1:c:4: bob:bb:g1:wide_group_messages" to "true",
                    "ss1:d:migration.wide_group_messages" to "1",
                    "ss1:a:5:alice:aa:migration.wide_group_messages" to "1",
                    "ss1:a:4: bob:bb:migration.wide_group_messages" to "1",
                ),
                preferences.all,
            )
            assertEquals(preferences.all, store().snapshot)
            val chat = store.resolve(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Chat(alice, "g1"))
            assertEquals(ResolvedSetting(false, SettingSource.Chat, false), chat)
        }

    /** A marked scope never imports again, and an existing canonical value wins over the legacy one. */
    @Test
    fun markerAndCanonicalValuesWin() =
        runBlocking {
            val store = store()
            store.set(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Chat(alice, "g1"), true).getOrThrow()
            legacy("wide_group_messages_chat:alice:g1" to false)

            store.migrate(migration, listOf(alice)).getOrThrow()
            assertEquals(true, store.explicit(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Chat(alice, "g1")))
            assertFalse(preferences.contains("wide_group_messages_chat:alice:g1"))

            legacy("wide_group_messages_global" to true, "wide_group_messages_chat:alice:g2" to true)
            store.migrate(migration, listOf(alice)).getOrThrow()
            assertTrue(preferences.contains("wide_group_messages_global"))
            assertEquals(null, store.explicit(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Chat(alice, "g2")))
        }

    /** Malformed values and keys of accounts not yet loaded stay for later. */
    @Test
    fun retainsUnresolvableLegacyKeys() =
        runBlocking {
            legacy("wide_group_messages_global" to "yes")
            legacy("wide_group_messages_chat:carol:g1" to true)
            preferences.edit().putInt("wide_group_messages_chat:dave:g1", 1).commit()
            val store = store()

            store.migrate(migration, listOf(alice)).getOrThrow()

            listOf(
                "wide_group_messages_global",
                "wide_group_messages_chat:carol:g1",
                "wide_group_messages_chat:dave:g1",
            ).forEach { assertTrue(it, preferences.contains(it)) }
            assertEquals(0, store.overrideCount(alice, setOf(WIDE_GROUP_MESSAGES_SETTING)))
            assertTrue(store.migrated(migration, SettingScope.Account(alice)))
        }

    /** Accounts whose labels trim alike all read one legacy chat key, so each keeps its value. */
    @Test
    fun sharedLegacyChatKeyImportsForEveryAccountThatReadIt() =
        runBlocking {
            val twin = SettingOwner("alice ", "cc")
            legacy("wide_group_messages_chat:alice:g1" to true)
            val store = store()

            store.migrate(migration, listOf(alice, twin)).getOrThrow()

            assertFalse(preferences.contains("wide_group_messages_chat:alice:g1"))
            listOf(alice, twin).forEach { owner ->
                assertEquals(true, store.explicit(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Chat(owner, "g1")))
                assertTrue(store.migrated(migration, SettingScope.Account(owner)))
            }
        }

    /**
     * An account wiped while the import waits between scopes gets neither its marker nor its values back: each commit
     * re-checks the owner under the lock. Here the wipe lands while the device scope commits, before alice's turn.
     */
    @Test
    fun accountWipedBetweenScopesImportsNothing() =
        runBlocking {
            legacy("wide_group_messages_global" to true)
            legacy("wide_group_messages_chat:alice:g1" to true, "wide_group_messages_chat:bob:g1" to false)
            var aliceLive = true
            val wipedDuringDevice =
                ScopedSettingsMigration(
                    markerId = migration.markerId,
                    device = { raw -> migration.device(raw).also { aliceLive = false } },
                    owner = migration.owner,
                )
            val store = store()

            val owners = listOf(alice, bob)
            val imported =
                store.migrate(wipedDuringDevice, owners) {
                    ScopedSettingsOwners(if (aliceLive) owners else listOf(bob))
                }
            imported.getOrThrow()

            assertFalse(store.snapshot.keys.any { ScopedPreferenceKey.parse(it)?.owner == alice })
            assertTrue(store.migrated(migration, SettingScope.Account(bob)))
            assertEquals(false, store.explicit(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Chat(bob, "g1")))
        }

    /**
     * An account-list refresh that lands while an account's import decodes commits nothing for it, so its legacy
     * choices stay for the next import instead of being retired behind a marker with no values.
     */
    @Test
    fun listRefreshDuringDecodeKeepsLegacyChoicesForTheNextImport() =
        runBlocking {
            val legacyKey = "wide_group_messages_chat:alice:g1"
            legacy(legacyKey to true)
            var listCurrent = true
            val refreshedDuringDecode =
                ScopedSettingsMigration(
                    markerId = migration.markerId,
                    device = migration.device,
                    owner = { raw, owner, owners -> migration.owner(raw, owner, owners).also { listCurrent = false } },
                )
            val store = store()

            store
                .migrate(refreshedDuringDecode, listOf(alice)) {
                    ScopedSettingsOwners(listOf(alice)) { listCurrent }
                }.getOrThrow()

            assertFalse(store.migrated(migration, SettingScope.Account(alice)))
            assertTrue(preferences.contains(legacyKey))
            assertEquals(null, store.explicit(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Chat(alice, "g1")))

            listCurrent = true
            val requiredImport =
                store.migrate(refreshedDuringDecode, listOf(alice), requireCurrent = true) {
                    ScopedSettingsOwners(listOf(alice)) { listCurrent }
                }
            assertTrue(requiredImport.isFailure)
            assertFalse(store.migrated(migration, SettingScope.Account(alice)))
            assertTrue(preferences.contains(legacyKey))

            store.migrate(migration, listOf(alice)).getOrThrow()

            assertTrue(store.migrated(migration, SettingScope.Account(alice)))
            assertFalse(preferences.contains(legacyKey))
            assertEquals(true, store.explicit(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Chat(alice, "g1")))
        }

    /** A refresh after the first alias's snapshot leaves both stored values available when the old key is retired. */
    @Test
    fun sharedLegacyChatKeyUsesOneAccountListSnapshot() =
        runBlocking {
            val twin = SettingOwner("alice ", "cc")
            val owners = listOf(alice, twin)
            val legacyKey = "wide_group_messages_chat:alice:g1"
            val store = store()
            store.migrate(migration, emptyList()).getOrThrow()
            legacy(legacyKey to true)
            var listCurrent = true

            store
                .migrate(migration, owners) {
                    val published = if (listCurrent) owners else emptyList()
                    listCurrent = false
                    ScopedSettingsOwners(published)
                }.getOrThrow()

            assertFalse(preferences.contains(legacyKey))
            owners.forEach { owner ->
                assertEquals(true, store.explicit(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Chat(owner, "g1")))
            }
            assertFalse(store.migrated(migration, SettingScope.Account(twin)))

            store.migrate(migration, owners).getOrThrow()

            assertTrue(store.migrated(migration, SettingScope.Account(twin)))
            assertEquals(true, store.explicit(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Chat(twin, "g1")))
        }

    /** A twin published after scheduling still gets a copy before the shared legacy key is retired. */
    @Test
    fun sharedLegacyChatKeyIncludesATwinPublishedBeforeCommit() =
        runBlocking {
            val twin = SettingOwner("alice ", "cc")
            val legacyKey = "wide_group_messages_chat:alice:g1"
            legacy(legacyKey to true)
            val store = store()

            store.migrate(migration, listOf(alice)) { ScopedSettingsOwners(listOf(alice, twin)) }.getOrThrow()

            assertFalse(preferences.contains(legacyKey))
            assertEquals(true, store.explicit(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Chat(alice, "g1")))
            assertEquals(true, store.explicit(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Chat(twin, "g1")))
        }

    /**
     * A shared legacy key rewritten after one account finished its import restores nothing for that account when a
     * second account that reads the same key imports it.
     */
    @Test
    fun sharedLegacyKeySkipsAnAccountThatAlreadyImported() =
        runBlocking {
            val twin = SettingOwner("alice ", "cc")
            val store = store()
            store.migrate(migration, listOf(alice)).getOrThrow()
            legacy("wide_group_messages_chat:alice:g1" to true)

            store.migrate(migration, listOf(alice, twin)).getOrThrow()

            assertEquals(null, store.explicit(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Chat(alice, "g1")))
            assertEquals(true, store.explicit(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Chat(twin, "g1")))
            assertFalse(preferences.contains("wide_group_messages_chat:alice:g1"))
        }

    /** A fresh store over the test preferences that commits on the calling thread. */
    private fun store() = ScopedSettingsStore(preferences, Mutex(), Dispatchers.Unconfined)

    /** Writes legacy preference [values] as an older version stored them. */
    private fun legacy(vararg values: Pair<String, Any>) {
        val editor = preferences.edit()
        values.forEach { (key, value) ->
            when (value) {
                is Boolean -> editor.putBoolean(key, value)
                else -> editor.putString(key, value.toString())
            }
        }
        editor.commit()
    }
}
