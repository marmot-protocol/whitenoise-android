package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import android.content.SharedPreferences.Editor
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.settings.composerToolbarButtonCount
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Legacy import, device/account/chat resolution, chat removal and Agent target cleanup for the composer toolbar. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ScopedComposerToolbarTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val preferences by lazy { context.getSharedPreferences("whitenoise", Context.MODE_PRIVATE) }
    private val ownerA = SettingOwner("account-a", "aa")
    private val withAgent = ComposerToolbarSettings(listOf(ComposerShortcut.More, ComposerShortcut.Agent))
    private val noAgent = ComposerToolbarSettings(listOf(ComposerShortcut.More, ComposerShortcut.Camera))

    /** Starts every test from empty preferences. */
    @Before
    fun clearPreferences() {
        preferences.edit().clear().commit()
    }

    /**
     * The device record shows before and after its import, which upgrades it once and retires the legacy key. A later
     * import leaves a newer device choice in place.
     */
    @Test
    fun legacyDeviceToolbarImportsThroughTheVersionedDecoder() =
        runBlocking {
            val stored = """{"version":1,"shortcuts":["more","camera","emoji"],"layout":"always_expanded"}"""
            val expected = ComposerToolbarSettings.decode(stored)
            val canonicalKey =
                checkNotNull(ScopedPreferenceKey.encode(SettingScope.Device, COMPOSER_TOOLBAR_SETTING.id))
            preferences.edit().putString(LEGACY, stored).commit()
            val state = appState()

            assertEquals(expected, state.composerToolbarForChat(GROUP_1, "account-a").value)
            assertTrue(ComposerShortcut.Agent in expected.shortcuts)
            assertTrue(ComposerShortcut.Emoji in expected.onSide(ComposerShortcutSide.Right))

            state.migrateScopedSettings().getOrThrow()
            assertFalse(preferences.contains(LEGACY))
            assertEquals(expected.encode(), preferences.getString(canonicalKey, null))
            assertEquals(ResolvedSetting(expected, SettingSource.Device, expected), state.composerToolbarForDevice())
            val chat = state.composerToolbarForChat(GROUP_1, "account-b")
            assertEquals(ResolvedSetting(expected, SettingSource.Device, null), chat)

            state.save(Device, noAgent)
            state.migrateScopedSettings().getOrThrow()
            assertEquals(noAgent.encode(), preferences.getString(canonicalKey, null))
        }

    /** A legacy value of the wrong type read as the default toolbar before; it is kept for recovery. */
    @Test
    fun nonStringLegacyValueIsKept() =
        runBlocking {
            preferences.edit().putInt(LEGACY, 3).commit()
            val state = appState()

            state.migrateScopedSettings().getOrThrow()

            assertTrue(preferences.contains(LEGACY))
            val factory = ResolvedSetting(ComposerToolbarSettings(), SettingSource.Factory, null)
            assertEquals(factory, state.composerToolbarForDevice())
        }

    /** Chat, then account, then device decides, each storing a whole toolbar; without a chat the device applies. */
    @Test
    fun chatThenAccountThenDeviceDecides() {
        val state = appState()
        state.save(Device, noAgent)
        state.save(SettingScope.Account(ownerA), withAgent)
        state.save(SettingScope.Chat(ownerA, GROUP_1), noAgent)

        val reloaded = appState()
        val own = reloaded.composerToolbarForChat(GROUP_1, "account-a")
        assertEquals(ResolvedSetting(noAgent, SettingSource.Chat, noAgent), own)
        assertEquals(SettingSource.Account, reloaded.composerToolbarForChat(GROUP_2, "account-a").source)
        assertEquals(noAgent, reloaded.composerToolbarForChat(GROUP_1, "account-b").value)
        assertEquals(noAgent, reloaded.composerToolbarForChat(null, "account-a").value)
        assertFalse(reloaded.agentShortcutPinned("account-a", GROUP_1))
        assertTrue(reloaded.agentShortcutPinned("account-a", GROUP_2))
    }

    /** Rows count what the preview shows: More, each shortcut and the voice button once, wherever it sits. */
    @Test
    fun buttonCountMatchesThePreview() {
        assertEquals(3, composerToolbarButtonCount(noAgent))
        assertEquals(3, composerToolbarButtonCount(noAgent.withVoicePlacement(ComposerVoicePlacement.Left)))
        assertEquals(2, composerToolbarButtonCount(noAgent.copy(voiceEnabled = false)))

        val savedGif = noAgent.copy(shortcuts = noAgent.shortcuts + ComposerShortcut.Gif)
        assertEquals(4, composerToolbarButtonCount(savedGif, gifSearchAvailable = true))
        assertEquals(3, composerToolbarButtonCount(savedGif, gifSearchAvailable = false))

        val allPinned = noAgent.copy(shortcuts = ComposerShortcut.entries, voiceEnabled = false)
        val hidden = setOf(ComposerShortcut.VoiceNote, ComposerShortcut.More, ComposerShortcut.Gif)
        assertEquals(
            ComposerShortcut.entries.size - hidden.size,
            composerToolbarButtonCount(allPinned, gifSearchAvailable = false),
        )
    }

    /** Removing Agent at any level drops the saved targets of exactly the chats that stop showing it. */
    @Test
    fun hidingAgentDropsOnlyTheTargetsItHides() {
        val state = appState()
        val targets = state.agentMessageTargetPreferences
        state.save(Device, withAgent)
        targets.updateTarget("account-a", GROUP_1, AGENT)
        targets.updateTarget("account-a", GROUP_2, AGENT)
        targets.updateTarget("account-b", GROUP_1, AGENT)

        state.save(SettingScope.Chat(ownerA, GROUP_1), noAgent)
        assertNull(targets.targetPubkeyHex("account-a", GROUP_1))
        assertEquals(AGENT, targets.targetPubkeyHex("account-a", GROUP_2))

        state.save(SettingScope.Account(ownerA), noAgent)
        assertNull(targets.targetPubkeyHex("account-a", GROUP_2))
        assertEquals(AGENT, targets.targetPubkeyHex("account-b", GROUP_1))

        state.save(Device, noAgent)
        assertNull(targets.targetPubkeyHex("account-b", GROUP_1))
    }

    /** A save before the legacy import judges Agent targets by the device toolbar the composer already shows. */
    @Test
    fun saveBeforeTheImportUsesTheShownDeviceToolbar() {
        preferences.edit().putString(LEGACY, noAgent.encode()).commit()
        val state = appState()
        val targets = state.agentMessageTargetPreferences
        targets.updateTarget("account-a", GROUP_1, AGENT)
        targets.updateTarget("account-a", GROUP_2, AGENT)
        assertFalse(state.agentShortcutPinned("account-a", GROUP_2))

        state.save(SettingScope.Chat(ownerA, GROUP_1), withAgent)

        assertTrue(preferences.contains(LEGACY))
        assertEquals(AGENT, targets.targetPubkeyHex("account-a", GROUP_1))
        assertNull(targets.targetPubkeyHex("account-a", GROUP_2))
    }

    /** A reopened store cannot see a committed unpin with an Agent target left behind by a separate commit. */
    @Test
    fun unpinAndTargetRemovalUseOneCommit() =
        runBlocking {
            val toolbarKey = checkNotNull(ScopedPreferenceKey.encode(SettingScope.Device, COMPOSER_TOOLBAR_SETTING.id))
            val targetKey = checkNotNull(AgentMessageTargetPreferences.chatKey(ownerA.label, GROUP_1))
            preferences
                .edit()
                .putString(toolbarKey, withAgent.encode())
                .putString(targetKey, AGENT)
                .commit()
            val commits = mutableListOf<Pair<String?, String?>>()
            val recording =
                object : SharedPreferences by preferences {
                    /** Wraps each editor so its commit records what the disk holds afterwards. */
                    override fun edit(): Editor {
                        val delegate = preferences.edit()
                        return object : Editor by delegate {
                            /** Commits, then records the toolbar and target as stored. */
                            override fun commit(): Boolean =
                                delegate.commit().also {
                                    val toolbar = preferences.getString(toolbarKey, null)
                                    commits += toolbar to preferences.getString(targetKey, null)
                                }
                        }
                    }
                }
            val store = ScopedSettingsStore(recording, Mutex())

            store.saveComposerToolbar(SettingScope.Device, noAgent.encode()) { listOf(ownerA) }.getOrThrow()

            assertEquals(listOf(noAgent.encode() to null), commits)
        }

    /** A chat that keeps Agent on its own keeps its target when the device toolbar drops Agent. */
    @Test
    fun chatThatKeepsAgentKeepsItsTarget() {
        val state = appState()
        val targets = state.agentMessageTargetPreferences
        state.save(SettingScope.Chat(ownerA, GROUP_1), withAgent)
        targets.updateTarget("account-a", GROUP_1, AGENT)

        state.save(Device, noAgent)

        assertEquals(AGENT, targets.targetPubkeyHex("account-a", GROUP_1))
        assertTrue(state.agentShortcutPinned("account-a", GROUP_1))
    }

    /** Deleting a chat drops its own toolbar, so a later chat with the same ID starts from the account again. */
    @Test
    fun chatRemovalDropsItsToolbar() =
        runBlocking {
            val state = appState()
            state.save(SettingScope.Chat(ownerA, GROUP_1), noAgent)

            state.removeChatSettings("account-a", GROUP_1).getOrThrow()

            val resolved = state.composerToolbarForChat(GROUP_1, "account-a")
            assertEquals(ResolvedSetting(ComposerToolbarSettings(), SettingSource.Factory, null), resolved)
        }

    /** Loads two accounts so the fixture can distinguish their toolbar choices. */
    private fun appState() =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(UiOtherFixtures.NoDrafts),
            accountIdHexResolver = { if (it == "account-b") "bb" else "aa" },
            accounts = listOf(UiOtherFixtures.account("account-a", "aa"), UiOtherFixtures.account("account-b", "bb")),
            activeAccountRef = "account-a",
            profileReader = { null },
        )

    /** Completes a scoped toolbar write before the next test action. */
    private fun WhiteNoiseAppState.save(
        scope: SettingScope,
        value: ComposerToolbarSettings?,
    ) = runBlocking { saveSetting(COMPOSER_TOOLBAR_SETTING, scope, value).getOrThrow() }

    private companion object {
        const val LEGACY = ComposerToolbarPreferences.LEGACY_KEY
        const val GROUP_1 = "1122334455667788"
        const val GROUP_2 = "8877665544332211"
        val AGENT = "aa".repeat(32)
        val Device = SettingScope.Device
    }
}
