@file:Suppress("FunctionNaming") // Compose entry points.

package dev.ipf.whitenoise.android.ui.settings

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.LayoutDirection
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.SwipeAction
import dev.ipf.whitenoise.android.state.SwipeBinding
import dev.ipf.whitenoise.android.state.SwipePreferenceState
import dev.ipf.whitenoise.android.state.SwipePreferences
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.chats.hasFlipToShowQrSensor
import dev.ipf.whitenoise.android.ui.common.ChoiceDialog
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme

/** The swipe-action choice dialog, which Maestro and Compose tests find without depending on its row content. */
internal const val GESTURE_PICKER_TAG = "gestures.picker"

/** Settings owns Android gesture preferences; command eligibility stays with each current row. */
@Composable
internal fun GestureSettingsScreen(
    appState: WhiteNoiseAppState,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val flipSupported = remember(context) { context.hasFlipToShowQrSensor() }
    GestureSettingsContent(
        appState.swipePreferences.state,
        appState.swipePreferences::set,
        appState.swipePreferences::reset,
        onBack,
        appState.swipePreferences::setPullUnread,
        flipToShowQrSupported = flipSupported,
        onFlipToShowQrChange = appState.swipePreferences::setFlipToShowQr,
    )
}

/** The stateless settings body exposes the currently effective default and physical-direction choices. */
@Composable
@Suppress("LongMethod", "LongParameterList") // Stateless settings groups and their choice dialog.
internal fun GestureSettingsContent(
    state: SwipePreferenceState,
    onChange: (SwipeBinding, SwipeAction) -> Unit,
    onReset: () -> Unit,
    onBack: () -> Unit,
    onPullUnreadChange: (Boolean) -> Unit = {},
    flipToShowQrSupported: Boolean = true,
    onFlipToShowQrChange: (Boolean) -> Unit = {},
) {
    var picker by rememberSaveable { mutableStateOf<SwipeBinding?>(null) }
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    SettingsScaffold(title = stringResource(R.string.gestures_title), onBack = onBack) {
        SettingsList {
            item(key = "search.GestureSettings.1") {
                SettingsSection(
                    title = stringResource(R.string.gestures_messages),
                    explanation = stringResource(R.string.gestures_physical_hint),
                )
            }
            item(key = "search.GestureSettings.2") {
                SettingsGroup(destination = SettingsDetail.Gestures, surface = "message-gestures") {
                    for (binding in listOf(SwipeBinding.MessageLeft, SwipeBinding.MessageRight)) {
                        row(binding.name) { rowContext ->
                            SettingsAction(
                                context = rowContext,
                                title = bindingTitle(binding),
                                subtitle = bindingSummary(state, binding, rtl),
                                modifier = Modifier.testTag("gestures." + binding.name),
                                onClick = { picker = binding },
                                explanation = stringResource(bindingExplanationRes(binding)),
                                leading = {
                                    SettingsLeadingIcon(
                                        if (binding ==
                                            SwipeBinding.MessageLeft
                                        ) {
                                            R.drawable.ic_swipe_left
                                        } else {
                                            R.drawable.ic_swipe_right
                                        },
                                    )
                                },
                            )
                        }
                    }
                }
            }
            item(key = "search.GestureSettings.3") {
                SettingsSection(
                    title = stringResource(R.string.chats),
                    explanation = stringResource(R.string.gestures_physical_hint),
                )
            }
            item(key = "search.GestureSettings.4") {
                SettingsGroup {
                    for (binding in listOf(SwipeBinding.ChatLeft, SwipeBinding.ChatRight)) {
                        row(binding.name) { rowContext ->
                            SettingsAction(
                                context = rowContext,
                                title = bindingTitle(binding),
                                subtitle = bindingSummary(state, binding, rtl),
                                modifier = Modifier.testTag("gestures." + binding.name),
                                onClick = { picker = binding },
                                explanation = stringResource(bindingExplanationRes(binding)),
                                leading = {
                                    SettingsLeadingIcon(
                                        if (binding ==
                                            SwipeBinding.ChatLeft
                                        ) {
                                            R.drawable.ic_swipe_left
                                        } else {
                                            R.drawable.ic_swipe_right
                                        },
                                    )
                                },
                            )
                        }
                    }
                }
            }
            item(key = "search.GestureSettings.5") {
                SettingsGroup {
                    row("pull_unread") { context ->
                        SettingsSwitch(
                            context,
                            stringResource(R.string.pull_unread_setting),
                            state.pullUnread,
                            onPullUnreadChange,
                            modifier = Modifier.testTag("gestures.pull_unread"),
                            explanation = stringResource(R.string.explanation_gestures_pull_unread),
                            leading = { SettingsLeadingIcon(R.drawable.ic_mark_chat_unread) },
                        )
                    }
                    row("flip_to_show_qr") { context ->
                        SettingsSwitch(
                            context,
                            stringResource(R.string.flip_to_show_qr_setting),
                            state.flipToShowQr && flipToShowQrSupported,
                            onFlipToShowQrChange,
                            modifier = Modifier.testTag("gestures.flip_to_show_qr"),
                            explanation = stringResource(R.string.explanation_gestures_flip_to_show_qr),
                            subtitle =
                                stringResource(
                                    if (flipToShowQrSupported) {
                                        R.string.flip_to_show_qr_detail
                                    } else {
                                        R.string.flip_to_show_qr_unavailable
                                    },
                                ),
                            enabled = flipToShowQrSupported,
                            leading = { SettingsLeadingIcon(R.drawable.ic_settings_qr_code_2) },
                        )
                    }
                }
            }
            item(key = "search.GestureSettings.7") {
                SettingsGroup {
                    row("reset") { rowContext ->
                        SettingsAction(
                            context = rowContext,
                            title = stringResource(R.string.reset_to_default),
                            modifier = Modifier.testTag("gestures.reset"),
                            onClick = onReset,
                            explanation = stringResource(R.string.explanation_appearance_gesture_reset),
                            leading = { SettingsLeadingIcon(R.drawable.ic_settings_backup_restore) },
                        )
                    }
                }
            }
        }
    }
    picker?.let { binding ->
        val actions = SwipePreferences.choices(binding)
        val titles = actions.associateWith { actionTitle(it) }
        ChoiceDialog(
            title = bindingTitle(binding),
            values = actions,
            selected = state.choice(binding),
            label = titles::getValue,
            onDismiss = { picker = null },
            onSelect = { action ->
                onChange(binding, action)
                picker = null
            },
            modifier = Modifier.testTag(GESTURE_PICKER_TAG),
        )
    }
}

