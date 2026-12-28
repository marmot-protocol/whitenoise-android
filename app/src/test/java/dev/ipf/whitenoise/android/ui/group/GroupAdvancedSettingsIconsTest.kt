package dev.ipf.whitenoise.android.ui.group

import android.content.Context
import android.speech.tts.TextToSpeech
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.AppBlobEndpointFfi
import dev.ipf.marmotkit.AppGroupEncryptedMediaComponentFfi
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.tts.EngineTrust
import dev.ipf.whitenoise.android.audio.tts.TtsEngineInfo
import dev.ipf.whitenoise.android.audio.tts.TtsResolutionResult
import dev.ipf.whitenoise.android.state.AppReadAloud
import dev.ipf.whitenoise.android.state.BUBBLE_COLORS
import dev.ipf.whitenoise.android.state.COMPOSER_TOOLBAR
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.LONG_MESSAGE_COLLAPSE
import dev.ipf.whitenoise.android.state.ScopedSettingSpec
import dev.ipf.whitenoise.android.state.TTS_AUTO_READ
import dev.ipf.whitenoise.android.state.WIDE_GROUP_MESSAGES
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.awaitSavedSettingUi
import dev.ipf.whitenoise.android.translation.TRANSLATION_ENABLED
import dev.ipf.whitenoise.android.translation.TRANSLATION_TARGET
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.settings.ChatDefaultsScreen
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIconKey
import dev.ipf.whitenoise.android.ui.settings.chatDefaultsRowTag
import dev.ipf.whitenoise.android.ui.settings.inlineBooleanSpec
import dev.ipf.whitenoise.android.ui.settings.scopedSettingResetTag
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Chat settings preference sections, their compact labels, and their accessible navigation roles. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class GroupAdvancedSettingsIconsTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val context: Context = ApplicationProvider.getApplicationContext()

    /** Chat preferences show their leading icons in the light theme. */
    @Test fun advancedGroupLight() {
        render()
        capture("group_advanced_icons_light")
    }

    /** Preference sections and their values remain distinct against AMOLED surfaces. */
    @Test fun advancedGroupAmoledDark() {
        render(darkTheme = true, amoled = true)
        capture("group_advanced_icons_amoled_dark")
    }

    /** Longer right-to-left labels can wrap, with the last preference reachable by scrolling. */
    @Test
    @Config(qualifiers = "en-w320dp-h780dp-mdpi")
    fun advancedGroupRtlLargeFont() {
        render(layoutDirection = LayoutDirection.Rtl, fontScale = 2f)
        capture("group_advanced_icons_rtl_large_font_light")
        composeRule.onNodeWithTag(chatSettingRowTag(COMPOSER_TOOLBAR)).performScrollTo().assertIsDisplayed()
    }

    /** Direct boolean preferences are switches and the remaining preference rows are links. */
    @Test
    @Config(qualifiers = "en-w360dp-h1200dp-mdpi")
    fun rowsKeepTheirControlRoles() {
        render()
        val settings = chatScopedSettings(isDm = false)
        val switches = settings.count { it.inlineBooleanSpec != null }
        assertRoleCount(Role.Switch, switches)
        assertRoleCount(Role.Button, OTHER_BUTTON_ROWS + (settings.size - switches))
        composeRule
            .onNodeWithTag(chatSettingRowTag(TRANSLATION_ENABLED))
            .assert(hasText(context.getString(R.string.chat_translation_settings)))
            .assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.StateDescription,
                    context.getString(R.string.setting_inherited_defaults),
                ),
            )
        composeRule.onNodeWithTag(chatSettingRowTag(TRANSLATION_TARGET)).assertDoesNotExist()
    }

    /** Contextual icons identify settings independently of where their values came from. */
    @Test
    @Config(qualifiers = "en-w360dp-h1200dp-mdpi")
    fun inheritedChatRowsKeepTheirLeadingIconsAndStateDescriptions() {
        render()
        val notifications =
            hasAnyDescendant(hasText(context.getString(R.string.notifications))) and
                SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)
        assertLeadingIcon(inPreferences(notifications), R.drawable.ic_settings_notifications)
        assertLeadingIcon(hasTestTag("chat_info.folders"), R.drawable.ic_folder)

        val fromDevice = context.getString(R.string.setting_from_device)
        val switchFromDevice = { setting: ScopedSettingSpec<*> ->
            val onOff = if (setting.key.default() == true) R.string.setting_on else R.string.setting_off
            context.getString(R.string.setting_value_with_detail, context.getString(onOff), fromDevice)
        }
        val inheritedDefaults = context.getString(R.string.setting_inherited_defaults)
        chatScopedSettings(isDm = false).forEach { setting ->
            val row = hasTestTag(chatSettingRowTag(setting))
            val description =
                when {
                    setting == TRANSLATION_ENABLED -> inheritedDefaults
                    setting.inlineBooleanSpec != null -> switchFromDevice(setting)
                    else -> fromDevice
                }
            composeRule
                .onNode(row)
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, description))
            assertLeadingIcon(row, setting.icon)
        }

        composeRule.onNodeWithTag(chatSettingRowTag(TRANSLATION_ENABLED)).performClick()
        assertLeadingIcon(hasTestTag(chatSettingRowTag(TRANSLATION_TARGET)), TRANSLATION_TARGET.icon)
    }

    /** The same row icons identify account defaults and customized switches; each reset button stays inside its row. */
    @Test
    @Config(qualifiers = "en-w360dp-h1200dp-mdpi")
    fun accountRowsKeepTheirLeadingIconsWhenCustomized() {
        val appState = appState()
        composeRule.setContent { WhiteNoiseTheme { ChatDefaultsScreen(appState, onBack = {}) } }
        chatScopedSettings(isDm = false).forEach { setting ->
            assertLeadingIcon(hasTestTag(chatDefaultsRowTag(setting)), setting.icon)
        }

        val switches = listOf(TTS_AUTO_READ, LONG_MESSAGE_COLLAPSE, WIDE_GROUP_MESSAGES)
        val thisAccount = hasText(context.getString(R.string.setting_this_account), substring = true)
        switches.forEach { spec ->
            val row = hasTestTag(chatDefaultsRowTag(spec))
            composeRule.onNode(row).performScrollTo().performClick()
            composeRule.awaitSavedSettingUi(row and thisAccount)
        }
        switches.forEach { spec ->
            val tag = chatDefaultsRowTag(spec)
            assertLeadingIcon(hasTestTag(tag), spec.icon)
            composeRule
                .onNodeWithTag(scopedSettingResetTag(tag))
                .assert(hasAnyAncestor(hasTestTag(tag)))
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        }
    }

    /** Count the actual leading slots and check that their decorative glyph has no spoken label. */
    private fun assertLeadingIcon(
        row: SemanticsMatcher,
        icon: Int,
    ) {
        val descendants = hasAnyAncestor(row)
        val leading = SemanticsMatcher.keyIsDefined(SettingsLeadingIconKey)
        composeRule.onAllNodes(descendants and leading, useUnmergedTree = true).assertCountEquals(1)
        composeRule
            .onNode(descendants and leading, useUnmergedTree = true)
            .assert(SemanticsMatcher.expectValue(SettingsLeadingIconKey, icon))
            .assert(!SemanticsMatcher.keyIsDefined(SemanticsProperties.ContentDescription))
    }

    /** At 360 dp a switch title and both lines of a link fit without wrapping. */
    @Test fun inheritedValueFitsBeneathItsTitle() {
        render()
        val textNodes = SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult)
        val switchRow = hasTestTag(chatSettingRowTag(WIDE_GROUP_MESSAGES))
        composeRule.onNode(switchRow).performScrollTo().assertIsDisplayed()
        composeRule.onAllNodes(hasAnyAncestor(switchRow) and textNodes, useUnmergedTree = true).assertCountEquals(1)
        val switchLayouts = mutableListOf<TextLayoutResult>()
        composeRule
            .onNode(
                hasAnyAncestor(switchRow) and hasText(context.getString(WIDE_GROUP_MESSAGES.title)),
                useUnmergedTree = true,
            ).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(switchLayouts) }
        assertEquals(1, switchLayouts.single().lineCount)

        val linkRow = hasTestTag(chatSettingRowTag(BUBBLE_COLORS))
        composeRule.onNode(linkRow).performScrollTo().assertIsDisplayed()
        composeRule.onAllNodes(hasAnyAncestor(linkRow) and textNodes, useUnmergedTree = true).assertCountEquals(2)
        val linkTitleLayouts = mutableListOf<TextLayoutResult>()
        composeRule
            .onNode(
                hasAnyAncestor(linkRow) and hasText(context.getString(BUBBLE_COLORS.title)),
                useUnmergedTree = true,
            ).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(linkTitleLayouts) }
        assertEquals(1, linkTitleLayouts.single().lineCount)
    }

    /** Counts the merged preference rows that report [role]. */
    private fun assertRoleCount(
        role: Role,
        expected: Int,
    ) {
        composeRule
            .onAllNodes(inPreferences(SemanticsMatcher.expectValue(SemanticsProperties.Role, role)))
            .assertCountEquals(expected)
    }

    /** Restricts [matcher] to the chat's preference sections. */
    private fun inPreferences(matcher: SemanticsMatcher): SemanticsMatcher {
        val preferences = hasAnyAncestor(hasTestTag(PREFERENCES_TAG))
        return matcher and preferences
    }

    /** Scrolls the preferences into view and captures their visible bounds. */
    private fun capture(name: String) {
        composeRule.onNodeWithTag(PREFERENCES_TAG).performScrollTo().captureRoboImage("src/test/snapshots/$name.png")
    }

    /** Composes the real details screen for a group whose device has a usable speech engine. */
    private fun render(
        darkTheme: Boolean = false,
        amoled: Boolean = false,
        fontScale: Float = 1f,
        layoutDirection: LayoutDirection = LayoutDirection.Ltr,
    ) {
        val appState = appState()
        val controller =
            ConversationController(
                appState = appState,
                initialGroup = group(),
                initialMemberSnapshot = GroupMemberSnapshot(listOf(member(SELF_HEX, local = true), member("member-b"))),
            )
        composeRule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides layoutDirection) {
                WhiteNoiseTheme(darkTheme = darkTheme, amoled = amoled, fontScale = fontScale) {
                    GroupDetailsScreen(
                        appState = appState,
                        controller = controller,
                        onBack = {},
                        onLeft = {},
                        onOpenSearch = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("chat_info.chat_settings").performScrollTo().performClick()
        composeRule.waitForIdle()
    }

    /** A state whose resolved speech catalog makes the Read aloud row part of the group. */
    private fun appState(): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(UiOtherFixtures.NoDrafts),
            accountIdHexResolver = { SELF_HEX },
            accounts = listOf(UiOtherFixtures.account(ACCOUNT_REF, SELF_HEX)),
            activeAccountRef = ACCOUNT_REF,
            profileReader = { null },
        ).also { it.applyUsableSpeechEngine() }

    /** Publishes a resolved local engine so the conditional Read aloud row composes. */
    private fun WhiteNoiseAppState.applyUsableSpeechEngine() {
        val delegate = AppReadAloud::class.java.getDeclaredField("ttsResolution\$delegate")
        delegate.isAccessible = true

        @Suppress("UNCHECKED_CAST")
        val state = delegate.get(readAloud) as androidx.compose.runtime.MutableState<TtsResolutionResult?>
        state.value =
            TtsResolutionResult(
                status = TextToSpeech.SUCCESS,
                engines = listOf(TtsEngineInfo("com.test.tts", "Test TTS", EngineTrust.Local)),
                defaultEnginePackage = "com.test.tts",
                handle = null,
            )
    }

    /** A named group with group settings. */
    private fun group(): AppGroupRecordFfi =
        UiOtherFixtures.groupRecord(GROUP_HEX, "nostr-$GROUP_HEX").copy(
            name = "Weekend hikers",
            admins = listOf(SELF_HEX),
            encryptedMedia = encryptedMedia(),
        )

    /** The media component every group record carries. */
    private fun encryptedMedia(): AppGroupEncryptedMediaComponentFfi {
        val endpoint = AppBlobEndpointFfi(locatorKind = "blossom-v1", baseUrl = "https://blossom.example")
        return AppGroupEncryptedMediaComponentFfi(
            componentId = 0x8008u,
            component = "marmot.group.encrypted-media.v1",
            required = true,
            version = EncryptedMediaVersionFfi.V1,
            mediaFormat = "encrypted-media-v1",
            allowedLocatorKinds = listOf("blossom-v1"),
            defaultBlobEndpoints = listOf(endpoint),
        )
    }

    /** One roster entry. */
    private fun member(
        memberId: String,
        local: Boolean = false,
    ): AppGroupMemberRecordFfi =
        AppGroupMemberRecordFfi(
            memberIdHex = memberId,
            account = if (local) ACCOUNT_REF else null,
            local = local,
        )

    private companion object {
        const val ACCOUNT_REF = "account-a"
        const val SELF_HEX = "self-a"
        const val GROUP_HEX = "group-a"
        const val PREFERENCES_TAG = "chat_info.actions"

        /** The Sounds & notifications and Folders links. */
        const val OTHER_BUTTON_ROWS = 2
    }
}
