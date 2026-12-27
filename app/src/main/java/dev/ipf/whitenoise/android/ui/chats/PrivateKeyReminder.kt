@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.chats

import androidx.annotation.DrawableRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder
import dev.ipf.whitenoise.android.ui.theme.isAmoledSurfaceTheme

internal const val PRIVATE_KEY_REMINDER_TAG = "chats.private_key_reminder"
internal const val PRIVATE_KEY_REMINDER_SAVE_TAG = "chats.private_key_reminder.save"
internal const val PRIVATE_KEY_REMINDER_NOT_NOW_TAG = "chats.private_key_reminder.not_now"
private const val REMINDER_WINDOW_HEIGHT_FRACTION = 0.45f
private const val NOTICE_STACK_FONT_SCALE = 1.5f
private val NoticeStackTextSize = 20.sp
private val NoticeIconSize = 20.dp
private val NoticeStackMinWidth = 320.dp
private val NoticeTouchMinHeight = 48.dp

/** Cohesive configuration for a compact chat-list notice strip. */
internal data class CompactNoticeSpec(
    val title: String,
    val body: String,
    val actionLabel: String,
    val onAction: () -> Unit,
    val tag: String,
    val actionTag: String,
    @param:DrawableRes val icon: Int? = null,
    val iconTint: Color? = null,
    val announce: Boolean = false,
    val dismissLabel: String? = null,
    val onDismiss: (() -> Unit)? = null,
    val dismissTag: String? = null,
)

/**
 * Reminds the active account to save its private key once it has a conversation (#4279). Only an account created by
 * Sign up on this device that still holds its own key is reminded, until its key is copied or exported or the user
 * chooses Not now. The chat rows count only while the list is bound to the active account, so a switch never shows
 * one account's reminder with another account's chats. [onSaveKey] opens Profile keys; without it nothing is shown.
 */
@Composable
internal fun PrivateKeyReminder(
    appState: WhiteNoiseAppState,
    controller: ChatsController,
    visible: Boolean,
    onSaveKey: (() -> Unit)?,
) {
    if (!visible || onSaveKey == null) return
    val account = appState.activeAccount
    val hasConversations =
        controller.boundAccountRef == appState.activeAccountRef &&
            (controller.items.isNotEmpty() || controller.archivedItems.isNotEmpty())
    if (account == null || !appState.privateKeyReminders.shows(account, hasConversations)) return
    val accountIdHex = account.accountIdHex
    PrivateKeyReminderBanner(
        onSaveKey = { if (appState.activeAccount?.accountIdHex == accountIdHex) onSaveKey() },
        onNotNow = { appState.privateKeyReminders.dismiss(accountIdHex) },
    )
}

/** Compact tappable notice strip reminding the user to save their private key. */
@Composable
internal fun PrivateKeyReminderBanner(
    onSaveKey: () -> Unit,
    onNotNow: () -> Unit,
    modifier: Modifier = Modifier,
) {
    CompactChatListNoticeStrip(
        spec =
            CompactNoticeSpec(
                title = stringResource(R.string.private_key_reminder_title),
                body = stringResource(R.string.private_key_reminder_body),
                actionLabel = stringResource(R.string.private_key_reminder_save),
                onAction = onSaveKey,
                tag = PRIVATE_KEY_REMINDER_TAG,
                actionTag = PRIVATE_KEY_REMINDER_SAVE_TAG,
                icon = R.drawable.ic_settings_key,
                dismissLabel = stringResource(R.string.private_key_reminder_not_now),
                onDismiss = onNotNow,
                dismissTag = PRIVATE_KEY_REMINDER_NOT_NOW_TAG,
            ),
        modifier = modifier,
    )
}

/**
 * Compact tappable chat-list notice strip matching the account-history notice rhythm: leading icon, title, concise
 * supporting line, single primary action, and optional sibling dismiss control. Scrolls inside constrained windows
 * and switches to a stacked layout at large font scales or narrow widths so text and actions stay accessible.
 */
