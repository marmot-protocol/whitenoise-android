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

/** Codec, legacy import, device/account/chat resolution and save order for chat header shortcuts. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class HeaderShortcutPreferencesTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val preferences by lazy { context.getSharedPreferences("whitenoise", Context.MODE_PRIVATE) }
    private val ownerA = SettingOwner("account-a", "aa")

    /** Starts every test from empty preferences. */
    @Before
    fun clearPreferences() {
        preferences.edit().clear().commit()
    }

    /** Lists keep their order, drop unknown or repeated names, and an empty value is an explicit empty list. */
    @Test
    fun codecKeepsOrderAndOnlyKnownDistinctShortcuts() {
        val codec = HeaderShortcutListCodec
        val order = listOf(HeaderShortcut.ReadAloud, HeaderShortcut.Search, HeaderShortcut.MuteUnmute)
        assertEquals(order, codec.decode(codec.encode(order)))
        assertEquals(
            listOf(HeaderShortcut.Search, HeaderShortcut.MuteUnmute, HeaderShortcut.ReadAloud),
            codec.decode("Pin,DisappearingTimer,Search,Search,MuteUnmute,ReadAloud"),
        )
        assertEquals(emptyList<HeaderShortcut>(), codec.decode(""))
        assertEquals(HeaderShortcut.entries.toList(), codec.decode(codec.encode(HeaderShortcut.entries.toList())))
    }

    /** The device list shows before and after its import, which normalizes it once and retires the legacy key. */
    @Test
    fun legacyDeviceListImportsInOrder() =
        runBlocking {
            preferences.edit().putString(LEGACY, "MuteUnmute,Pin,Search,MuteUnmute").commit()
            val state = appState()
            val expected = listOf(HeaderShortcut.MuteUnmute, HeaderShortcut.Search)

            assertEquals(expected, state.headerShortcutsForChat("group-1", "account-a").value)

            state.migrateScopedSettings().getOrThrow()
            assertFalse(preferences.contains(LEGACY))
            assertEquals(ResolvedSetting(expected, SettingSource.Device, expected), state.headerShortcutsForDevice())
            val chat = state.headerShortcutsForChat("group-1", "account-b")
            assertEquals(ResolvedSetting(expected, SettingSource.Device, null), chat)
        }

    /** A device list someone emptied on purpose stays an explicit empty list rather than becoming unset. */
    @Test
    fun legacyEmptyListStaysExplicit() =
        runBlocking {
            preferences.edit().putString(LEGACY, "").commit()
            val state = appState()

            state.migrateScopedSettings().getOrThrow()

            val empty = emptyList<HeaderShortcut>()
            assertEquals(ResolvedSetting(empty, SettingSource.Device, empty), state.headerShortcutsForDevice())
            assertTrue(preferences.contains(ScopedPreferenceKey.encode(Device, HEADER_SHORTCUTS_SETTING.id)))
        }

    /** A legacy value of the wrong type read as no shortcuts before; it is kept for recovery, not guessed at. */
    @Test
    fun nonStringLegacyValueIsKept() =
        runBlocking {
            preferences.edit().putInt(LEGACY, 3).commit()
            val state = appState()

            state.migrateScopedSettings().getOrThrow()

            assertTrue(preferences.contains(LEGACY))
            val factory = ResolvedSetting(emptyList<HeaderShortcut>(), SettingSource.Factory, null)
            assertEquals(factory, state.headerShortcutsForDevice())
        }

    /** Chat, then account, then device decides, each storing a whole list; other accounts keep the device list. */
    @Test
    fun chatThenAccountThenDeviceDecides() {
        val state = appState()
        state.save(Device, listOf(HeaderShortcut.Search))
        state.save(SettingScope.Account(ownerA), listOf(HeaderShortcut.Members, HeaderShortcut.Search))
        state.save(SettingScope.Chat(ownerA, "GROUP-1"), emptyList())

        val reloaded = appState()
        val empty = emptyList<HeaderShortcut>()
        val own = reloaded.headerShortcutsForChat("group-1", "account-a")
        assertEquals(ResolvedSetting(empty, SettingSource.Chat, empty), own)
        val sibling = reloaded.headerShortcutsForChat("group-2", "account-a")
        assertEquals(listOf(HeaderShortcut.Members, HeaderShortcut.Search), sibling.value)
        assertEquals(SettingSource.Account, sibling.source)
        assertEquals(listOf(HeaderShortcut.Search), reloaded.headerShortcutsForChat("group-1", "account-b").value)
        assertEquals(listOf(HeaderShortcut.Search), reloaded.headerShortcutsForChat("group-1", null).value)
        assertEquals(1, reloaded.scopedSettings.overrideCount(ownerA, setOf(HEADER_SHORTCUTS_SETTING)))
    }

    /** Checking a shortcut appends it after the ones already shown; unchecking removes only that one. */
    @Test
    fun toggledAppendsInCheckOrderAndRemovesInPlace() {
        val inherited = listOf(HeaderShortcut.Search, HeaderShortcut.MuteUnmute)

        val own = inherited.toggled(HeaderShortcut.Agent).toggled(HeaderShortcut.Search)

        assertEquals(listOf(HeaderShortcut.MuteUnmute, HeaderShortcut.Agent), own)
        assertEquals(listOf(HeaderShortcut.Search, HeaderShortcut.MuteUnmute), inherited)
    }

    /** Quick device checks save in the order they were made, so the last list is the one that stays. */
    @Test
    fun quickDeviceSavesKeepTheLastList() {
        val state = appState()
        var shown = emptyList<HeaderShortcut>()

        HeaderShortcut.entries.forEach { shortcut ->
            shown = shown.toggled(shortcut)
            state.updateHeaderShortcutsForDevice(shown)
        }

        awaitCommitted { state.scopedSettings.explicit(HEADER_SHORTCUTS_SETTING, Device) == shown }
        repeat(SETTLE_ROUNDS) { idle() }
        assertEquals(HeaderShortcut.entries.toList(), state.headerShortcutsForDevice().explicitValue)
    }

    /** Deleting a chat drops its own list, so a later chat with the same ID starts from the account again. */
    @Test
    fun chatRemovalDropsItsList() =
        runBlocking {
            val state = appState()
            val chat = SettingScope.Chat(ownerA, "group-1")
            state.save(chat, listOf(HeaderShortcut.Search))

            state.removeChatSettings("account-a", "group-1").getOrThrow()

            val resolved = state.headerShortcutsForChat("group-1", "account-a")
            assertEquals(ResolvedSetting(emptyList<HeaderShortcut>(), SettingSource.Factory, null), resolved)
        }

    /** Loads two accounts so the fixture can distinguish their header choices. */
    private fun appState() =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(UiOtherFixtures.NoDrafts),
            accountIdHexResolver = { if (it == "account-b") "bb" else "aa" },
            accounts = listOf(UiOtherFixtures.account("account-a", "aa"), UiOtherFixtures.account("account-b", "bb")),
            activeAccountRef = "account-a",
            profileReader = { null },
        )

    /** Completes a scoped header write before the next test action. */
    private fun WhiteNoiseAppState.save(
        scope: SettingScope,
        value: List<HeaderShortcut>?,
    ) = runBlocking { saveSetting(HEADER_SHORTCUTS_SETTING, scope, value).getOrThrow() }

    /** Saves resume on Main between commits, and Robolectric's paused main looper only runs while idled. */
    private fun awaitCommitted(committed: () -> Boolean) {
        val deadline = System.currentTimeMillis() + WRITE_TIMEOUT_MS
        while (!committed()) {
            check(System.currentTimeMillis() < deadline) { "save did not commit" }
            idle()
        }
    }

    /** Runs queued main-thread work, then gives the IO hop a moment to finish. */
    private fun idle() {
        ShadowLooper.idleMainLooper()
        Thread.sleep(IDLE_PAUSE_MS)
    }

    private companion object {
        const val LEGACY = HeaderShortcutPreferences.LEGACY_KEY
        const val WRITE_TIMEOUT_MS = 5_000L
        const val IDLE_PAUSE_MS = 10L
        const val SETTLE_ROUNDS = 10
        val Device = SettingScope.Device
    }
}
