package dev.ipf.whitenoise.android.translation

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.runtime.snapshots.Snapshot
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.state.AccountResidueMatch
import dev.ipf.whitenoise.android.state.AccountWipeCleanup
import dev.ipf.whitenoise.android.state.ChatUpgradeOwner
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.FailingScopedCommits
import dev.ipf.whitenoise.android.state.ResolvedSetting
import dev.ipf.whitenoise.android.state.ScopedPreferenceKey
import dev.ipf.whitenoise.android.state.ScopedSettingsOwners
import dev.ipf.whitenoise.android.state.SettingOwner
import dev.ipf.whitenoise.android.state.SettingScope
import dev.ipf.whitenoise.android.state.SettingSource
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.accountWipeCleanupJournal
import dev.ipf.whitenoise.android.state.clearWipedDrafts
import dev.ipf.whitenoise.android.state.migrate
import dev.ipf.whitenoise.android.state.migrateScopedSettings
import dev.ipf.whitenoise.android.state.moveChatSettings
import dev.ipf.whitenoise.android.state.overrideCount
import dev.ipf.whitenoise.android.state.removeChatSettings
import dev.ipf.whitenoise.android.state.removeScopedSettings
import dev.ipf.whitenoise.android.state.saveSetting
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.settings.SettingsSearchEligibility
import dev.ipf.whitenoise.android.ui.settings.prepareSettingsSearch
import dev.ipf.whitenoise.android.ui.settings.searchSettings
import dev.ipf.whitenoise.android.ui.settings.settingsSearchCatalog
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Device, account and chat resolution of automatic translation, its one-time import and its cleanup. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TranslationScopedSettingsTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val main by lazy { context.getSharedPreferences("whitenoise", Context.MODE_PRIVATE) }
    private val legacy by lazy { context.getSharedPreferences(TRANSLATION_PREFERENCES_NAME, Context.MODE_PRIVATE) }
    private val ownerA = SettingOwner("account-a", "aa")
    private val ownerB = SettingOwner("account-b", "bb")

    /** Starts every test from empty scoped and legacy preferences. */
    @Before
    fun clearPreferences() {
        main.edit().clear().commit()
        legacy.edit().clear().commit()
    }

    /** Searching for "translate" finds the account's Target language row as well as the device controls. */
    @Test
    fun settingsSearchFindsTheAccountTargetLanguageRowByTranslate() {
        val eligibility =
            SettingsSearchEligibility(hasAccount = true, developer = false, amoled = false, pushAvailable = true)
        val documents = prepareSettingsSearch(settingsSearchCatalog(), eligibility) { context.getString(it) }
        listOf("translate", "translation").forEach { query ->
            val ids = searchSettings(documents, query).map { it.entry.id }
            assertTrue("$query: $ids", "ChatDefaults.${TRANSLATION_TARGET_SETTING.id}" in ids)
        }
    }

    /** Chat, then account, then device decides each value on its own; another account never sees the choice. */
    @Test
    fun chatThenAccountThenDeviceDecidesEachValue() {
        val state = appState()
        val factory = state.translationSettings(SettingScope.Chat(ownerA, GROUP))
        assertEquals(ResolvedSetting(false, SettingSource.Factory, null), factory.enabled)
        assertEquals(OfflineTranslatorLanguageCatalog.systemTarget(), factory.target.value)

        state.save(SettingScope.Device, enabled = true, target = "de")
        state.save(SettingScope.Account(ownerA), target = "fr")
        state.save(SettingScope.Chat(ownerA, GROUP), enabled = false)

        val chat = appState().translationSettings(SettingScope.Chat(ownerA, GROUP))
        assertEquals(ResolvedSetting(false, SettingSource.Chat, false), chat.enabled)
        assertEquals(ResolvedSetting("fr", SettingSource.Account, null), chat.target)
        assertEquals(TranslationChoice(true, "fr"), state.translationChoiceForChat("account-a", OTHER_GROUP))
        assertEquals(TranslationChoice(true, "de"), state.translationChoiceForChat("account-b", GROUP))
        assertEquals(TranslationChoice(false, null), state.translationChoiceForChat("account-c", GROUP))
    }

    @Test
    @Config(qualifiers = "ms")
    fun providerUsesAnAvailableFactoryTargetAndKeepsExplicitOverrides() {
        assertEquals("ms", OfflineTranslatorLanguageCatalog.systemTarget())
        val state = appState()
        state.save(SettingScope.Device, enabled = true)
        assertEquals(TranslationChoice(true, "ms"), state.translationChoiceForChat("account-a", GROUP))

        val preferences = TranslationPreferences(context)
        val perfect = TranslationProvider.PERFECT_OFFLINE_TRANSLATOR
        preferences.selectProvider(perfect)
        assertEquals(TranslationChoice(true, "en"), state.translationChoiceForChat("account-a", GROUP))
        assertEquals(ResolvedSetting("en", SettingSource.Factory, null), state.chat(ownerA).target)

        state.save(SettingScope.Account(ownerA), target = "ms")
        val choice = state.translationChoiceForChat("account-a", GROUP)
        assertEquals(TranslationChoice(true, null), choice)
        assertEquals(ResolvedSetting("ms", SettingSource.Account, null), state.chat(ownerA).target)
        val source = TranslationSource("message", "Hallo", choice.target.orEmpty())
        assertEquals("en", source.manualRequestSource(OfflineTranslatorLanguageCatalog.systemTarget(perfect)).target)

        state.save(SettingScope.Chat(ownerA, OTHER_GROUP), target = "be")
        assertEquals(TranslationChoice(true, null), state.translationChoiceForChat("account-a", OTHER_GROUP))
        preferences.selectProvider(TranslationProvider.OFFLINE_TRANSLATOR)
        assertEquals(TranslationChoice(true, "ms"), state.translationChoiceForChat("account-a", GROUP))
        assertEquals(TranslationChoice(true, "be"), state.translationChoiceForChat("account-a", OTHER_GROUP))
    }

    @Test
    @Config(qualifiers = "mr")
    fun perfectUsesItsSupportedDeviceLanguageEvenIfLegacyCannotDefaultToIt() {
        val state = appState()
        state.save(SettingScope.Device, enabled = true)
        assertEquals(TranslationChoice(true, "en"), state.translationChoiceForChat("account-a", GROUP))

        TranslationPreferences(context).selectProvider(TranslationProvider.PERFECT_OFFLINE_TRANSLATOR)
        assertEquals(TranslationChoice(true, "mr"), state.translationChoiceForChat("account-a", GROUP))
        assertEquals(ResolvedSetting("mr", SettingSource.Factory, null), state.chat(ownerA).target)
    }

    /** A saved code outside the catalog, or a malformed one, pauses translation instead of substituting. */
    @Test
    fun unusableTargetsPauseInsteadOfSubstituting() {
        val state = appState()
        state.save(SettingScope.Device, enabled = true)
        main.edit().putString(storedKey(SettingScope.Account(ownerA)), "xx").commit()
        val reloaded = appState()
        assertEquals(TranslationChoice(true, null), reloaded.translationChoiceForChat("account-a", GROUP))
        assertEquals("xx", reloaded.translationSettings(SettingScope.Account(ownerA)).target.explicitValue)
        reloaded.save(SettingScope.Chat(ownerA, GROUP), target = "sk")
        assertEquals(TranslationChoice(true, "sk"), reloaded.translationChoiceForChat("account-a", GROUP))
    }

    /** Writes accept only catalog targets: display tags, unknown codes and into-English-only languages fail. */
    @Test
    fun writesRejectCodesOutsideTheCatalogTargets() {
        val state = appState()
        for (code in listOf("zh-Hant", "xx", "nn", "")) {
            assertThrows(IllegalArgumentException::class.java) {
                state.updateTranslationTarget(SettingScope.Device, code)
            }
        }
        assertNull(state.translationSettings().target.explicitValue)
    }

    /** Until the import commits, legacy choices still apply; afterwards the same values come from the store. */
    @Test
    fun legacyChoicesApplyUntilImportedAndTheComposerLanguageStays() =
        runBlocking {
            legacy
                .edit()
                .putInt("privacy_notice_version", 1)
                .putBoolean("global", true)
                .putString("target", "de")
                .putString(chatKey("account-a"), "OFF")
                .putString(chatKey("account-a") + ":target", "fr")
                .putString(chatKey("account-a") + ":outgoing", "es")
                .commit()
            val state = appState()
            val before = state.translationSettings(SettingScope.Chat(ownerA, GROUP))
            assertEquals(ResolvedSetting(false, SettingSource.Chat, false), before.enabled)
            assertEquals(ResolvedSetting("fr", SettingSource.Chat, "fr"), before.target)
            assertEquals(TranslationChoice(true, "de"), state.translationChoiceForChat("account-b", GROUP))

            state.migrateScopedSettings().getOrThrow()

            assertEquals(setOf("privacy_notice_version", chatKey("account-a") + ":outgoing"), legacy.all.keys)
            assertEquals(before, appState().translationSettings(SettingScope.Chat(ownerA, GROUP)))
            assertEquals(TranslationChoice(true, "de"), state.translationChoiceForChat("account-b", GROUP))
        }

    /** A reader that began before import still sees the chat's Off after the legacy file retires its key. */
    @Test
    fun preImportSnapshotKeepsChatOptOutAfterRetirement() =
        runBlocking {
            legacy
                .edit()
                .putInt("privacy_notice_version", 1)
                .putString(chatKey("account-a"), "OFF")
                .commit()
            val deviceKey =
                checkNotNull(ScopedPreferenceKey.encode(SettingScope.Device, TRANSLATION_ENABLED_SETTING.id))
            main.edit().putString(deviceKey, TRANSLATION_ENABLED_SETTING.codec.encode(true)).commit()
            val state = appState()
            val beforeImport = Snapshot.takeSnapshot()
            try {
                state.migrateScopedSettings().getOrThrow()

                assertFalse(legacy.contains(chatKey("account-a")))
                assertTrue(state.translationChoiceForChat("account-a", OTHER_GROUP).enabled)
                assertFalse(beforeImport.enter { state.translationChoiceForChat("account-a", GROUP).enabled })
                assertFalse(state.translationChoiceForChat("account-a", GROUP).enabled)
            } finally {
                beforeImport.dispose()
            }
        }

    /** A shared legacy record still serves a claimant that appeared between the canonical commit and retirement. */
    @Test
    fun retirementWaitsForAClaimantOutsideTheOriginalImport() =
        runBlocking {
            val key = chatKey(ownerA.label)
            val migration = TranslationLegacyImport.migration
            val claimant = ownerA.copy(accountIdHex = ownerB.accountIdHex)
            val marker = checkNotNull(ScopedPreferenceKey.encode(SettingScope.Account(ownerA), migration.markerId))
            main.edit().putString(marker, "1").commit()
            legacy
                .edit()
                .putInt("privacy_notice_version", 1)
                .putString(key, "OFF")
                .commit()
            val store = appState().scopedSettings
            val live = listOf(ownerA, claimant)

            store.migrate(migration, listOf(ownerA), legacy) { ScopedSettingsOwners(live) }.getOrThrow()

            assertTrue(legacy.contains(key))
            assertNull(store.explicit(TRANSLATION_ENABLED_SETTING, SettingScope.Chat(ownerA, GROUP)))

            store.migrate(migration, live, legacy).getOrThrow()

            assertFalse(legacy.contains(key))
            assertEquals(false, store.explicit(TRANSLATION_ENABLED_SETTING, SettingScope.Chat(claimant, GROUP)))
        }

    /** Account cleanup refreshes an unimported fallback when only the separate file had data for that label. */
    @Test
    fun accountCleanupRefreshesUnimportedTranslationChoices() =
        runBlocking {
            legacy
                .edit()
                .putInt("privacy_notice_version", 1)
                .putString(chatKey("account-a"), "ON")
                .commit()
            val state = appState()
            assertTrue(state.translationChoiceForChat("account-a", GROUP).enabled)

            state.removeScopedSettings(AccountResidueMatch.departing(ownerA.label, ownerA.accountIdHex)).getOrThrow()

            assertFalse(state.translationChoiceForChat("account-a", GROUP).enabled)
        }

    /** A failed write to the legacy file keeps the confirmed wipe pending until it can retire the old choices. */
    @Test
    fun failedLegacyCleanupBlocksReuseOfTheWipedAccountLabel() =
        runBlocking {
            val oldKey = chatKey(ownerA.label)
            val survivingKey = chatKey(ownerB.label)
            legacy
                .edit()
                .putInt("privacy_notice_version", 1)
                .putString(oldKey, "ON")
                .putString(survivingKey, "ON")
                .commit()
            var fail = true
            val failing = FailingScopedCommits(legacy) { fail }
            val wrapped = contextWithLegacyPreferences(failing)
            val state = appState(wrapped)
            val journal = state.accountWipeCleanupJournal()
            assertTrue(journal.record(AccountWipeCleanup(ownerA.label, ownerA.accountIdHex, removed = true)))

            assertFalse(state.clearWipedDrafts(ownerA.label, reportFailure = false))
            assertTrue(journal.hasRecord(ownerA.label))
            assertTrue(legacy.contains(oldKey))

            fail = false
            val reopened = appState(wrapped)
            assertTrue(reopened.clearWipedDrafts(ownerA.label, reportFailure = false))
            assertFalse(journal.hasRecord(ownerA.label))
            assertFalse(legacy.contains(oldKey))
            assertTrue(legacy.contains(survivingKey))
            assertFalse(reopened.translationChoiceForChat(ownerA.label, GROUP).enabled)
            assertTrue(reopened.translationChoiceForChat(ownerB.label, GROUP).enabled)
        }

    /** A disposable legacy key can wait for cleanup while the canonical device choice is changed to Off. */
    @Test
    fun failedLegacyRetirementStillLetsTheUserTurnTranslationOff() =
        runBlocking {
            legacy
                .edit()
                .putInt("privacy_notice_version", 1)
                .putBoolean("global", true)
                .commit()
            var fail = true
            val state = appState(contextWithLegacyPreferences(FailingScopedCommits(legacy) { fail }))
            assertTrue(state.translationSettings().enabled.value)

            state.saveSetting(TRANSLATION_ENABLED_SETTING, SettingScope.Device, false).getOrThrow()

            assertFalse(state.translationSettings().enabled.value)
            assertTrue(legacy.contains("global"))

            fail = false
            state.migrateScopedSettings().getOrThrow()
            assertFalse(legacy.contains("global"))
            assertFalse(state.translationSettings().enabled.value)
        }

    /** Opt-ins saved before the provider notice import as Off; their languages survive. */
    @Test
    fun preNoticeOptInsImportAsOff() =
        runBlocking {
            legacy
                .edit()
                .putBoolean("global", true)
                .putString("target", "es")
                .putString(chatKey("account-a"), "ON")
                .commit()
            val state = appState()
            TranslationPreferences(context)
            assertEquals(TranslationChoice(false, "es"), state.translationChoiceForChat("account-a", GROUP))
            state.migrateScopedSettings().getOrThrow()
            assertEquals(ResolvedSetting(false, SettingSource.Chat, false), state.chat(ownerA).enabled)
            assertEquals(ResolvedSetting(false, SettingSource.Device, false), state.translationSettings().enabled)
            assertEquals("es", state.translationSettings().target.value)
        }

    /** Group IDs differing only by case become one chat: Off wins, and the lowercase record's language wins. */
    @Test
    fun caseVariantsMergeDeterministically() =
        runBlocking {
            legacy
                .edit()
                .putInt("privacy_notice_version", 1)
                .putString(chatKey("account-a", GROUP.uppercase()), "OFF")
                .putString(chatKey("account-a"), "ON")
                .putString(chatKey("account-a", GROUP.uppercase()) + ":target", "fr")
                .putString(chatKey("account-a") + ":target", "de")
                .commit()
            val state = appState()
            state.migrateScopedSettings().getOrThrow()
            assertEquals(TranslationChoice(false, "de"), state.translationChoiceForChat("account-a", GROUP))
            assertTrue(legacy.all.keys.none { it.startsWith(TRANSLATION_CHAT_KEY_PREFIX) })
        }

    /** A malformed language imports as unusable and its record stays; a malformed switch never enabled anything. */
    @Test
    fun malformedRecordsPauseAndStay() =
        runBlocking {
            legacy
                .edit()
                .putInt("privacy_notice_version", 1)
                .putString("global", "yes")
                .putInt(chatKey("account-a") + ":target", 7)
                .commit()
            val state = appState()
            state.migrateScopedSettings().getOrThrow()
            assertEquals(ResolvedSetting(false, SettingSource.Factory, null), state.translationSettings().enabled)
            assertEquals("", state.chat(ownerA).target.explicitValue)
            assertTrue(legacy.contains("global"))
            assertTrue(legacy.contains(chatKey("account-a") + ":target"))
        }

    /** A finished import never runs again; a legacy key that reappears is only retired. */
    @Test
    fun importedScopesNeverImportAgainAndStaleKeysAreRetired() =
        runBlocking {
            legacy
                .edit()
                .putInt("privacy_notice_version", 1)
                .putBoolean("global", true)
                .commit()
            val state = appState()
            state.migrateScopedSettings().getOrThrow()
            legacy.edit().putBoolean("global", false).commit()

            state.migrateScopedSettings().getOrThrow()

            assertFalse(legacy.contains("global"))
            assertEquals(ResolvedSetting(true, SettingSource.Device, true), state.translationSettings().enabled)
        }

    /** Deleting a chat removes its values and every legacy key, the composer language included; others stay. */
    @Test
    fun chatRemovalRemovesItsValuesAndLegacyKeys() =
        runBlocking {
            legacy
                .edit()
                .putInt("privacy_notice_version", 1)
                .putString(chatKey("account-a"), "ON")
                .putString(chatKey("account-a") + ":target", "fr")
                .putString(chatKey("account-a") + ":outgoing", "es")
                .putString(chatKey("account-b"), "ON")
                .commit()
            val state = appState()

            state.removeChatSettings("account-a", GROUP).getOrThrow()
            state.migrateScopedSettings().getOrThrow()

            assertTrue(legacy.all.keys.none { it.startsWith(chatKey("account-a")) })
            assertEquals(ResolvedSetting(false, SettingSource.Factory, null), state.chat(ownerA).enabled)
            assertEquals(ResolvedSetting(true, SettingSource.Chat, true), state.chat(ownerB).enabled)
        }

    /** A chat upgrade keeps the successor's pending Off and carries the predecessor's pending language. */
    @Test
    fun chatUpgradeImportsPendingChoicesBeforeTheMove() =
        runBlocking {
            legacy
                .edit()
                .putInt("privacy_notice_version", 1)
                .putString(chatKey("account-a", OTHER_GROUP), "OFF")
                .putString(chatKey("account-a") + ":target", "fr")
                .commit()
            val state = appState()
            state.save(SettingScope.Chat(ownerA, GROUP), enabled = true)

            state.moveChatSettings(ChatUpgradeOwner("account-a", "aa", 0), GROUP, OTHER_GROUP) { true }.getOrThrow()

            val successor = state.translationSettings(SettingScope.Chat(ownerA, OTHER_GROUP))
            assertEquals(ResolvedSetting(false, SettingSource.Chat, false), successor.enabled)
            assertEquals(ResolvedSetting("fr", SettingSource.Chat, "fr"), successor.target)
        }

    /** A save for an account that has left the account list writes nothing for it. */
    @Test
    fun saveForDepartedAccountIsDropped() {
        val state = appState()
        val departed = SettingOwner("account-c", "cc")
        state.save(SettingScope.Chat(departed, GROUP), enabled = true, target = "de")
        assertEquals(0, state.scopedSettings.overrideCount(departed, TRANSLATION_KEYS))
    }

    /** The account row counts chats that customize either the switch or the language once each. */
    @Test
    fun overrideCountCombinesSwitchAndLanguage() {
        val state = appState()
        state.save(SettingScope.Chat(ownerA, GROUP), enabled = true, target = "de")
        state.save(SettingScope.Chat(ownerA, OTHER_GROUP), target = "fr")
        state.save(SettingScope.Chat(ownerB, GROUP), enabled = false)
        assertEquals(2, state.scopedSettings.overrideCount(ownerA, TRANSLATION_KEYS))
    }

    /** A context whose `translation_choices` file is [preferences], so a test can fail its writes. */
    private fun contextWithLegacyPreferences(preferences: SharedPreferences): Context =
        object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this

            override fun getSharedPreferences(
                name: String,
                mode: Int,
            ) = if (name == TRANSLATION_PREFERENCES_NAME) preferences else super.getSharedPreferences(name, mode)
        }

    /** An app state with two loaded accounts, `account-a` active, reading preferences through [appContext]. */
    private fun appState(appContext: Context = context) =
        WhiteNoiseAppState(
            context = appContext,
            draftStore = DraftStore(UiOtherFixtures.NoDrafts),
            accountIdHexResolver = { if (it == "account-b") "bb" else "aa" },
            accounts = listOf(UiOtherFixtures.account("account-a", "aa"), UiOtherFixtures.account("account-b", "bb")),
            activeAccountRef = "account-a",
            profileReader = { null },
        )

    /** The translation settings [owner] resolves for chat [GROUP]. */
    private fun WhiteNoiseAppState.chat(owner: SettingOwner) = translationSettings(SettingScope.Chat(owner, GROUP))

    /** Saves whichever of [enabled] and [target] is given at [scope], failing the test if a save fails. */
    private fun WhiteNoiseAppState.save(
        scope: SettingScope,
        enabled: Boolean? = null,
        target: String? = null,
    ) = runBlocking {
        enabled?.let { saveSetting(TRANSLATION_ENABLED_SETTING, scope, it).getOrThrow() }
        target?.let { saveSetting(TRANSLATION_TARGET_SETTING, scope, it).getOrThrow() }
    }

    /** The stored `ss1:` key of the target language at [scope]. */
    private fun storedKey(scope: SettingScope): String {
        val key = ScopedPreferenceKey.encode(scope, TRANSLATION_TARGET_SETTING.id)
        return checkNotNull(key)
    }

    /** The legacy `translation_choices` key of chat [group] under account [label]. */
    private fun chatKey(
        label: String,
        group: String = GROUP,
    ) = "$TRANSLATION_CHAT_KEY_PREFIX${label.length}:$label:$group"

    private companion object {
        const val GROUP = "ab12"
        const val OTHER_GROUP = "cd34"
        val TRANSLATION_KEYS = setOf(TRANSLATION_ENABLED_SETTING, TRANSLATION_TARGET_SETTING)
    }
}
