package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.common.AgentAccountBadge
import dev.ipf.whitenoise.android.ui.common.isKnownAgentAccount
import dev.ipf.whitenoise.android.ui.theme.Dimens

/**
 * Group message sender-name header: shows the sender's display name and, when the sender is a known AI agent,
 * pairs it with the compact [AgentAccountBadge] and includes the localized agent label in the merged row text.
 */
@OptIn(ExperimentalFoundationApi::class)
@Suppress("FunctionNaming", "LongParameterList")
@Composable
internal fun MessageSenderNameHeader(
    displayName: String,
    senderAccountIdHex: String,
    insideBubble: Boolean,
    bubbleContentColor: Color,
    rowMerged: Boolean,
    clickableEnabled: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
    // Decorative photo shown before the name in wide group bubbles; receives the name's line height.
    leadingPhoto: (@Composable (size: Dp) -> Unit)? = null,
) {
    val isAgent = isKnownAgentAccount(senderAccountIdHex)
    val agentDescription = stringResource(R.string.agent_account_badge_description)
    val mergedLabel = if (isAgent) "$displayName, $agentDescription" else displayName
    val labelModifier =
        modifier
            .messageRowChrome(rowMerged, mergedLabel)
            .combinedClickable(
                enabled = clickableEnabled,
                onClick = onClick,
                onLongClick = onLongClick,
            )
    val color = if (insideBubble) bubbleContentColor else groupAuthorColor(senderAccountIdHex)
    if (!isAgent && leadingPhoto == null) {
        EmojiLabel(
            displayName,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = color,
            modifier = labelModifier,
        )
    } else {
        val photoSize = senderNameLineHeight()
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs),
            modifier = labelModifier,
        ) {
            leadingPhoto?.invoke(photoSize)
            EmojiLabel(
                displayName,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = color,
                maxLines = if (isAgent) 1 else Int.MAX_VALUE,
                overflow = if (isAgent) TextOverflow.Ellipsis else TextOverflow.Clip,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (isAgent) AgentAccountBadge(compact = true)
        }
    }
}
