package dev.ipf.whitenoise.android.translation

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.ScopedPreferenceKey
import dev.ipf.whitenoise.android.state.ScopedSettingEditRequest
import dev.ipf.whitenoise.android.state.ScopedSettingSpec
import dev.ipf.whitenoise.android.state.SettingLevel
import dev.ipf.whitenoise.android.state.SettingOwner
import dev.ipf.whitenoise.android.state.SettingScope
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.awaitSavedSettingUi
import dev.ipf.whitenoise.android.state.saveSetting
import dev.ipf.whitenoise.android.state.settingChatParent
import dev.ipf.whitenoise.android.state.settingForChat
import dev.ipf.whitenoise.android.state.updateSettingInChat
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.settings.ScopedSettingPicker
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsList
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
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
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w400dp-h1000dp-mdpi")
class TranslationSettingsWarningTest {
    @get:Rule val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val chat = SettingScope.Chat(SettingOwner(ACCOUNT, "aa"), GROUP)

    /** Starts every test from empty scoped and legacy preferences. */
    @Before
    fun clearPreferences() {
        context
            .getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        context
            .getSharedPreferences(TRANSLATION_PREFERENCES_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    /** Automatic translation stays off until switched on beside the provider warning. */
    @Test
    fun automaticTranslationRequiresANewChoiceBesideTheWarning() {
        val state = appState()
        state.save(SettingScope.Device, enabled = false, target = "es")
        composeRule.setContent { WhiteNoiseTheme { TranslationGlobalSettingsContent(state) } }
        composeRule.onNodeWithText(context.getString(R.string.translation_privacy_warning)).assertIsDisplayed()
        composeRule
            .onNodeWithTag("translation.automatic")
            .assertIsOff()
            .performClick()
        awaitSaved { state.translationSettings().enabled.explicitValue == true }
        composeRule.awaitSavedSettingUi(hasTestTag("translation.automatic") and isOn())
    }

    /** Switching apps requires fresh confirmation and preserves the saved language even if Perfect cannot use it. */
    @Test
    fun perfectRequiresExplicitConfirmationAndPreservesAnUnsupportedSavedTarget() {
        val preferences = TranslationPreferences(context)
        preferences.acceptProviderNotice()
        val state = appState()
        state.save(SettingScope.Device, enabled = true, target = "be")
        composeRule.setContent { WhiteNoiseTheme { TranslationGlobalSettingsContent(state) } }
        val link = composeRule.onNodeWithTag("translation.provider")
        val perfectChoice = composeRule.onNodeWithTag("translation.provider_choice.perfect_offline_translator")
        link.assert(hasText("Offline Translator")).performClick()
        composeRule.onNodeWithText(context.getString(R.string.translation_provider_question)).assertIsDisplayed()
        perfectChoice.performClick()
        composeRule.onNodeWithTag("confirmation.cancel").performClick()
        link.assert(hasText(context.getString(R.string.translation_provider_offline)))
        assertEquals(TranslationProvider.OFFLINE_TRANSLATOR, preferences.provider())

        link.performClick()
        perfectChoice.performClick()
        composeRule.onNodeWithText(context.getString(R.string.translation_perfect_switch_warning)).assertIsDisplayed()
        assertEquals(TranslationProvider.OFFLINE_TRANSLATOR, preferences.provider())
        composeRule.onNodeWithTag("translation.provider_switch").performClick()
        link.assert(hasText("Perfect Offline Translator"))
        composeRule.onNodeWithText(context.getString(R.string.translation_perfect_privacy_warning)).assertIsDisplayed()
        assertEquals(TranslationProvider.PERFECT_OFFLINE_TRANSLATOR, TranslationPreferences(context).provider())
        assertEquals(TranslationChoice(true, "be"), state.translationSettings().choice)
        composeRule.onNodeWithTag("translation.target_recovery").assertIsDisplayed()
        composeRule.onNodeWithTag("translation.engine").assertDoesNotExist()
        link.performClick()
        perfectChoice
            .assertIsSelected()
            .assert(hasText(context.getString(R.string.translation_provider_perfect)))
            .assertHasNoClickAction()
        composeRule
            .onNodeWithTag("translation.engine")
            .assert(hasText(context.getString(R.string.translation_setup_install)))
            .assert(hasContentDescription(context.getString(R.string.translation_install_perfect)))
            .performClick()
        perfectChoice.assertIsSelected()
        composeRule.onNodeWithTag("translation.provider_switch").assertDoesNotExist()
        assertEquals(TranslationProvider.PERFECT_OFFLINE_TRANSLATOR, preferences.provider())
        composeRule.onNodeWithText(context.getString(R.string.cancel)).performClick()
        globalTarget().performClick()
        searchLanguages("Belarusian")
        composeRule.onNode(languageRow("Belarusian")).assertDoesNotExist()
        searchLanguages("Slovak")
        composeRule.onNode(languageRow("Slovak")).assertIsDisplayed()
    }

    /** The chat opt-in shows the same provider warning before enabling automatic translation. */
    @Test
    fun chatOptInAlsoShowsTheProviderWarning() {
        val state = appState()
        state.save(SettingScope.Device, enabled = false, target = "en")
        state.save(chat, enabled = false)
        composeRule.setContent { WhiteNoiseTheme { ChatPicker(state, TRANSLATION_ENABLED) } }
        composeRule.onNodeWithText(context.getString(R.string.translation_privacy_warning)).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.setting_on)).performClick()
        awaitSaved { state.translationChoiceForChat(ACCOUNT, GROUP).enabled }
    }