@Composable
internal fun CompactChatListNoticeStrip(
    spec: CompactNoticeSpec,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(modifier) {
        val stackActions =
            LocalDensity.current.fontScale >= NOTICE_STACK_FONT_SCALE ||
                MaterialTheme.typography.bodyMedium.fontSize >= NoticeStackTextSize ||
                maxWidth < NoticeStackMinWidth
        val iconTint = spec.iconTint ?: MaterialTheme.colorScheme.onSurfaceVariant
        Surface(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = maxHeight * REMINDER_WINDOW_HEIGHT_FRACTION)
                    .padding(
                        horizontal = WhiteNoiseSpacing.NoticeHorizontalInset,
                        vertical = WhiteNoiseSpacing.NoticeVerticalInset,
                    ).testTag(spec.tag),
            color =
                if (isAmoledSurfaceTheme()) {
                    MaterialTheme.colorScheme.surface
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHigh
                },
            contentColor = MaterialTheme.colorScheme.onSurface,
            shape = MaterialTheme.shapes.medium,
            border = amoledOutlineBorder(),
        ) {
            if (stackActions) {
                StackedNoticeStripContent(spec, iconTint)
            } else {
                InlineNoticeStripContent(spec, iconTint)
            }
        }
    }
}

@Composable
private fun InlineNoticeStripContent(
    spec: CompactNoticeSpec,
    iconTint: Color,
) {
    val onDismiss = spec.onDismiss
    val dismissLabel = spec.dismissLabel
    if (onDismiss != null && dismissLabel != null) {
        DismissibleInlineNoticeStrip(spec, iconTint, dismissLabel, onDismiss)
        return
    }
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .fadingVerticalScroll(rememberScrollState())
                .defaultMinSize(minHeight = NoticeTouchMinHeight)
                .clickable(onClickLabel = spec.actionLabel, role = Role.Button, onClick = spec.onAction)
                .testTag(spec.actionTag)
                .padding(
                    horizontal = WhiteNoiseSpacing.CompactScreenMargin,
                    vertical = Dimens.spaceSm,
                ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimens.spaceSm),
    ) {
        spec.icon?.let {
            Icon(
                painterResource(it),
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(NoticeIconSize),
            )
        }
        NoticeCopyColumn(spec, Modifier.weight(1f).padding(vertical = Dimens.spaceXxs))
        Text(
            text = spec.actionLabel,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
        )
    }
}