/** Explains the effective mirrored default while explicit bindings retain their physical direction. */
@Composable
private fun bindingSummary(
    state: SwipePreferenceState,
    binding: SwipeBinding,
    rtl: Boolean,
): String {
    val action = state.resolved(binding, rtl)
    return if (state.choice(binding) == SwipeAction.Default) {
        stringResource(R.string.gestures_default_summary, actionTitle(action))
    } else {
        actionTitle(action)
    }
}

/** The same accessible action name appears in settings and the swipe cue. */
@Composable
internal fun actionTitle(action: SwipeAction): String =
    stringResource(
        when (action) {
            SwipeAction.Default -> R.string.gestures_default
            SwipeAction.Off -> R.string.gestures_off
            SwipeAction.Reply -> R.string.reply
            SwipeAction.Forward -> R.string.forward
            SwipeAction.React -> R.string.gestures_react
            SwipeAction.ReadUnread -> R.string.gestures_read_unread
            SwipeAction.MuteUnmute -> R.string.gestures_mute_unmute
            SwipeAction.PinUnpin -> R.string.gestures_pin_unpin
        },
    )

/** Each physical swipe has its own hold-to-explain body because messages and chats differ in defaults. */
@StringRes
private fun bindingExplanationRes(binding: SwipeBinding): Int =
    when (binding) {
        SwipeBinding.MessageLeft -> R.string.explanation_appearance_gesture_message_left
        SwipeBinding.MessageRight -> R.string.explanation_appearance_gesture_message_right
        SwipeBinding.ChatLeft -> R.string.explanation_appearance_gesture_chat_left
        SwipeBinding.ChatRight -> R.string.explanation_appearance_gesture_chat_right
    }

/** Names the movement consistently in both sections, independent of text direction. */
@Composable
private fun bindingTitle(binding: SwipeBinding): String =
    stringResource(
        when (binding) {
            SwipeBinding.MessageLeft, SwipeBinding.ChatLeft -> R.string.gestures_left
            SwipeBinding.MessageRight, SwipeBinding.ChatRight -> R.string.gestures_right
        },
    )

/** Shows the requested left-reply/right-forward setup alongside opt-in chat actions. */
@Preview
@Composable
private fun GestureSettingsPreview() {
    WhiteNoiseTheme {
        GestureSettingsContent(
            SwipePreferenceState(
                SwipeAction.Reply,
                SwipeAction.Forward,
                SwipeAction.ReadUnread,
                SwipeAction.MuteUnmute,
            ),
            { _, _ -> },
            {},
            {},
        )
    }
}
