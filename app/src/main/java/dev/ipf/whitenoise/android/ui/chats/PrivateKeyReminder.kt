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
private val NoticeIconSize = 20.dp
private val NoticeStackMinWidth = 320.dp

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
        title = stringResource(R.string.private_key_reminder_title),
        body = stringResource(R.string.private_key_reminder_body),
        actionLabel = stringResource(R.string.private_key_reminder_save),
        onAction = onSaveKey,
        tag = PRIVATE_KEY_REMINDER_TAG,
        actionTag = PRIVATE_KEY_REMINDER_SAVE_TAG,
        modifier = modifier,
        icon = R.drawable.ic_settings_key,
        dismissLabel = stringResource(R.string.private_key_reminder_not_now),
        onDismiss = onNotNow,
        dismissTag = PRIVATE_KEY_REMINDER_NOT_NOW_TAG,
    )
}

/**
 * Compact tappable chat-list notice strip matching the account-history notice rhythm: leading icon, title, concise
 * supporting line, inline trailing action, and optional inline dismiss control. Switches to a stacked layout at
 * large font scales or narrow widths so text and actions stay legible without pushing chats off screen.
 */
@Suppress("LongParameterList", "LongMethod")
@Composable
internal fun CompactChatListNoticeStrip(
    title: String,
    body: String,
    actionLabel: String,
    onAction: () -> Unit,
    tag: String,
    actionTag: String,
    modifier: Modifier = Modifier,
    @DrawableRes icon: Int? = null,
    iconTint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    announce: Boolean = false,
    dismissLabel: String? = null,
    onDismiss: (() -> Unit)? = null,
    dismissTag: String? = null,
) {
    BoxWithConstraints(modifier) {
        val stackActions =
            LocalDensity.current.fontScale >= 1.5f ||
                MaterialTheme.typography.bodyMedium.fontSize >= 20.sp ||
                maxWidth < NoticeStackMinWidth
        Surface(
            onClick = onAction,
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
            val copyModifier = if (announce) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier
            if (stackActions) {
                StackedNoticeStripContent(
                    title = title,
                    body = body,
                    actionLabel = actionLabel,
                    onAction = onAction,
                    actionTag = actionTag,
                    icon = icon,
                    iconTint = iconTint,
                    copyModifier = copyModifier,
                    dismissLabel = dismissLabel,
                    onDismiss = onDismiss,
                    dismissTag = dismissTag,
                )
            } else {
                InlineNoticeStripContent(
                    title = title,
                    body = body,
                    actionLabel = actionLabel,
                    onAction = onAction,
                    actionTag = actionTag,
                    icon = icon,
                    iconTint = iconTint,
                    copyModifier = copyModifier,
                    dismissLabel = dismissLabel,
                    onDismiss = onDismiss,
                    dismissTag = dismissTag,
                )
            }
        }
    }
}

@Composable
@Suppress("LongParameterList")
private fun InlineNoticeStripContent(
    title: String,
    body: String,
    actionLabel: String,
    onAction: () -> Unit,
    actionTag: String,
    @DrawableRes icon: Int?,
    iconTint: Color,
    copyModifier: Modifier,
    dismissLabel: String?,
    onDismiss: (() -> Unit)?,
    dismissTag: String?,
) {
    if (onDismiss != null && dismissLabel != null) {
        DismissibleInlineNoticeStrip(
            title,
            body,
            actionLabel,
            onAction,
            actionTag,
            icon,
            iconTint,
            copyModifier,
            dismissLabel,
            onDismiss,
            dismissTag,
        )
        return
    }
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(
                    start = WhiteNoiseSpacing.CompactScreenMargin,
                    top = Dimens.spaceSm,
                    end = Dimens.spaceXs,
                    bottom = Dimens.spaceSm,
                ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimens.spaceSm),
    ) {
        if (icon != null) {
            Icon(painterResource(icon), null, tint = iconTint, modifier = Modifier.size(NoticeIconSize))
        }
        Column(
            modifier = copyModifier.weight(1f).padding(vertical = Dimens.spaceXxs),
            verticalArrangement = Arrangement.spacedBy(Dimens.spaceXxs),
        ) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(
                body,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        TextButton(onClick = onAction, modifier = Modifier.testTag(actionTag)) { Text(actionLabel) }
    }
}

@Composable
@Suppress("LongParameterList")
private fun DismissibleInlineNoticeStrip(
    title: String,
    body: String,
    actionLabel: String,
    onAction: () -> Unit,
    actionTag: String,
    @DrawableRes icon: Int?,
    iconTint: Color,
    copyModifier: Modifier,
    dismissLabel: String,
    onDismiss: () -> Unit,
    dismissTag: String?,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(end = Dimens.spaceXs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier =
                Modifier
                    .weight(1f)
                    .clickable(onClickLabel = actionLabel, onClick = onAction)
                    .testTag(actionTag)
                    .padding(
                        start = WhiteNoiseSpacing.CompactScreenMargin,
                        top = Dimens.spaceSm,
                        end = Dimens.spaceXs,
                        bottom = Dimens.spaceSm,
                    ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimens.spaceSm),
        ) {
            if (icon != null) {
                Icon(painterResource(icon), null, tint = iconTint, modifier = Modifier.size(NoticeIconSize))
            }
            Column(
                modifier = copyModifier.weight(1f).padding(vertical = Dimens.spaceXxs),
                verticalArrangement = Arrangement.spacedBy(Dimens.spaceXxs),
            ) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(
                    body,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(
                painterResource(R.drawable.ic_chevron_right),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(NoticeIconSize),
            )
        }
        IconButton(
            onClick = onDismiss,
            modifier = if (dismissTag != null) Modifier.testTag(dismissTag) else Modifier,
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
@Suppress("LongParameterList")
private fun StackedNoticeStripContent(
    title: String,
    body: String,
    actionLabel: String,
    onAction: () -> Unit,
    actionTag: String,
    @DrawableRes icon: Int?,
    iconTint: Color,
    copyModifier: Modifier,
    dismissLabel: String?,
    onDismiss: (() -> Unit)?,
    dismissTag: String?,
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
            if (icon != null) {
                Icon(
                    painterResource(icon),
                    contentDescription = null,
                    tint = iconTint,
                    modifier = Modifier.padding(top = Dimens.spaceXxs).size(NoticeIconSize),
                )
            }
            Column(copyModifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Dimens.spaceXxs)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(
                    body,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        FlowRow(
            modifier = Modifier.align(Alignment.End),
            horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs, Alignment.End),
        ) {
            if (onDismiss != null && dismissLabel != null) {
                TextButton(
                    onClick = onDismiss,
                    modifier = if (dismissTag != null) Modifier.testTag(dismissTag) else Modifier,
                ) { Text(dismissLabel) }
            }
            TextButton(onClick = onAction, modifier = Modifier.testTag(actionTag)) { Text(actionLabel) }
        }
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
