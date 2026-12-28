package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.notifications.InMemorySharedPreferences
import dev.ipf.whitenoise.android.notifications.overrideSharedPreferences
import dev.ipf.whitenoise.android.share.PrivateShareFiles
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/** Device, account and chat resolution and the legacy file import for Read messages aloud. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TtsAutoReadStateTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val preferences by lazy { context.getSharedPreferences("whitenoise", Context.MODE_PRIVATE) }
    private val legacy by lazy {
        context.getSharedPreferences(TtsAutoReadPreferences.PREFERENCES_NAME, Context.MODE_PRIVATE)
    }

    /** Starts every test from empty preferences. */
    @Before
    fun clearPreferences() {
        preferences.edit().clear().commit()
        legacy.edit().clear().commit()
    }

    /** Chat, then account, then device decides, and nothing reads aloud before the chat's account loads. */
    @Test
    fun chatThenAccountThenDeviceDecides() {
        val state = appState()
        assertFalse(state.ttsAutoReadInGroup(GROUP, "account-a"))

        state.save(SettingScope.Device, true)
        assertTrue(state.ttsAutoReadInGroup(GROUP, "account-b"))
        assertFalse(state.ttsAutoReadInGroup(GROUP, "account-unknown"))

        state.save(SettingScope.Account(owner("account-a", "aa")), false)
        assertFalse(state.ttsAutoReadInGroup(GROUP, "account-a"))
        assertTrue(state.ttsAutoReadInGroup(GROUP, "account-b"))

        state.save(SettingScope.Chat(owner("account-a", "aa"), "GROUP-1"), true)
        val reloaded = appState()
        assertTrue(reloaded.ttsAutoReadInGroup(GROUP, "account-a"))
        assertFalse(reloaded.ttsAutoReadInGroup("group-2", "account-a"))
        assertTrue(reloaded.isConversationAutoRead(GROUP))
    }

    /** The header toggle stores the opposite of what the chat showed as that chat's own choice. */
    @Test
    fun headerToggleStoresTheChatsOwnChoice() {
        val state = appState()
        state.save(SettingScope.Device, true)

        state.toggleTtsAutoReadInChat(GROUP, accountRef = "account-a")
        awaitAutoReadWrites(state)

        assertEquals(false, state.scopedSettings.explicit(TTS_AUTO_READ_SETTING, chat("account-a")))
        assertTrue(state.ttsAutoReadInGroup("group-2", "account-a"))
    }

    /** Both the device switch and the chat header must reverse a queued tap even before the first write lands. */
    @Test
    fun twoDeviceAndHeaderTapsRestoreTheirOriginalValues() {
        val state = appState()
        val order = state.scopedSettings.saveOrder
        assertTrue(order.tryLock())
        try {
            repeat(2) { state.toggleTtsAutoReadDeviceDefault() }
            repeat(2) { state.toggleTtsAutoReadInChat(GROUP, "account-a") }
        } finally {
            order.unlock()
        }
        awaitAutoReadWrites(state)
        assertEquals(false, state.ttsAutoReadForDevice().explicitValue)
        assertEquals(false, state.scopedSettings.explicit(TTS_AUTO_READ_SETTING, chat("account-a")))
        assertNull(state.scopedSettings.explicit(TTS_AUTO_READ_SETTING, chat("account-b")))
    }

    /** Let the ordered writes resume on Main before reading the committed snapshot. */
    private fun awaitAutoReadWrites(state: WhiteNoiseAppState) {
        val deadline = System.currentTimeMillis() + WRITE_TIMEOUT_MS
        do {
            ShadowLooper.idleMainLooper()
            if (!state.scopedSettings.saveOrder.isLocked) return
            Thread.sleep(POLL_MS)
        } while (System.currentTimeMillis() < deadline)
        error("Timed out waiting for auto-read preferences")
    }

    /** Until the import commits, the old file still decides, so the first chats opened after an upgrade match. */
    @Test
    fun legacyFileAppliesUntilImported() =
        runBlocking {
            legacy
                .edit()
                .putBoolean(TtsAutoReadPreferences.KEY_GLOBAL_DEFAULT, true)
                .putStringSet("overrideOffConversations", setOf("account-a|group-1"))
                .putBoolean("legacyBinaryMigrated", true)
                .commit()
            val state = appState()

            assertFalse(state.ttsAutoReadInGroup(GROUP, "account-a"))
            assertTrue(state.ttsAutoReadInGroup("group-2", "account-a"))
            assertTrue(state.ttsAutoReadInGroup(GROUP, "account-b"))

            state.migrateScopedSettings().getOrThrow()

            assertFalse(legacy.contains(TtsAutoReadPreferences.KEY_GLOBAL_DEFAULT))
            assertEquals(true, state.scopedSettings.explicit(TTS_AUTO_READ_SETTING, SettingScope.Device))
            assertEquals(false, state.scopedSettings.explicit(TTS_AUTO_READ_SETTING, chat("account-a")))
            assertFalse(state.ttsAutoReadInGroup(GROUP, "account-a"))
            assertTrue(state.ttsAutoReadInGroup(GROUP, "account-b"))
        }

    /** Each account imports its own records from every format; Off wins over On, and malformed records are skipped. */
    @Test
    fun ownerImportReadsEveryFormat() {
        val raw =
            mapOf(
                "autoReadConversations" to setOf("account-a|oldest", "account-a|group-1"),
                "overrideOnConversations" to setOf(" account-a |GROUP-2", "account-b|group-3", "bad"),
                "overrideOffConversations" to setOf("account-a|group-1"),
            )
        val first = owner("account-a", "aa")

        val imported = TtsAutoReadPreferences.migration.owner(raw, first, listOf(first))

        val encoded = { group: String, on: Boolean ->
            ScopedPreferenceKey.encode(SettingScope.Chat(first, group), ID)!! to BooleanSettingCodec.encode(on)
        }
        val expected = mapOf(encoded("oldest", true), encoded(GROUP, false), encoded("group-2", true))
        assertEquals(expected, imported.values)
        assertEquals(emptySet<String>(), imported.retire)
        val converted = TtsAutoReadPreferences.migration.owner(raw + ("legacyBinaryMigrated" to true), first, listOf())
        assertFalse(encoded("oldest", true).first in converted.values)
    }

    /** A main-file failure leaves the confirmed wipe owed when the exact identity returns. */
    @Test
    fun returningIdentityWaitsForItsAutoReadChoiceToBeRemoved() =
        runBlocking {
            val main = InMemorySharedPreferences()
            val label = "01".repeat(32)
            val departing = UiOtherFixtures.account(label, label)
            val surviving = UiOtherFixtures.account("account-b", "bb")
            val group = SettingScope.Chat(SettingOwner(label, label), GROUP)
            appState(main, listOf(departing, surviving)).saveSetting(TTS_AUTO_READ_SETTING, group, true).getOrThrow()
            val absent = appState(main, listOf(surviving))
            val cleanup = AccountWipeCleanup(departing.label, shareAccount = null, removed = true)
            assertTrue(absent.accountWipeCleanupJournal().record(cleanup))

            main.failCommits = true
            assertFalse(absent.finishAccountWipeCleanup(cleanup, PrivateShareFiles(context)))
            main.restart()
            val reopened = appState(main, listOf(departing, surviving))
            assertTrue(reopened.ttsAutoReadInGroup(GROUP, departing.label))
            assertFalse(reopened.clearWipedDrafts(departing.label))
            assertEquals(cleanup, reopened.readAccountWipeCleanup { pendingFor(departing.label) })

            main.failCommits = false
            assertTrue(reopened.clearWipedDrafts(departing.label))
            assertNull(reopened.readAccountWipeCleanup { pendingFor(departing.label) })
            reopened.migrateScopedSettings().getOrThrow()
            assertFalse(reopened.ttsAutoReadInGroup(GROUP, departing.label))
        }

    /** The shared legacy choice is copied to the survivor before retirement, and a failure keeps the wipe owed. */
    @Test
    fun legacyRetirementRetryKeepsTheSurvivorAndClearsTheReturningIdentity() =
        runBlocking {
            val departing = UiOtherFixtures.account(" account-a ", "aa")
            val surviving = UiOtherFixtures.account("account-a", "bb")
            val wipedOwner = SettingOwner(departing.label, departing.accountIdHex)
            val wipedAccount = SettingScope.Account(wipedOwner)
            val wipedChat = SettingScope.Chat(wipedOwner, GROUP)
            val survivorChat = SettingScope.Chat(SettingOwner(surviving.label, surviving.accountIdHex), GROUP)
            val sharedChoice = mutableSetOf("${surviving.label}|$GROUP")
            val separate = InMemorySharedPreferences()
            val seed = separate.edit().putStringSet(LEGACY_ON, sharedChoice).putBoolean("legacyBinaryMigrated", true)
            assertTrue(seed.commit())
            val wrappedContext = context.overrideSharedPreferences(TtsAutoReadPreferences.PREFERENCES_NAME) { separate }
            val before = appState(accounts = listOf(departing), appContext = wrappedContext)
            // The departing identity imported the shared legacy choice before its wipe.
            before.migrateScopedSettings().getOrThrow()
            before.saveSetting(TTS_AUTO_READ_SETTING, wipedChat, false).getOrThrow()
            val cleanup = AccountWipeCleanup(departing.label, shareAccount = null, removed = true)
            val absent = appState(accounts = listOf(surviving), appContext = wrappedContext)
            assertTrue(absent.accountWipeCleanupJournal().record(cleanup))

            separate.failCommits = true
            assertFalse(absent.finishAccountWipeCleanup(cleanup, PrivateShareFiles(context)))
            assertEquals(true, absent.scopedSettings.explicit(TTS_AUTO_READ_SETTING, survivorChat))
            assertEquals(false, absent.scopedSettings.explicit(TTS_AUTO_READ_SETTING, wipedChat))
            assertTrue(absent.scopedSettings.migrated(TtsAutoReadPreferences.migration, wipedAccount))

            absent.removeScopedSettings(AccountResidueMatch.absentFrom(listOf(surviving))).getOrThrow()
            separate.restart()
            assertEquals(sharedChoice, separate.getStringSet(LEGACY_ON, mutableSetOf()))
            val reopened = appState(accounts = listOf(departing, surviving), appContext = wrappedContext)
            reopened.migrateScopedSettings().getOrThrow()
            assertEquals(true, reopened.scopedSettings.explicit(TTS_AUTO_READ_SETTING, wipedChat))
            assertFalse(reopened.clearWipedDrafts(departing.label))
            assertEquals(cleanup, reopened.readAccountWipeCleanup { pendingFor(departing.label) })

            separate.failCommits = false
            assertTrue(reopened.clearWipedDrafts(departing.label))
            assertFalse(reopened.scopedSettings.migrated(TtsAutoReadPreferences.migration, wipedAccount))
            assertNull(reopened.readAccountWipeCleanup { pendingFor(departing.label) })
            separate.restart()
            assertTrue(separate.getStringSet(LEGACY_ON, mutableSetOf()).orEmpty().isEmpty())
            reopened.migrateScopedSettings().getOrThrow()
            assertNull(reopened.scopedSettings.explicit(TTS_AUTO_READ_SETTING, wipedChat))
            assertEquals(true, reopened.scopedSettings.explicit(TTS_AUTO_READ_SETTING, survivorChat))
        }

    /** The test group in [account]'s chat scope. */
    private fun chat(account: String): SettingScope {
        val id = if (account == "account-b") "bb" else "aa"
        return SettingScope.Chat(owner(account, id), GROUP)
    }

    /** An app state with two signed-in accounts over [mainPreferences]. */
    private fun appState(
        mainPreferences: SharedPreferences = preferences,
        accounts: List<AccountSummaryFfi> =
            listOf(UiOtherFixtures.account("account-a", "aa"), UiOtherFixtures.account("account-b", "bb")),
        appContext: Context = context,
    ) = WhiteNoiseAppState(
        context = appContext,
        draftStore = DraftStore(UiOtherFixtures.NoDrafts),
        accountIdHexResolver = { label -> accounts.firstOrNull { it.label == label }?.accountIdHex },
        accounts = accounts,
        activeAccountRef = accounts.firstOrNull()?.label,
        profileReader = { null },
        preferences = mainPreferences,
    )

    /** The setting owner for account [label] with ID [id]. */
    private fun owner(
        label: String,
        id: String,
    ) = SettingOwner(label, id)

    /** Saves [value] for auto-read at [scope] and fails the test if the save fails. */
    private fun WhiteNoiseAppState.save(
        scope: SettingScope,
        value: Boolean,
    ) = runBlocking { saveSetting(TTS_AUTO_READ_SETTING, scope, value).getOrThrow() }

    private companion object {
        const val GROUP = "group-1"
        const val ID = "tts_auto_read"
        const val LEGACY_ON = "overrideOnConversations"
        const val WRITE_TIMEOUT_MS = 5_000L
        const val POLL_MS = 10L
    }
}
