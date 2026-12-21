package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.notifications.ConversationVibrationPattern
import dev.ipf.whitenoise.android.notifications.NotificationChannelSpec
import dev.ipf.whitenoise.android.state.ChatNotifyMode
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.group.ConversationNotificationSettingsScreen
import dev.ipf.whitenoise.android.ui.group.GroupDetailsScreen
import dev.ipf.whitenoise.android.ui.profile.ProfileNotificationOverrideScreen
import dev.ipf.whitenoise.android.ui.profile.ProfileNotificationOverrideState
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Every switch, link, action and value row on a settings subpage leads with its own glyph (#3799). */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h4000dp-mdpi")
class SettingsLeadingIconCoverageTest(
    private val screen: Screen,
) {
    @get:Rule
    val composeRule = createComposeRule()
    private val context: Context = ApplicationProvider.getApplicationContext()

    /** Each settings page the icon audit covers beyond the hub. */
    enum class Screen {
        APPEARANCE,
        GROUP_CHAT_SETTINGS,
        DIRECT_CHAT_SETTINGS,
        CHAT_DEFAULTS,
        GROUP_NOTIFICATIONS,
        DIRECT_NOTIFICATIONS,
        PROFILE_OVERRIDE,
        HELP,
        ABOUT,
        DEVELOPER,
    }

    /** Every row in a settings group carries a leading glyph. */
    @Test fun everyRowHasLeadingIcon() {
        render()
        val rows = composeRule.onAllNodes(settingsRow).fetchSemanticsNodes()
        assertTrue("$screen rendered no settings rows", rows.isNotEmpty())
        val missing = rows.filter { SettingsLeadingIconKey !in it.config }.map { it.label() }
        assertEquals("$screen rows without a leading icon", emptyList<String>(), missing)
    }

    /** No glyph repeats within one group, so the icon column tells rows apart at a glance. */
    @Test fun noGlyphRepeatsWithinGroup() {
        render()
        val groups = composeRule.onAllNodes(SemanticsMatcher.keyIsDefined(SettingsGroupKey)).fetchSemanticsNodes()
        assertTrue("$screen rendered no settings groups", groups.isNotEmpty())
        groups.forEach { group ->
            val icons = group.rows().mapNotNull { it.config.getOrNull(SettingsLeadingIconKey) }
            val repeated =
                icons
                    .groupingBy { it }
                    .eachCount()
                    .filterValues { it > 1 }
                    .keys
            assertTrue(
                "$screen group repeats ${repeated.map(context.resources::getResourceEntryName)}",
                repeated.isEmpty(),
            )
        }
    }

    /** The glyphs are decorative and add no description for a screen reader to repeat. */
    @Test fun leadingIconsAreDecorative() {
        render()
        val described =
            composeRule
                .onAllNodes(
                    SemanticsMatcher.keyIsDefined(SettingsLeadingIconKey) and
                        SemanticsMatcher.keyIsDefined(SemanticsProperties.ContentDescription),
                    useUnmergedTree = true,
                ).fetchSemanticsNodes()
        assertTrue("$screen leading icons carry descriptions", described.isEmpty())
    }

    private val settingsRow =
        SemanticsMatcher.keyIsDefined(SettingsRowKey) and
            hasAnyAncestor(SemanticsMatcher.keyIsDefined(SettingsGroupKey))

    /** The rows below this group node, not descending into the controls a row nests in its end slot. */
    private fun SemanticsNode.rows(): List<SemanticsNode> =
        children.flatMap { child ->
            if (SettingsRowKey in child.config) listOf(child) else child.rows()
        }

    private fun SemanticsNode.label(): String {
        val text = config.getOrNull(SemanticsProperties.Text) ?: return "node $id"
        return text.joinToString { it.text }
    }

    private fun render() {
        when (screen) {
            Screen.APPEARANCE -> renderAppearance()
            Screen.GROUP_CHAT_SETTINGS -> renderChatSettings(isDm = false)
            Screen.DIRECT_CHAT_SETTINGS -> renderChatSettings(isDm = true)
            Screen.CHAT_DEFAULTS -> {
                val appState = appStateWithAccount()
                composeRule.setUiOtherContent { ChatDefaultsScreen(appState, onBack = {}) }
            }
            Screen.GROUP_NOTIFICATIONS -> renderConversationNotifications(isDm = false)
            Screen.DIRECT_NOTIFICATIONS -> renderConversationNotifications(isDm = true)
            Screen.PROFILE_OVERRIDE ->
                composeRule.setUiOtherContent {
                    ProfileNotificationOverrideScreen(ProfileNotificationOverrideState(), {}, {}, {}, {})
                }
            Screen.HELP -> composeRule.setContent { WhiteNoiseTheme { HelpScreen({}, {}, {}) } }
            Screen.ABOUT -> {
                val appState = freshAppState()
                composeRule.setUiOtherContent {
                    AboutScreen(appState, {}, {}, versionName = "1.0", buildNumber = "1", mdkShortSha = "abc1234") {}
                }
            }
            Screen.DEVELOPER -> {
                val appState = freshAppState()
                composeRule.setContent { WhiteNoiseTheme { DeveloperScreen(appState, {}, {}, {}, {}) } }
            }
        }
        composeRule.waitForIdle()
    }

    /** App state over cleared preferences and no signed-in account. */
    private fun freshAppState(): WhiteNoiseAppState {
        context
            .getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        return UiOtherFixtures.appState(context, "missing-account", draftStore = DraftStore.forContext(context))
    }

    /** Appearance with the readability preview expanded, so its RTL and large-text rows are included. */
    private fun renderAppearance() {
        val appState = freshAppState()
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false, fontScale = appState.fontScale.factor, appFont = appState.appFont) {
                AppearanceScreen(appState = appState, onBack = {}, onOpenActionColor = {}, onOpenChatBubbleColors = {})
            }
        }
        val preview = context.getString(R.string.appearance_accessibility_preview)
        composeRule.onNodeWithTag("settings.list").performScrollToNode(hasText(preview))
        composeRule.onNodeWithText(preview).performScrollTo().performClick()
    }

    /** Chat settings reached through the actual group or DM details screen. */
    private fun renderChatSettings(isDm: Boolean) {
        val appState = appStateWithAccount()
        val controller =
            ConversationController(
                appState = appState,
                initialGroup =
                    UiOtherFixtures
                        .groupRecord("icon-coverage-chat", "nostr-icon-coverage-chat")
                        .copy(name = if (isDm) "" else "Icon coverage"),
                initialIsDm = isDm,
            )
        composeRule.setUiOtherContent {
            GroupDetailsScreen(appState, controller, onBack = {}, onLeft = {}, onOpenSearch = {})
        }
        composeRule.onNodeWithTag("chat_info.chat_settings").performScrollTo().performClick()
    }

    private fun appStateWithAccount() =
        UiOtherFixtures.appState(
            context,
            activeAccountRef = "icon-coverage-account",
            accounts = listOf(UiOtherFixtures.account("icon-coverage-account", "icon-coverage-self")),
            accountIdHexResolver = { "icon-coverage-self" },
        )

    /** A chat's notification page once its channel categories have loaded. */
    private fun renderConversationNotifications(isDm: Boolean) {
        val appState =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(UiOtherFixtures.NoDrafts),
                accountIdHexResolver = { "icon-coverage-self" },
                accounts = emptyList(),
                activeAccountRef = "icon-coverage-account",
                profileReader = { null },
            )
        composeRule.setUiOtherContent {
            ConversationNotificationSettingsScreen(
                appState = appState,
                groupIdHex = "icon-coverage-chat",
                conversationTitle = "Icon coverage",
                conversationAvatarUrl = null,
                isDm = isDm,
                isMuted = false,
                muteCommandPending = false,
                muteExpiryMillis = null,
                notifyForMode = ChatNotifyMode.ALL,
                vibrationPattern = ConversationVibrationPattern.SYSTEM_DEFAULT,
                onBack = {},
                onToggleMute = {},
                onChooseVibrationPattern = {},
            )
        }
        val primary = if (isDm) NotificationChannelSpec.DIRECT_MESSAGES else NotificationChannelSpec.GROUP_MESSAGES
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule
                .onAllNodesWithTag("open-conversation-notification-${primary.id}")
                .fetchSemanticsNodes()
                .size == 1
        }
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun screens(): List<Array<Any>> = Screen.entries.map { arrayOf(it) }
    }
}
