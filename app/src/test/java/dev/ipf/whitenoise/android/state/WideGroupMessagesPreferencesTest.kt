package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Device, account and chat resolution, legacy fallback, cleanup and projector contracts for Wide group messages. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class WideGroupMessagesPreferencesTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val preferences by lazy { context.getSharedPreferences("whitenoise", Context.MODE_PRIVATE) }

    /** Starts every test from empty preferences. */
    @Before
    fun clearPreferences() {
        preferences.edit().clear().commit()
    }

    /** Chat, then account, then device decides; accounts sharing a group stay separate across a reload. */
    @Test
    fun chatThenAccountThenDeviceDecides() {
        val state = appState()
        assertEquals(ResolvedSetting(false, SettingSource.Factory, null), state.wideGroupMessagesForChat("group-1"))

        state.save(SettingScope.Device, true)
        assertEquals(SettingSource.Device, state.wideGroupMessagesForChat("group-1").source)
        assertTrue(state.wideGroupMessagesInGroup("group-1", accountRef = "account-b"))

        state.save(SettingScope.Account(owner("account-a", "aa")), false)
        assertFalse(state.wideGroupMessagesInGroup("group-1"))
        assertTrue(state.wideGroupMessagesInGroup("group-1", accountRef = "account-b"))

        state.save(SettingScope.Chat(owner("account-a", "aa"), "GROUP-1"), true)
        val reloaded = appState()
        assertEquals(ResolvedSetting(true, SettingSource.Chat, true), reloaded.wideGroupMessagesForChat("group-1"))
        assertFalse(reloaded.wideGroupMessagesInGroup("group-2"))
        assertTrue(reloaded.wideGroupMessagesInGroup("group-1", accountRef = "account-b"))
        val customized = setOf(WIDE_GROUP_MESSAGES_SETTING)
        assertEquals(1, reloaded.scopedSettings.overrideCount(owner("account-a", "aa"), customized))
    }

    /** Until the import commits, a legacy choice still shows, so the first frames after an upgrade do not flip. */
    @Test
    fun legacyValuesApplyUntilImported() =
        runBlocking {
            preferences
                .edit()
                .putBoolean(WideGroupMessagesPreferences.KEY_GLOBAL_DEFAULT, true)
                .putBoolean("${WideGroupMessagesPreferences.CHAT_KEY_PREFIX}account-a:group-1", false)
                .commit()
            val state = appState()

            val device = state.settingForDevice(WIDE_GROUP_MESSAGES.key)
            assertEquals(ResolvedSetting(true, SettingSource.Device, true), device)
            assertEquals(ResolvedSetting(false, SettingSource.Chat, false), state.wideGroupMessagesForChat("group-1"))

            state.migrateScopedSettings().getOrThrow()
            assertFalse(preferences.contains(WideGroupMessagesPreferences.KEY_GLOBAL_DEFAULT))
            assertEquals(ResolvedSetting(false, SettingSource.Chat, false), state.wideGroupMessagesForChat("group-1"))
            assertTrue(state.wideGroupMessagesInGroup("group-1", accountRef = "account-b"))
        }

    /** Legacy fallback reads the committed view, so a key an import is still retiring keeps showing its value. */
    @Test
    fun legacyFallbackIgnoresUncommittedRemovals() {
        preferences.edit().putBoolean(WideGroupMessagesPreferences.KEY_GLOBAL_DEFAULT, true).commit()
        val state = appState()

        preferences.edit().remove(WideGroupMessagesPreferences.KEY_GLOBAL_DEFAULT).commit()

        assertEquals(ResolvedSetting(true, SettingSource.Device, true), state.settingForDevice(WIDE_GROUP_MESSAGES.key))
    }

    /** Deleting a chat before its account's import leaves no legacy choice to restore it later. */
    @Test
    fun chatRemovalBeforeImportRetiresLegacyChoice() =
        runBlocking {
            val legacyKey = "${WideGroupMessagesPreferences.CHAT_KEY_PREFIX}account-a:group-1"
            preferences.edit().putBoolean(legacyKey, true).commit()
            val state = appState()

            state.removeChatSettings("account-a", "group-1").getOrThrow()
            state.migrateScopedSettings().getOrThrow()

            assertFalse(preferences.contains(legacyKey))
            assertEquals(ResolvedSetting(false, SettingSource.Factory, null), state.wideGroupMessagesForChat("group-1"))
        }

    /** Chat removal queues behind accepted saves, leaving the choice absent after reload. */
    @Test
    fun chatRemovalWaitsForQueuedSaves() =
        runBlocking {
            val state = appState()
            state.migrateScopedSettings().getOrThrow()
            val chat = SettingScope.Chat(owner("account-a", "aa"), "group-1")
            val order = state.scopedSettings.saveOrder
            order.lock()
            val saves =
                listOf(true, false).map { value ->
                    async(start = CoroutineStart.UNDISPATCHED) {
                        order.withLock {
                            state.saveSetting(WIDE_GROUP_MESSAGES_SETTING, chat, value).getOrThrow()
                        }
                    }
                }
            val removal =
                async(start = CoroutineStart.UNDISPATCHED) {
                    state.removeChatSettings("account-a", "group-1")
                }
            try {
                assertNull(withTimeoutOrNull(1_000) { removal.await() })
            } finally {
                order.unlock()
            }
            saves.forEach { it.await() }
            removal.await().getOrThrow()

            assertNull(appState().scopedSettings.explicit(WIDE_GROUP_MESSAGES_SETTING, chat))
        }

    /** Chat removal retires the legacy key in its own commit, so an import that failed first cannot restore it. */
    @Test
    fun chatRemovalWithoutImportStillRetiresLegacyChoice() =
        runBlocking {
            val legacyKey = "${WideGroupMessagesPreferences.CHAT_KEY_PREFIX}account-a:group-1"
            preferences.edit().putBoolean(legacyKey, true).commit()
            val state = appState()
            val legacy = WideGroupMessagesPreferences.migration.chatKeys(" account-a", "GROUP-1")

            state.scopedSettings.removeChat("account-a", "group-1", legacy).getOrThrow()
            state.save(SettingScope.Chat(owner("account-a", "aa"), "group-2"), true)

            assertFalse(preferences.contains(legacyKey))
            assertEquals(ResolvedSetting(false, SettingSource.Factory, null), state.wideGroupMessagesForChat("group-1"))
        }

    /** A chat of an account not in the list inherits the device value, without claiming it as its own choice. */
    @Test
    fun chatOfUnloadedAccountInheritsTheDeviceValue() {
        val state = appState()
        state.save(SettingScope.Device, true)

        assertEquals(
            ResolvedSetting(true, SettingSource.Device, null),
            state.wideGroupMessagesForChat("group-1", accountRef = "account-c"),
        )
    }

    /** A save queued for an account that has left the account list writes nothing for it. */
    @Test
    fun saveForDepartedAccountIsDropped() {
        val state = appState()
        val departed = owner("account-c", "cc")

        state.save(SettingScope.Chat(departed, "group-1"), true)
        state.save(SettingScope.Account(departed), true)

        assertEquals(0, state.scopedSettings.overrideCount(departed, setOf(WIDE_GROUP_MESSAGES_SETTING)))
        assertEquals(null, state.scopedSettings.explicit(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Account(departed)))
    }

    /** Legacy chat keys left behind by an unresolved import still go with their account. */
    @Test
    fun legacyChatKeysAreMatchedForAccountCleanup() {
        val keyA = "${WideGroupMessagesPreferences.CHAT_KEY_PREFIX}account-a:group-1"
        val keyB = "${WideGroupMessagesPreferences.CHAT_KEY_PREFIX}account-b:group-1"
        val departingA = AccountResidueMatch.departing(label = "account-a", accountId = null)

        assertTrue(mainPreferenceAccountKey(keyA, departingA))
        assertFalse(mainPreferenceAccountKey(keyB, departingA))
        assertFalse(mainPreferenceAccountKey(WideGroupMessagesPreferences.KEY_GLOBAL_DEFAULT, departingA))
    }

    /** Two loaded accounts, account-a active, over the test preferences. */
    private fun appState() =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(UiOtherFixtures.NoDrafts),
            accountIdHexResolver = { if (it == "account-b") "bb" else "aa" },
            accounts = listOf(UiOtherFixtures.account("account-a", "aa"), UiOtherFixtures.account("account-b", "bb")),
            activeAccountRef = "account-a",
            profileReader = { null },
        )

    /** The settings owner [label] with account ID [id]. */
    private fun owner(
        label: String,
        id: String,
    ) = SettingOwner(label, id)

    /** Saves [value] at [scope] and waits for the commit. */
    private fun WhiteNoiseAppState.save(
        scope: SettingScope,
        value: Boolean,
    ) = runBlocking { saveSetting(WIDE_GROUP_MESSAGES_SETTING, scope, value).getOrThrow() }

    /** Wide group mode hides sender avatars but keeps sender names. */
    @Test
    fun projectorHidesAvatarsWhileKeepingSenderNamesInWideGroupMode() {
        assertTrue(GroupProjector.shouldShowTranscriptSenderAvatar(isDm = false, mine = false))
        assertFalse(
            GroupProjector.shouldShowTranscriptSenderAvatar(
                isDm = false,
                mine = false,
                hideSenderAvatars = true,
            ),
        )

        val standardSingle =
            GroupProjector.transcriptSenderDecoration(
                isDm = false,
                mine = false,
                sameSenderAsOlderBubble = false,
                sameSenderAsNewerBubble = false,
                hideSenderAvatars = false,
            )
        assertTrue(standardSingle.showName)
        assertTrue(standardSingle.showAvatar)

        val wideStart =
            GroupProjector.transcriptSenderDecoration(
                isDm = false,
                mine = false,
                sameSenderAsOlderBubble = false,
                sameSenderAsNewerBubble = false,
                hideSenderAvatars = true,
            )
        assertTrue(wideStart.showName)
        assertFalse(wideStart.showAvatar)

        val wideContinuation =
            GroupProjector.transcriptSenderDecoration(
                isDm = false,
                mine = false,
                sameSenderAsOlderBubble = true,
                sameSenderAsNewerBubble = false,
                hideSenderAvatars = true,
            )
        assertFalse(wideContinuation.showName)
        assertFalse(wideContinuation.showAvatar)

        val dm =
            GroupProjector.transcriptSenderDecoration(
                isDm = true,
                mine = false,
                sameSenderAsOlderBubble = false,
                sameSenderAsNewerBubble = false,
                hideSenderAvatars = true,
            )
        assertFalse(dm.showName)
        assertFalse(dm.showAvatar)
    }
}
