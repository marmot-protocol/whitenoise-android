@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.chats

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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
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
private const val COMPACT_FONT_SCALE_THRESHOLD = 1.5f
private val CompactStripMinWidth = Dimens.spaceXxl * 10
private val CompactStripMinHeightBudget = Dimens.spaceXxl * 5
private val StripIconSize = Dimens.spaceXl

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

/** Compact notice strip reminding the user to save their private key, with inline Save and dismiss icon. */
@Composable
internal fun PrivateKeyReminderBanner(
    onSaveKey: () -> Unit,
    onNotNow: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(modifier) {
        val heightBudget = maxHeight * REMINDER_WINDOW_HEIGHT_FRACTION
        val stackAction =
            LocalDensity.current.fontScale >= COMPACT_FONT_SCALE_THRESHOLD ||
                MaterialTheme.typography.bodyMedium.fontSize >= 20.sp ||
                maxWidth < CompactStripMinWidth ||
                heightBudget < CompactStripMinHeightBudget
        Surface(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = heightBudget)
                    .padding(
                        horizontal = WhiteNoiseSpacing.NoticeHorizontalInset,
                        vertical = WhiteNoiseSpacing.NoticeVerticalInset,
                    ).testTag(PRIVATE_KEY_REMINDER_TAG),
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
            if (stackAction) {
                StackedPrivateKeyReminderBody(onSaveKey = onSaveKey, onNotNow = onNotNow)
            } else {
                InlinePrivateKeyReminderBody(onSaveKey = onSaveKey, onNotNow = onNotNow)
            }
        }
    }
}

/** Single-row compact layout for standard widths and font scales: tappable summary strip with chevron beside close. */
@Composable
private fun InlinePrivateKeyReminderBody(
    onSaveKey: () -> Unit,
    onNotNow: () -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .fadingVerticalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier =
                Modifier
                    .weight(1f)
                    .clickable(
                        onClickLabel = stringResource(R.string.private_key_reminder_save),
                        role = Role.Button,
                        onClick = onSaveKey,
                    ).padding(
                        start = WhiteNoiseSpacing.CompactScreenMargin,
                        top = Dimens.spaceMd,
                        end = Dimens.spaceXs,
                        bottom = Dimens.spaceMd,
                    ).testTag(PRIVATE_KEY_REMINDER_SAVE_TAG),
            horizontalArrangement = Arrangement.spacedBy(Dimens.spaceSm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painterResource(R.drawable.ic_settings_key),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(StripIconSize),
            )
            PrivateKeyReminderCopy(Modifier.weight(1f))
            Icon(
                painterResource(R.drawable.ic_chevron_right),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(StripIconSize),
            )
        }
        IconButton(
            onClick = onNotNow,
            modifier =
                Modifier
                    .padding(end = Dimens.spaceXs)
                    .testTag(PRIVATE_KEY_REMINDER_NOT_NOW_TAG),
        ) {
            Icon(
                painterResource(R.drawable.ic_close),
                contentDescription = stringResource(R.string.private_key_reminder_not_now),
                modifier = Modifier.size(StripIconSize),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Scrollable stacked layout for narrow widths or large font scales so both actions stay reachable. */
@Composable
private fun StackedPrivateKeyReminderBody(
    onSaveKey: () -> Unit,
    onNotNow: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .fadingVerticalScroll(rememberScrollState())
            .padding(
                start = WhiteNoiseSpacing.CompactScreenMargin,
                top = Dimens.spaceSm,
                end = Dimens.spaceXs,
                bottom = Dimens.spaceXs,
            ),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Dimens.spaceSm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painterResource(R.drawable.ic_settings_key),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(StripIconSize),
            )
            Text(
                stringResource(R.string.private_key_reminder_title),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleSmall,
            )
            IconButton(onClick = onNotNow, modifier = Modifier.testTag(PRIVATE_KEY_REMINDER_NOT_NOW_TAG)) {
                Icon(
                    painterResource(R.drawable.ic_close),
                    contentDescription = stringResource(R.string.private_key_reminder_not_now),
                    modifier = Modifier.size(StripIconSize),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Text(
            stringResource(R.string.private_key_reminder_body),
            modifier = Modifier.padding(end = Dimens.spaceMd),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        TextButton(
            onClick = onSaveKey,
            modifier = Modifier.align(Alignment.End).testTag(PRIVATE_KEY_REMINDER_SAVE_TAG),
        ) {
            Text(stringResource(R.string.private_key_reminder_save))
        }
    }
}

/** Pairs the private-key reminder title with its concise reason. */
@Composable
private fun PrivateKeyReminderCopy(modifier: Modifier = Modifier) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(Dimens.spaceXxs)) {
        Text(
            stringResource(R.string.private_key_reminder_title),
            style = MaterialTheme.typography.titleSmall,
        )
        Text(
            stringResource(R.string.private_key_reminder_body),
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
