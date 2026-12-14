package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.isSpecified
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.common.AgentAccountBadge
import dev.ipf.whitenoise.android.ui.common.isKnownAgentAccount
import dev.ipf.whitenoise.android.ui.theme.Dimens

/** Tags the whole sender header, name and any inline photo, so tests can measure it in every layout. */
internal const val MESSAGE_SENDER_HEADER_TEST_TAG = "message-sender-header"

/**
 * Group message sender-name header: shows the sender's display name and, when the sender is a known AI agent,
 * pairs it with the compact [AgentAccountBadge] and includes the localized agent label in the merged row text.
 * A [leadingPhoto] is decorative and keeps the header one name line tall.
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
    // Decorative sender photo before the name (wide group messages), drawn at the name's line height.
    leadingPhoto: (@Composable (size: Dp) -> Unit)? = null,
) {
    val isAgent = isKnownAgentAccount(senderAccountIdHex)
    val agentDescription = stringResource(R.string.agent_account_badge_description)
    val mergedLabel = if (isAgent) "$displayName, $agentDescription" else displayName
    val labelModifier =
        modifier
            .testTag(MESSAGE_SENDER_HEADER_TEST_TAG)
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
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs),
            modifier = labelModifier,
        ) {
            if (leadingPhoto != null) {
                // The name already labels the header, so the photo's initial is not read again.
                Box(Modifier.clearAndSetSemantics {}) { leadingPhoto(senderNameLineHeight()) }
            }
            // One line, as with the agent badge, so the photo's width can never wrap the name onto a second line.
            EmojiLabel(
                displayName,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = color,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (isAgent) AgentAccountBadge(compact = true)
        }
    }
}

/** Line height of the sender-name label, so the inline photo is no taller than the name it precedes. */
@Composable
private fun senderNameLineHeight(): Dp {
    val style = MaterialTheme.typography.labelMedium
    val lineHeight = if (style.lineHeight.isSpecified) style.lineHeight else style.fontSize
    return with(LocalDensity.current) { lineHeight.toDp() }
}
