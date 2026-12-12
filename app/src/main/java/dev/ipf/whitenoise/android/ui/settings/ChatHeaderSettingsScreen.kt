@file:Suppress("FunctionNaming") // Compose entry points.

package dev.ipf.whitenoise.android.ui.settings

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.HeaderShortcut
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.agentSessionTitlePreferences
import dev.ipf.whitenoise.android.state.headerShortcutPreferences

/** Settings → Chats → Chat header: which optional buttons sit in every chat header on this device. */
@Composable
internal fun ChatHeaderSettingsScreen(
    appState: WhiteNoiseAppState,
    onBack: () -> Unit,
) {
    val preferences = appState.headerShortcutPreferences
    val titles = appState.agentSessionTitlePreferences
    ChatHeaderSettingsContent(
        preferences.shortcuts,
        preferences::toggle,
        onBack,
        readAloudAvailable = appState.ttsCanOfferPlayback,
        agentSessionTitle = titles.showByDefault,
        onAgentSessionTitleChange = titles::updateDefault,
    )
}

/**
 * Check marks like the composer shortcut list. Without a usable speech engine Read aloud is offered only while it
 * is still checked, so the person can turn it off. Below them, whether chats with an agent show its session title.
 */
@Composable
internal fun ChatHeaderSettingsContent(
    shortcuts: List<HeaderShortcut>,
    onToggle: (HeaderShortcut) -> Unit,
    onBack: () -> Unit,
    readAloudAvailable: Boolean = true,
    agentSessionTitle: Boolean = false,
    onAgentSessionTitleChange: (Boolean) -> Unit = {},
) {
    val offered =
        HeaderShortcut.entries.filter {
            it != HeaderShortcut.ReadAloud || readAloudAvailable || it in shortcuts
        }
    val orderingHint = stringResource(R.string.header_shortcuts_hint)
    SettingsScaffold(title = stringResource(R.string.header_shortcuts_title), onBack = onBack) {
        SettingsList {
            item(key = "search.ChatHeaderSettings.1") {
                SettingsGroup {
                    for (shortcut in offered) {
                        val checked = shortcut in shortcuts
                        val shortcutRow = headerShortcutRow(shortcut)
                        row(shortcutRow.key) { context ->
                            SettingsCheckbox(
                                context,
                                stringResource(shortcutRow.titleRes),
                                checked,
                                { onToggle(shortcut) },
                                modifier = Modifier.testTag("chatHeader.${shortcutRow.key}"),
                                explanation = stringResource(shortcutRow.explanationRes) + "\n\n" + orderingHint,
                                leading = { SettingsLeadingIcon(shortcutRow.iconRes) },
                            )
                        }
                    }
                }
            }
            item(key = "search.ChatHeaderSettings.2") {
                SettingsGroup { agentSessionTitleRow(agentSessionTitle, onAgentSessionTitleChange) }
            }
        }
    }
}

/** The device-wide default for showing an agent's session title in place of the chat name; each chat can override. */
private fun SettingsGroupScope.agentSessionTitleRow(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    row("agent_session_title_default") { context ->
        SettingsSwitch(
            context,
            stringResource(R.string.agent_session_title_default),
            checked,
            onCheckedChange,
            modifier = Modifier.testTag("chatHeader.agent_session_title_default"),
            subtitle = stringResource(R.string.agent_session_title_default_subtitle),
            leading = { SettingsLeadingIcon(R.drawable.ic_text_fields) },
        )
    }
}

/** One settings row per header shortcut. */
internal class HeaderShortcutRow(
    val key: String,
    @StringRes val titleRes: Int,
    @StringRes val explanationRes: Int,
    @DrawableRes val iconRes: Int,
)

/** Maps each shortcut to its settings row. */
internal fun headerShortcutRow(shortcut: HeaderShortcut): HeaderShortcutRow =
    when (shortcut) {
        HeaderShortcut.Search ->
            HeaderShortcutRow(
                "search",
                R.string.header_shortcut_search,
                R.string.explanation_header_shortcut_search,
                R.drawable.ic_search,
            )
        HeaderShortcut.MuteUnmute ->
            HeaderShortcutRow(
                "mute",
                R.string.gestures_mute_unmute,
                R.string.explanation_header_shortcut_mute,
                R.drawable.ic_notifications_off,
            )
        HeaderShortcut.ReadAloud ->
            HeaderShortcutRow(
                "read_aloud",
                R.string.tts_auto_read_title,
                R.string.explanation_header_shortcut_read_aloud,
                R.drawable.ic_record_voice_over,
            )
        HeaderShortcut.Members ->
            HeaderShortcutRow(
                "members",
                R.string.header_shortcut_members,
                R.string.explanation_header_shortcut_members,
                R.drawable.ic_group,
            )
        HeaderShortcut.AddMembers ->
            HeaderShortcutRow(
                "add_members",
                R.string.add_member,
                R.string.explanation_header_shortcut_add_members,
                R.drawable.ic_group_add,
            )
        HeaderShortcut.Agent ->
            HeaderShortcutRow(
                "agent",
                R.string.header_shortcut_agent,
                R.string.explanation_header_shortcut_agent,
                R.drawable.ic_ai_agents,
            )
    }