    /**
     * The privacy warning precedes On even in the compact chat picker at double text size. The choices scroll in a
     * small viewport there, so this checks order only and the test above covers the save.
     */
    @Test
    @Config(qualifiers = "en-w320dp-h568dp-mdpi")
    fun chatPickerShowsTheProviderWarningBeforeOnAtDoubleTextSize() {
        val state = appState()
        state.save(SettingScope.Device, enabled = false, target = "en")
        state.save(chat, enabled = false)
        composeRule.setContent { WhiteNoiseTheme(fontScale = 2f) { ChatPicker(state, TRANSLATION_ENABLED) } }
        val warning = composeRule.onNodeWithText(context.getString(R.string.translation_privacy_warning))
        val on = composeRule.onNodeWithText(context.getString(R.string.setting_on))
        warning.assertIsDisplayed()
        assertTrue(warning.getUnclippedBoundsInRoot().bottom <= on.getUnclippedBoundsInRoot().top)
    }

    /** Default names the value it follows, and choosing it clears the chat's own choice. */
    @Test
    fun chatDefaultNamesTheInheritedValueAndClearsTheChoice() {
        val state = appState()
        state.save(SettingScope.Account(chat.owner), enabled = true, target = "de")
        state.save(chat, enabled = false)
        composeRule.setContent { WhiteNoiseTheme { ChatPicker(state, TRANSLATION_ENABLED) } }
        val onLabel = context.getString(R.string.setting_on)
        val defaultLabel = context.getString(R.string.setting_use_account_default)
        composeRule.onNode(hasText(defaultLabel) and hasText(onLabel)).performClick()
        awaitSaved { state.translationSettings(chat).enabled.explicitValue == null }
        assertTrue(state.translationChoiceForChat(ACCOUNT, GROUP).enabled)
    }

