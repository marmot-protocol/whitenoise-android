package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

        state.toggleTtsAutoReadInChat(GROUP, on = true, accountRef = "account-a")
        val deadline = System.currentTimeMillis() + WRITE_TIMEOUT_MS
        while (state.scopedSettings.explicit(TTS_AUTO_READ_SETTING, chat("account-a")) == null &&
            System.currentTimeMillis() < deadline
        ) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(POLL_MS)
        }

        assertEquals(false, state.scopedSettings.explicit(TTS_AUTO_READ_SETTING, chat("account-a")))
        assertTrue(state.ttsAutoReadInGroup("group-2", "account-a"))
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

    private fun chat(account: String): SettingScope {
        val id = if (account == "account-b") "bb" else "aa"
        return SettingScope.Chat(owner(account, id), GROUP)
    }

    private fun appState() =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(UiOtherFixtures.NoDrafts),
            accountIdHexResolver = { if (it == "account-b") "bb" else "aa" },
            accounts = listOf(UiOtherFixtures.account("account-a", "aa"), UiOtherFixtures.account("account-b", "bb")),
            activeAccountRef = "account-a",
            profileReader = { null },
        )

    private fun owner(
        label: String,
        id: String,
    ) = SettingOwner(label, id)

    private fun WhiteNoiseAppState.save(
        scope: SettingScope,
        value: Boolean,
    ) = runBlocking { saveSetting(TTS_AUTO_READ_SETTING, scope, value).getOrThrow() }

    private companion object {
        const val GROUP = "group-1"
        const val ID = "tts_auto_read"
        const val WRITE_TIMEOUT_MS = 5_000L
        const val POLL_MS = 10L
    }
}
