@file:Suppress("FunctionNaming") // Compose entry points.

package dev.ipf.whitenoise.android.ui.settings

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.HeaderShortcut
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.headerShortcutsForDevice
import dev.ipf.whitenoise.android.state.toggled
import dev.ipf.whitenoise.android.state.updateHeaderShortcutsForDevice

/**
 * Settings → Chats → Chat header: the device list of optional header buttons, which accounts and chats follow
 * unless they choose their own. Each check saves at once; the page shows the latest choice while earlier saves finish.
 */
@Composable
internal fun ChatHeaderSettingsScreen(
    appState: WhiteNoiseAppState,
    onBack: () -> Unit,
) {
    val saved = appState.headerShortcutsForDevice().value
    var pending by remember { mutableStateOf<List<HeaderShortcut>?>(null) }
    ChatHeaderSettingsContent(
        shortcuts = pending ?: saved,
        onToggle = { shortcut ->
            val next = (pending ?: saved).toggled(shortcut)
            pending = next
            appState.updateHeaderShortcutsForDevice(next)
        },
        onBack = onBack,
        readAloudAvailable = appState.ttsCanOfferPlayback,
    )
}

/**
 * Check marks like the composer shortcut list. Without a usable speech engine Read aloud is offered only while it
 * is still checked, so the person can turn it off.
 */
@Composable
internal fun ChatHeaderSettingsContent(
    shortcuts: List<HeaderShortcut>,
    onToggle: (HeaderShortcut) -> Unit,
    onBack: () -> Unit,
    readAloudAvailable: Boolean = true,
) {
    val offered = offeredHeaderShortcuts(shortcuts, readAloudAvailable)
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
        }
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

/** The shortcuts a list editor offers: without a usable speech engine, Read aloud only while [shown] has it. */
internal fun offeredHeaderShortcuts(
    shown: List<HeaderShortcut>,
    readAloudAvailable: Boolean,
): List<HeaderShortcut> {
    val readAloudOffered = readAloudAvailable || HeaderShortcut.ReadAloud in shown
    return HeaderShortcut.entries.filter { it != HeaderShortcut.ReadAloud || readAloudOffered }
}
