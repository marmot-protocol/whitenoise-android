@file:Suppress("FunctionName")

package dev.ipf.whitenoise.android.ui.share

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.NPUB_PREFIX
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.cachedNpub
import dev.ipf.whitenoise.android.state.readNpubPresentationOffMain
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.chats.newchat.PersonKeyPlacement
import dev.ipf.whitenoise.android.ui.chats.newchat.personKeyPlacement
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.common.PublicKeyCopyText
import dev.ipf.whitenoise.android.ui.common.TopNoticeSlot
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSnackbarHost
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTopBar
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTopBarNavigation
import dev.ipf.whitenoise.android.ui.settings.rememberSettingsRouteClick
import dev.ipf.whitenoise.android.ui.theme.Radii
import dev.ipf.whitenoise.android.ui.theme.amoledSheetContainerColor
import dev.ipf.whitenoise.android.ui.theme.amoledSurfaceBorderStroke

/** More than three lines hold on any screen; laying out a whole very long text stalls the picker (#6461). */
internal const val SHARE_PREVIEW_MAX_CHARS = 2_000

/**
 * Summarizes the pending share without changing its payload. [compact] limits
 * the preview to one line so the destination list remains usable above the IME;
 * the regular layout allows three lines and both ellipsize overflow. Only the
 * first [SHARE_PREVIEW_MAX_CHARS] characters are laid out.
 */
@Composable
internal fun ShareChatPickerPreview(
    previewText: String,
    attachmentCount: Int,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(Radii.md),
        border = amoledSurfaceBorderStroke(),
        modifier = modifier,
    ) {
        Text(
            text = sharePickerPreviewText(previewText.take(SHARE_PREVIEW_MAX_CHARS), attachmentCount),
            style = MaterialTheme.typography.bodyMedium,
            maxLines = if (compact) 1 else 3,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
        )
    }
}

/**
 * Chooses a localized text-and-attachment summary, a pluralized attachment-only
 * summary, or the supplied text. An empty share yields no preview text.
 */
@Composable
private fun sharePickerPreviewText(
    previewText: String,
    attachmentCount: Int,
): String =
    when {
        previewText.isNotEmpty() && attachmentCount > 0 ->
            pluralStringResource(
                R.plurals.share_preview_text_and_attachments,
                attachmentCount,
                previewText,
                attachmentCount,
            )
        previewText.isNotEmpty() -> previewText
        attachmentCount > 0 ->
            pluralStringResource(
                R.plurals.share_preview_attachments_count,
                attachmentCount,
                attachmentCount,
            )
        else -> ""
    }

/**
 * Sending-account row shared by the inbound-share and in-app forward pickers:
 * one visible owner above the chat list, opening the account sheet when more
 * than one signed-in signing account exists.
 */
@Composable
internal fun ChatPickerSendingAccountRow(
    appState: WhiteNoiseAppState,
    account: AccountSummaryFfi,
    multipleAccounts: Boolean,
    onOpenSelector: () -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    testTag: String = SHARE_CHAT_PICKER_ACCOUNT_ROW_TEST_TAG,
) {
    val name = appState.networkDisplayNameOrNull(account.accountIdHex)
    val shortKey = if (compact && name != null) null else appState.shortNpub(account.accountIdHex)
    val accountTitle = name ?: shortKey.orEmpty()
    // A published title can itself be the sender’s abbreviated key, even without a subtitle.
    val npub =
        if (compact && name != null) {
            appState.compactSenderKey(account.accountIdHex, name)
        } else {
            appState.npubForDisplay(account.accountIdHex)
        }
    Surface(
        onClick = { if (multipleAccounts) onOpenSelector() },
        enabled = multipleAccounts,
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(Radii.md),
        border = amoledSurfaceBorderStroke(),
        modifier = modifier.testTag(testTag),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = if (compact) 6.dp else 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Avatar(
                title = accountTitle,
                seed = account.accountIdHex,
                size = if (compact) 32.dp else 40.dp,
                pictureUrl = appState.avatarUrl(account.accountIdHex),
                pictureDomain = AvatarImageLoader.publicProfiles(),
            )
            ShareChatPickerAccountIdentity(
                accountTitle = accountTitle,
                key = personKeyPlacement(accountTitle, shortKey, npub),
                multipleAccounts = multipleAccounts,
                compact = compact,
                modifier = Modifier.weight(1f),
            )
            if (multipleAccounts) {
                Icon(
                    painterResource(R.drawable.ic_expand_more),
                    contentDescription = stringResource(R.string.share_choose_sending_account),
                )
            }
        }
    }
}

/** Only a key-shaped title needs a cache miss resolved. A different sender must never inherit the result. */
@Composable
private fun WhiteNoiseAppState.compactSenderKey(
    accountIdHex: String,
    title: String,
): String {
    val cached = profiles.cachedNpub(accountIdHex)
    if (cached != null || !title.trimStart().startsWith(NPUB_PREFIX)) return cached.orEmpty()
    val resolved = remember(this, activeAccountRef, runtimeGeneration, accountIdHex) { mutableStateOf("") }
    LaunchedEffect(resolved) { resolved.value = profiles.readNpubPresentationOffMain(accountIdHex).orEmpty() }
    return resolved.value
}

/** Name and short identity block for one sending account. */
@Composable
internal fun ShareChatPickerAccountIdentity(
    accountTitle: String,
    key: PersonKeyPlacement,
    multipleAccounts: Boolean,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    Column(modifier) {
        if (!compact) {
            Text(
                text = stringResource(R.string.share_sending_as),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        val titleModifier =
            if (compact) {
                val sendingAs = stringResource(R.string.share_sending_as_value, accountTitle)
                Modifier.semantics { contentDescription = sendingAs }
            } else {
                Modifier
            }
        val titleStyle = if (compact) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge
        if (key.inTitle && key.publicKey != null) {
            PublicKeyCopyText(
                accountTitle,
                key.publicKey,
                modifier = titleModifier,
                style = titleStyle,
                keyboardFocusable = !multipleAccounts,
            )
        } else {
            EmojiLabel(
                text = accountTitle,
                modifier = titleModifier,
                style = titleStyle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (!compact && key.subtitle != null) {
            PublicKeyCopyText(
                key.subtitle,
                key.publicKey.orEmpty(),
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                keyboardFocusable = !multipleAccounts,
            )
        }
    }
}

/** Share-specific actions, app notices, and snackbar host below the shared Close bar. */
@Composable
internal fun ShareChatPickerTopBar(
    title: String,
    selectedAccountRef: String?,
    onDismiss: () -> Unit,
    snackbarHostState: SnackbarHostState,
    onOpenEmojiSet: ((String) -> Unit)?,
) {
    // App banners and the picker's own snackbars sit below its bar, never over the footer (#3312).
    Column {
        WhiteNoiseTopBar(
            title = title,
            onBack = onDismiss,
            containerColor = amoledSheetContainerColor(),
            navigation = WhiteNoiseTopBarNavigation.Close,
            actions = {
                if (onOpenEmojiSet != null && selectedAccountRef != null) {
                    val (origin, open) = rememberSettingsRouteClick { onOpenEmojiSet(selectedAccountRef) }
                    TextButton(onClick = open, modifier = origin) {
                        Text(stringResource(R.string.emoji_sets_open))
                    }
                }
            },
        )
        TopNoticeSlot()
        WhiteNoiseSnackbarHost(snackbarHostState)
    }
}