    /** The combined page saves mode and language separately, returning from language search after a choice. */
    @Test
    fun scopedTranslationKeepsItsPageOpenAfterChangingModeAndLanguage() {
        val state = appState()
        state.save(SettingScope.Account(chat.owner), enabled = false, target = "de")
        state.save(chat, target = "fr")
        composeRule.setContent {
            WhiteNoiseTheme {
                ScopedTranslationSettingsPage(
                    mode = chatRequest(state, TRANSLATION_ENABLED, onDismiss = {}),
                    language = chatRequest(state, TRANSLATION_TARGET, onDismiss = {}),
                    languageTag = "scoped.translation.target",
                    onDismiss = {},
                )
            }
        }
        composeRule.onNodeWithText(context.getString(R.string.translation_privacy_warning)).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.setting_on)).performClick()
        awaitSaved { state.translationSettings(chat).enabled.explicitValue == true }
        composeRule.onNodeWithTag("scoped.translation.target").performScrollTo().performClick()
        searchLanguages("Slovak")
        composeRule.onNode(languageRow("Slovak")).performClick()
        awaitSaved { state.translationSettings(chat).target.explicitValue == "sk" }
        composeRule.onNodeWithTag("translation.language.search").assertDoesNotExist()
        composeRule.onNodeWithTag("scoped.translation.target").assert(hasText("Slovak"))
        assertTrue(state.translationChoiceForChat(ACCOUNT, GROUP).enabled)
    }

    /** The chat's language page pins Default above search, naming the account's language, and marks the chat's own. */
    @Test
    fun chatTargetEditorOffersTheInheritedLanguageFirst() {
        val state = appState()
        state.save(SettingScope.Account(chat.owner), target = "de")
        state.save(chat, target = "fr")
        composeRule.setContent { WhiteNoiseTheme { ChatPicker(state, TRANSLATION_TARGET) } }
        composeRule.onNodeWithTag("translation.language.fr").assertIsSelected()
        composeRule
            .onNodeWithTag("translation.language.default")
            .assertIsDisplayed()
            .assert(hasText(context.getString(R.string.setting_use_account_default)) and hasText("German"))
            .assertIsNotSelected()
            .performClick()
        composeRule.waitForIdle()
        awaitSaved { state.translationSettings(chat).target.explicitValue == null }
        assertEquals("de", state.translationChoiceForChat(ACCOUNT, GROUP).target)
    }

    /** With no language of its own, the chat's page selects the pinned Default, which stays while search filters. */
    @Test
    fun chatTargetEditorSelectsThePinnedDefaultWhenTheChatHasNoLanguage() {
        val state = appState()
        state.save(SettingScope.Account(chat.owner), target = "de")
        composeRule.setContent { WhiteNoiseTheme { ChatPicker(state, TRANSLATION_TARGET) } }
        composeRule.onNodeWithTag("translation.language.default").assertIsSelected()
        searchLanguages("Slovak")
        composeRule.onNodeWithTag("translation.language.de").assertDoesNotExist()
        composeRule.onNodeWithTag("translation.language.default").assertIsDisplayed().assertIsSelected()
    }

    /** An inherited source-only language such as Nynorsk pauses translation, so Default asks for a language. */
    @Test
    fun chatTargetDefaultAsksForALanguageWhenItInheritsASourceOnlyCode() {
        storeRaw(SettingScope.Account(chat.owner), "nn")
        val state = appState()
        composeRule.setContent { WhiteNoiseTheme { ChatPicker(state, TRANSLATION_TARGET) } }
        val choose = context.getString(R.string.translation_choose_language)
        composeRule
            .onNodeWithTag("translation.language.default")
            .assert(hasText(context.getString(R.string.setting_use_account_default)) and hasText(choose))
        composeRule.onNode(hasText("Norwegian Nynorsk", substring = true)).assertDoesNotExist()
    }

    /** An inherited language unsupported by the selected app needs a new choice at either scope. */
    @Test
    fun scopedSummariesAskForALanguageWhenTheSelectedAppCannotUseTheSavedTarget() {
        TranslationPreferences(context).selectProvider(TranslationProvider.PERFECT_OFFLINE_TRANSLATOR)
        val state = appState()
        val account = SettingScope.Account(chat.owner)
        state.save(SettingScope.Device, enabled = true, target = "be")
        composeRule.setContent {
            WhiteNoiseTheme {
                SettingsGroup {
                    listOf(account, chat).forEachIndexed { index, scope ->
                        row("scope-$index") { rowContext ->
                            val settings = state.translationSettings(scope)
                            ScopedTranslationSettingsLink(
                                context = rowContext,
                                automatic = settings.enabled,
                                target = settings.target,
                                tag = "summary.$index",
                                onOpen = {},
                            )
                        }
                    }
                }
            }
        }
        val chooseLanguage = context.getString(R.string.translation_choose_language)
        composeRule.onNodeWithTag("summary.0").assert(hasText(chooseLanguage))
        composeRule.onNodeWithTag("summary.1").assert(hasText(chooseLanguage))
        assertEquals("be", state.translationSettings().target.explicitValue)
    }

    /** A chat whose language left the catalog shows the device screen's recovery beside the engine action. */
    @Test
    fun chatSettingsFooterShowsRecoveryAndTheEngineAction() {
        storeRaw(chat, "zh-Hant")
        val state = appState()
        composeRule.setContent {
            WhiteNoiseTheme {
                ScopedTranslationSettingsFooter(state.settingForChat(TRANSLATION_TARGET.key, GROUP, ACCOUNT).value)
            }
        }
        composeRule.onNodeWithTag("translation.target_recovery").assertIsDisplayed()
        composeRule.onNodeWithTag("translation.engine").assertIsDisplayed()
        state.save(chat, target = "fr")
        composeRule.onNodeWithTag("translation.target_recovery").assertDoesNotExist()
        composeRule.onNodeWithTag("translation.engine").assertIsDisplayed()
    }

    /** A chat's unsupported saved target selects no language, and choosing Slovak saves `sk` for that chat only. */
    @Test
    fun chatTargetEditorReplacesAnUnsupportedChoiceWithSlovak() {
        storeRaw(chat, "zh-Hant")
        val state = appState()
        state.save(SettingScope.Device, enabled = true, target = "de")
        assertEquals(TranslationChoice(true, null), state.translationChoiceForChat(ACCOUNT, GROUP))
        composeRule.setContent { WhiteNoiseTheme { ChatPicker(state, TRANSLATION_TARGET) } }
        composeRule.onNodeWithTag("translation.language.default").assertIsNotSelected()
        chooseLanguage("Slovak")
        awaitSaved { state.translationChoiceForChat(ACCOUNT, GROUP) == TranslationChoice(true, "sk") }
        assertEquals(TranslationChoice(true, "de"), state.translationChoiceForChat(ACCOUNT, "cd34"))
    }

    /** Only the currently selected package, and a change of selection, discard the owner's work. */
    @Test
    fun inactiveProviderPackageChangesDoNotResetTheExistingTranslationOwner() {
        val preferences = TranslationPreferences(context)
        val legacy = TranslationProvider.OFFLINE_TRANSLATOR
        val perfect = TranslationProvider.PERFECT_OFFLINE_TRANSLATOR
        var resets = 0
        composeRule.setContent { TranslationOwnerResetEffect(Unit, onReset = { resets++ }) }
        val initial = composeRule.runOnIdle { resets }
        packageChanged(perfect)
        composeRule.runOnIdle { assertEquals(initial, resets) }
        packageChanged(legacy)
        composeRule.runOnIdle { assertEquals(initial + 1, resets) }
        composeRule.runOnIdle { preferences.selectProvider(perfect) }
        composeRule.runOnIdle { assertEquals(initial + 2, resets) }
        packageChanged(legacy)
        composeRule.runOnIdle { assertEquals(initial + 2, resets) }
        packageChanged(perfect)
        composeRule.runOnIdle { assertEquals(initial + 3, resets) }
    }

    private fun packageChanged(provider: TranslationProvider) {
        val packageUri = Uri.fromParts("package", provider.packageName, null)
        context.sendBroadcast(Intent(Intent.ACTION_PACKAGE_CHANGED, packageUri))
    }

    /** At double font size the engine route and automatic switch remain reachable by scrolling. */
    @Test
    fun largeTextSettingsCanScrollToTheEngineAndAutomaticControls() {
        val state = appState()
        state.save(SettingScope.Device, enabled = false, target = "es")
        composeRule.setContent {
            WhiteNoiseTheme(fontScale = 2f) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    Box(Modifier.size(360.dp, 650.dp)) {
                        SettingsList { item { TranslationGlobalSettingsContent(state) } }
                    }
                }
            }
        }
        composeRule.onNodeWithTag("translation.provider").performScrollTo().performClick()
        composeRule
            .onNodeWithTag("translation.engine")
            .assertIsDisplayed()
            .assert(hasContentDescription(context.getString(R.string.translation_install_engine)))
        composeRule.onNodeWithText("Cancel").performClick()
        composeRule
            .onNodeWithTag("translation.automatic")
            .performScrollTo()
            .assertIsOff()
            .performClick()
        awaitSaved { state.translationSettings().enabled.value }
        composeRule.awaitSavedSettingUi(hasTestTag("translation.automatic") and isOn())
    }

    /** The device target picker offers Slovak and saves the engine's own `sk` code. */
    @Test
    fun globalTargetPickerOffersSlovakAndSavesItsEngineCode() {
        val state = appState()
        state.save(SettingScope.Device, enabled = true, target = "es")
        composeRule.setContent { WhiteNoiseTheme { TranslationGlobalSettingsContent(state) } }
        globalTarget().assert(hasText("Spanish")).performClick()
        chooseLanguage("Slovak")
        awaitSaved { state.translationSettings().choice == TranslationChoice(true, "sk") }
        composeRule.awaitSavedSettingUi(hasTestTag("translation.target") and hasText("Slovak"))
    }

    /** An unsupported saved device target shows recovery, not English, until a catalog language replaces it. */
    @Test
    fun unsupportedGlobalTargetAsksForANewLanguage() {
        storeRaw(SettingScope.Device, "xx")
        val state = appState()
        composeRule.setContent { WhiteNoiseTheme { TranslationGlobalSettingsContent(state) } }
        composeRule.onNodeWithTag("translation.target_recovery").assertIsDisplayed()
        globalTarget().assert(hasText("English").not())
        globalTarget().assert(hasText("Choose a language")).performClick()
        chooseLanguage("Chinese (Traditional)")
        awaitSaved { state.translationSettings().target.value == "zh_hant" }
        composeRule.awaitSavedSettingUi(hasTestTag("translation.target_recovery"), present = false)
    }

    /** Target pickers omit into-English-only languages and label Chinese and Norwegian variants distinctly. */
    @Test
    fun targetPickerListsOnlyTargetsWithDistinctVariantLabels() {
        val state = appState()
        state.save(SettingScope.Device, enabled = false, target = "en")
        composeRule.setContent { WhiteNoiseTheme { TranslationGlobalSettingsContent(state) } }
        globalTarget().assert(hasText("English")).performClick()
        for (label in listOf("Chinese (Simplified)", "Chinese (Traditional)", "Norwegian", "Norwegian Bokmål")) {
            searchLanguages(label)
            composeRule.onNode(languageRow(label)).assertIsDisplayed()
        }
        for (addedTarget in listOf("Afrikaans", "Belarusian", "Marathi", "Urdu")) {
            searchLanguages(addedTarget)
            composeRule.onNode(languageRow(addedTarget)).assertIsDisplayed()
        }
        searchLanguages("Norwegian Nynorsk")
        composeRule.onNode(languageRow("Norwegian Nynorsk")).assertDoesNotExist()
    }

    /** The menu's Translate sends nothing until the shared provider notice is accepted, then never asks again. */
    @Test
    fun messageTranslateAsksForTheProviderNoticeOnce() {
        val preferences = TranslationPreferences(context)
        var translated = 0
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                    MessageTranslationNotice(
                        onAccept = {
                            preferences.acceptProviderNotice()
                            translated += 1
                        },
                        onDismiss = {},
                    )
                }
            }
        }
        composeRule.mainClock.advanceTimeBy(400)
        assertFalse(preferences.providerNoticeAccepted())
        composeRule.onNodeWithText(context.getString(R.string.translation_privacy_warning)).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.accept)).performClick()
        composeRule.runOnIdle {
            assertTrue(preferences.providerNoticeAccepted())
            assertEquals(1, translated)
        }
        composeRule.mainClock.advanceTimeBy(400)
        composeRule.runOnIdle {
            assertTrue(preferences.providerNoticeAccepted())
            assertEquals(1, translated)
        }
        composeRule.mainClock.advanceTimeBy(800)
        composeRule.runOnIdle {
            assertTrue(preferences.providerNoticeAccepted())
            assertEquals(1, translated)
        }
        val actionMenu =
            appModuleSource(
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/messages/MessageBubbleActionMenu.kt",
            )
        val menuTranslate = actionMenu.substringAfter("onTranslate = {").substringBefore("},\n")
        assertTrue(menuTranslate, "providerNoticeAccepted() == true" in menuTranslate)
        assertTrue(menuTranslate, "translationNoticeOpen.value = true" in menuTranslate)
    }

    /** The picker list is lazy, so narrow it with search before addressing a language by label. */
    private fun searchLanguages(query: String) {
        composeRule.onNodeWithTag("translation.language.search").performTextReplacement(query)
        composeRule.waitForIdle()
    }

    private fun chooseLanguage(label: String) {
        searchLanguages(label)
        composeRule.onNode(languageRow(label)).performClick()
        composeRule.waitForIdle()
    }

    /** Matches a language row, not the search field that echoes the same text. */
    private fun languageRow(label: String) = hasText(label) and !hasSetTextAction()

    /** The device settings target-language link row, whose value names the current target. */
    private fun globalTarget() = composeRule.onNodeWithTag("translation.target")

    /** Saves commit on the IO dispatcher and the UI follows the committed value, so wait for [saved] first. */
    private fun awaitSaved(saved: () -> Boolean) =
        composeRule.waitUntil(timeoutMillis = 5_000) {
            ShadowLooper.idleMainLooper()
            saved()
        }

    /** [spec]'s shared picker for chat [GROUP] of [ACCOUNT], open until dismissed, as Chat settings shows it. */
    @Composable
    private fun <T : Any> ChatPicker(
        state: WhiteNoiseAppState,
        spec: ScopedSettingSpec<T>,
    ) {
        var open by remember { mutableStateOf(true) }
        if (!open) return
        ScopedSettingPicker(spec, chatRequest(state, spec) { open = false })
    }

    private fun <T : Any> chatRequest(
        state: WhiteNoiseAppState,
        spec: ScopedSettingSpec<T>,
        onDismiss: () -> Unit,
    ) = ScopedSettingEditRequest(
        explicit = state.settingForChat(spec.key, GROUP, ACCOUNT).explicitValue,
        parent = state.settingChatParent(spec.key, ACCOUNT),
        onDismiss = onDismiss,
        onSelect = { state.updateSettingInChat(spec.key, GROUP, it, ACCOUNT) },
        level = SettingLevel.Chat,
    )

    /** Creates the picker state with one loaded account. */
    private fun appState() =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(UiOtherFixtures.NoDrafts),
            accountIdHexResolver = { "aa" },
            accounts = listOf(UiOtherFixtures.account(ACCOUNT, "aa")),
            activeAccountRef = ACCOUNT,
            profileReader = { null },
        )

    /** Waits for each setup value to be committed before opening a picker. */
    private fun WhiteNoiseAppState.save(
        scope: SettingScope,
        enabled: Boolean? = null,
        target: String? = null,
    ) = runBlocking {
        enabled?.let { saveSetting(TRANSLATION_ENABLED_SETTING, scope, it).getOrThrow() }
        target?.let { saveSetting(TRANSLATION_TARGET_SETTING, scope, it).getOrThrow() }
    }

    /** Stores a target code the pickers can no longer save, as an older version or catalog might have. */
    private fun storeRaw(
        scope: SettingScope,
        target: String,
    ) {
        val key = checkNotNull(ScopedPreferenceKey.encode(scope, TRANSLATION_TARGET_SETTING.id))
        context
            .getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
            .edit()
            .putString(key, target)
            .commit()
    }

    private companion object {
        const val ACCOUNT = "account-a"
        const val GROUP = "ab12"
    }
}
