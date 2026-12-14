package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.core.GroupProjector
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
        val customized = reloaded.scopedSettings.overrideCount(owner("account-a", "aa"), setOf(WIDE_GROUP_MESSAGES_SETTING))
        assertEquals(1, customized)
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

            assertEquals(ResolvedSetting(true, SettingSource.Device, true), state.wideGroupMessagesForDevice())
            assertEquals(ResolvedSetting(false, SettingSource.Chat, false), state.wideGroupMessagesForChat("group-1"))

            state.migrateScopedSettings().getOrThrow()
            assertFalse(preferences.contains(WideGroupMessagesPreferences.KEY_GLOBAL_DEFAULT))
            assertEquals(ResolvedSetting(false, SettingSource.Chat, false), state.wideGroupMessagesForChat("group-1"))
            assertTrue(state.wideGroupMessagesInGroup("group-1", accountRef = "account-b"))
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
