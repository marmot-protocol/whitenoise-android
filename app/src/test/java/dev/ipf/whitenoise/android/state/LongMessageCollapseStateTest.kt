package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Device, account and chat resolution, legacy import and cleanup for Collapse long messages. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LongMessageCollapseStateTest {
    @get:Rule
    val composeRule = createComposeRule()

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
        assertEquals(ResolvedSetting(true, SettingSource.Factory, null), state.longMessageCollapseForChat(GROUP))

        state.save(SettingScope.Device, false)
        assertEquals(SettingSource.Device, state.longMessageCollapseForChat(GROUP).source)
        assertFalse(state.collapseLongMessagesInGroup(GROUP, accountRef = "account-b"))

        state.save(SettingScope.Account(owner("account-a", "aa")), true)
        assertTrue(state.collapseLongMessagesInGroup(GROUP))
        assertFalse(state.collapseLongMessagesInGroup(GROUP, accountRef = "account-b"))

        state.save(SettingScope.Chat(owner("account-a", "aa"), "GROUP-1"), false)
        val reloaded = appState()
        assertEquals(ResolvedSetting(false, SettingSource.Chat, false), reloaded.longMessageCollapseForChat(GROUP))
        assertTrue(reloaded.collapseLongMessagesInGroup("group-2"))
        assertFalse(reloaded.collapseLongMessagesInGroup(GROUP, accountRef = "account-b"))
        val customized = setOf(LONG_MESSAGE_COLLAPSE_SETTING)
        assertEquals(1, reloaded.scopedSettings.overrideCount(owner("account-a", "aa"), customized))
    }

    /** A save at any level recomposes a reader of the resolved chat value. */
    @Test
    fun saveRecomposesReaders() {
        val state = appState()
        var rendered = true
        composeRule.setContent { rendered = state.collapseLongMessagesInGroup(GROUP) }
        composeRule.waitForIdle()
        assertTrue(rendered)

        state.save(SettingScope.Device, false)
        composeRule.waitForIdle()
        assertFalse(rendered)

        state.save(SettingScope.Chat(owner("account-a", "aa"), GROUP), true)
        composeRule.waitForIdle()
        assertTrue(rendered)
    }

    /** Until the import commits, a legacy Off still shows, so the first frames after an upgrade do not expand. */
    @Test
    fun legacyValuesApplyUntilImported() =
        runBlocking {
            preferences.edit().putBoolean(legacyKey("account-a"), false).commit()
            val state = appState()

            assertEquals(ResolvedSetting(false, SettingSource.Chat, false), state.longMessageCollapseForChat(GROUP))

            state.migrateScopedSettings().getOrThrow()
            assertFalse(preferences.contains(legacyKey("account-a")))
            assertEquals(ResolvedSetting(false, SettingSource.Chat, false), state.longMessageCollapseForChat(GROUP))
            assertTrue(state.collapseLongMessagesInGroup(GROUP, accountRef = "account-b"))
        }

    /** Each account whose label trims to the legacy key's label keeps its choice; any boolean imports. */
    @Test
    fun importKeepsEveryTrimmedLabelClaimant() {
        val raw = mapOf(legacyKey("account-a") to false, legacyKey("account-a", "group-2") to true)
        val first = SettingOwner("account-a", "aa")
        val padded = SettingOwner(" account-a ", "a2")

        val imported = LongMessageCollapsePreferences.migration.owner(raw, first, listOf(first, padded))

        assertEquals(raw.keys, imported.retire)
        val chat = { owner: SettingOwner, group: String ->
            ScopedPreferenceKey.encode(SettingScope.Chat(owner, group), ID)
        }
        assertEquals(BooleanSettingCodec.encode(false), imported.values[chat(first, GROUP)])
        assertEquals(BooleanSettingCodec.encode(false), imported.values[chat(padded, GROUP)])
        assertEquals(BooleanSettingCodec.encode(true), imported.values[chat(first, "group-2")])
    }

    /** A malformed legacy value stays for residue cleanup instead of becoming a choice. */
    @Test
    fun malformedLegacyValueIsNotImported() =
        runBlocking {
            preferences.edit().putString(legacyKey("account-a"), "false").commit()
            val state = appState()

            state.migrateScopedSettings().getOrThrow()

            assertTrue(preferences.contains(legacyKey("account-a")))
            assertEquals(ResolvedSetting(true, SettingSource.Factory, null), state.longMessageCollapseForChat(GROUP))
        }

    /** Wiping one account preserves an unimported Off for a surviving account that shared the old key. */
    @Test
    fun wipeBeforeImportPreservesTheSurvivingAliasChoice() =
        runBlocking {
            val alias = " account-a "
            val key = legacyKey("account-a")
            preferences.edit().putBoolean(key, false).commit()
            val state = appState(otherLabel = alias)

            state.removeScopedSettings(AccountResidueMatch.departing("account-a", "aa")).getOrThrow()

            assertFalse(preferences.contains(key))
            val reloaded = appState(otherLabel = alias)
            val kept = reloaded.longMessageCollapseForChat(GROUP, alias)
            assertEquals(ResolvedSetting(false, SettingSource.Chat, false), kept)
            assertEquals(ResolvedSetting(true, SettingSource.Factory, null), reloaded.longMessageCollapseForChat(GROUP))
        }

    /** Chat removal retires the legacy key in its own commit, so a later import cannot restore it. */
    @Test
    fun chatRemovalRetiresLegacyChoice() =
        runBlocking {
            preferences.edit().putBoolean(legacyKey("account-a"), false).commit()
            val state = appState()

            state.removeChatSettings("account-a", "GROUP-1").getOrThrow()
            state.migrateScopedSettings().getOrThrow()

            assertFalse(preferences.contains(legacyKey("account-a")))
            assertEquals(ResolvedSetting(true, SettingSource.Factory, null), state.longMessageCollapseForChat(GROUP))
        }

    /** A save queued for an account that has left the account list writes nothing for it. */
    @Test
    fun saveForDepartedAccountIsDropped() {
        val state = appState()
        val departed = owner("account-c", "cc")

        state.save(SettingScope.Chat(departed, GROUP), false)
        state.save(SettingScope.Account(departed), false)

        assertEquals(0, state.scopedSettings.overrideCount(departed, setOf(LONG_MESSAGE_COLLAPSE_SETTING)))
        assertEquals(null, state.scopedSettings.explicit(LONG_MESSAGE_COLLAPSE_SETTING, SettingScope.Account(departed)))
    }

    /** Legacy chat keys left behind by an unresolved import still go with their account. */
    @Test
    fun legacyChatKeysAreMatchedForAccountCleanup() {
        val departingA = AccountResidueMatch.departing(label = "account-a", accountId = null)

        assertTrue(mainPreferenceAccountKey(legacyKey("account-a"), departingA))
        assertFalse(mainPreferenceAccountKey(legacyKey("account-b"), departingA))
    }

    /**
     * A group upgrade carries an explicit chat Off to the successor, whether saved or still in its legacy key, and a
     * value already saved on the successor wins.
     */
    @Test
    fun groupUpgradeMovesChatOffToTheSuccessor() =
        runBlocking {
            val alice = owner("account-a", "aa")
            preferences.edit().putBoolean(legacyKey("account-a", "group-3"), false).commit()
            val state = appState()
            state.save(SettingScope.Chat(alice, GROUP), false)
            state.save(SettingScope.Chat(alice, "group-5"), false)
            state.save(SettingScope.Chat(alice, "group-6"), true)
            assertEquals(setOf("group-3"), LongMessageCollapsePreferences.chatGroupIds(preferences, " account-a "))

            val upgrade = ChatUpgradeOwner("account-a", "aa", generation = 0)
            listOf(GROUP to "group-2", "group-3" to "group-4", "group-5" to "group-6").forEach { (from, to) ->
                state.moveChatSettings(upgrade, from, to) { true }.getOrThrow()
            }

            val reloaded = appState()
            val off = ResolvedSetting(false, SettingSource.Chat, false)
            assertEquals(off, reloaded.longMessageCollapseForChat("group-2"))
            assertEquals(off, reloaded.longMessageCollapseForChat("group-4"))
            val kept = reloaded.longMessageCollapseForChat("group-6")
            assertEquals(ResolvedSetting(true, SettingSource.Chat, true), kept)
            listOf(GROUP, "group-3", "group-5").forEach { assertTrue(reloaded.collapseLongMessagesInGroup(it)) }
            assertTrue(reloaded.collapseLongMessagesInGroup("group-2", accountRef = "account-b"))
            assertFalse(preferences.contains(legacyKey("account-a", "group-3")))
            reloaded.migrateScopedSettings().getOrThrow()
            assertEquals(off, reloaded.longMessageCollapseForChat("group-4"))
        }

    /** Builds the legacy per-chat key as it appeared before account defaults. */
    private fun legacyKey(
        account: String,
        group: String = GROUP,
    ) = "${LongMessageCollapsePreferences.KEY_PREFIX}$account:$group"

    /** Creates two loaded accounts that can each have a choice for the same group. */
    private fun appState(otherLabel: String = "account-b") =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(UiOtherFixtures.NoDrafts),
            accountIdHexResolver = { if (it == otherLabel) "bb" else "aa" },
            accounts = listOf(UiOtherFixtures.account("account-a", "aa"), UiOtherFixtures.account(otherLabel, "bb")),
            activeAccountRef = "account-a",
            profileReader = { null },
        )

    /** Identifies an account scope by both its label and account ID. */
    private fun owner(
        label: String,
        id: String,
    ) = SettingOwner(label, id)

    /** Saves the collapse choice at [scope] before the test reads it back. */
    private fun WhiteNoiseAppState.save(
        scope: SettingScope,
        value: Boolean,
    ) = runBlocking { saveSetting(LONG_MESSAGE_COLLAPSE_SETTING, scope, value).getOrThrow() }

    private companion object {
        const val GROUP = "group-1"
        const val ID = "collapse_long_messages"
    }
}