@Composable
private fun DismissibleInlineNoticeStrip(
    spec: CompactNoticeSpec,
    iconTint: Color,
    dismissLabel: String,
    onDismiss: () -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .fadingVerticalScroll(rememberScrollState())
                .padding(end = Dimens.spaceXs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier =
                Modifier
                    .weight(1f)
                    .defaultMinSize(minHeight = NoticeTouchMinHeight)
                    .clickable(onClickLabel = spec.actionLabel, role = Role.Button, onClick = spec.onAction)
                    .testTag(spec.actionTag)
                    .padding(
                        start = WhiteNoiseSpacing.CompactScreenMargin,
                        top = Dimens.spaceSm,
                        end = Dimens.spaceXs,
                        bottom = Dimens.spaceSm,
                    ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimens.spaceSm),
        ) {
            spec.icon?.let {
                Icon(
                    painterResource(it),
                    contentDescription = null,
                    tint = iconTint,
                    modifier = Modifier.size(NoticeIconSize),
                )
            }
            NoticeCopyColumn(spec, Modifier.weight(1f).padding(vertical = Dimens.spaceXxs))
            Icon(
                painterResource(R.drawable.ic_chevron_right),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(NoticeIconSize),
            )
        }
        IconButton(
            onClick = onDismiss,
            modifier = if (spec.dismissTag != null) Modifier.testTag(spec.dismissTag) else Modifier,
        ) {
            Icon(
                painterResource(R.drawable.ic_close),
                contentDescription = dismissLabel,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StackedNoticeStripContent(
    spec: CompactNoticeSpec,
    iconTint: Color,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .fadingVerticalScroll(rememberScrollState())
            .padding(
                start = WhiteNoiseSpacing.CompactScreenMargin,
                top = Dimens.spaceMd,
                end = Dimens.spaceXs,
                bottom = Dimens.spaceXs,
            ),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(end = Dimens.spaceMd),
            horizontalArrangement = Arrangement.spacedBy(Dimens.spaceSm),
            verticalAlignment = Alignment.Top,
        ) {
            spec.icon?.let {
                Icon(
                    painterResource(it),
                    contentDescription = null,
                    tint = iconTint,
                    modifier = Modifier.padding(top = Dimens.spaceXxs).size(NoticeIconSize),
                )
            }
            NoticeCopyColumn(spec, Modifier.weight(1f))
        }
        FlowRow(
            modifier = Modifier.align(Alignment.End),
            horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs, Alignment.End),
        ) {
            val onDismiss = spec.onDismiss
            val dismissLabel = spec.dismissLabel
            if (onDismiss != null && dismissLabel != null) {
                TextButton(
                    onClick = onDismiss,
                    modifier = if (spec.dismissTag != null) Modifier.testTag(spec.dismissTag) else Modifier,
                ) { Text(dismissLabel) }
            }
            TextButton(onClick = spec.onAction, modifier = Modifier.testTag(spec.actionTag)) { Text(spec.actionLabel) }
        }
    }
}

@Composable
private fun NoticeCopyColumn(
    spec: CompactNoticeSpec,
    modifier: Modifier = Modifier,
) {
    val copyModifier = if (spec.announce) modifier.semantics { liveRegion = LiveRegionMode.Polite } else modifier
    Column(copyModifier, verticalArrangement = Arrangement.spacedBy(Dimens.spaceXxs)) {
        Text(spec.title, style = MaterialTheme.typography.titleSmall)
        Text(
            spec.body,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** A chat-list reminder: title and reason above two actions that wrap below the text at any width or font size. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChatListReminderCard(
    title: String,
    body: String,
    dismissLabel: String,
    actionLabel: String,
    onDismiss: () -> Unit,
    onAction: () -> Unit,
    tag: String,
    dismissTag: String,
    actionTag: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    BoxWithConstraints(modifier) {
        Surface(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = maxHeight * REMINDER_WINDOW_HEIGHT_FRACTION)
                    .padding(
                        horizontal = WhiteNoiseSpacing.NoticeHorizontalInset,
                        vertical = WhiteNoiseSpacing.NoticeVerticalInset,
                    ).testTag(tag),
            color =
                if (isAmoledSurfaceTheme()) {
                    MaterialTheme.colorScheme.surface
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHigh
                },
            contentColor = MaterialTheme.colorScheme.onSurface,
            shape = MaterialTheme.shapes.medium,
            border = amoledOutlineBorder(),
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .fadingVerticalScroll(rememberScrollState())
                    .padding(
                        start = WhiteNoiseSpacing.CompactScreenMargin,
                        top = Dimens.spaceMd,
                        end = Dimens.spaceXs,
                        bottom = Dimens.spaceXs,
                    ),
            ) {
                Text(
                    title,
                    modifier = Modifier.padding(end = Dimens.spaceMd),
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    body,
                    modifier = Modifier.padding(top = Dimens.spaceXs, end = Dimens.spaceMd),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(
                    modifier = Modifier.align(Alignment.End),
                    horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs, Alignment.End),
                ) {
                    TextButton(onClick = onDismiss, enabled = enabled, modifier = Modifier.testTag(dismissTag)) {
                        Text(dismissLabel)
                    }
                    TextButton(onClick = onAction, enabled = enabled, modifier = Modifier.testTag(actionTag)) {
                        Text(actionLabel)
                    }
                }
            }
        }
    }
}
