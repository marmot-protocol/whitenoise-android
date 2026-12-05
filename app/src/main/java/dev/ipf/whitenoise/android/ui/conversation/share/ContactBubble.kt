package dev.ipf.whitenoise.android.ui.conversation.share

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationEmbedCard
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationEmbedIconDisc
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationEmbedPadding
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMessageMetrics

private const val CONTACT_LABEL_CODE_POINTS = 256

/** Bounds both shortcode scanning and text measurement without changing the contact used by an action. */
private fun String.contactCardLabel(): String {
    val prefix = take(CONTACT_LABEL_CODE_POINTS * 2)
    if (prefix.codePointCount(0, prefix.length) <= CONTACT_LABEL_CODE_POINTS) return prefix
    return prefix.substring(0, prefix.offsetByCodePoints(0, CONTACT_LABEL_CODE_POINTS))
}

/**
 * Contact-card bubble drawn from the share caption (name + phone), so no vCard
 * blob fetch is needed to render it. The portable `.vcf` still rides the
 * message as a saveable attachment for any client. Actions request that exact
 * encrypted attachment only after the reader taps; the caption stays visible meanwhile.
 */
@Composable
internal fun ContactMessageBubble(
    contact: SharedContact,
    busy: Boolean,
    error: String?,
    onView: () -> Unit,
    onAdd: () -> Unit,
    onSave: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val displayName = remember(contact) { contact.displayName.contactCardLabel() }
    val displayPhone = remember(contact.phone) { contact.phone?.contactCardLabel() }
    val displayEmail = remember(contact.email) { contact.email?.contactCardLabel() }
    ConversationEmbedCard(modifier = modifier.width(ConversationMessageMetrics.RichContentCanvasWidth)) {
        Column(Modifier.padding(ConversationEmbedPadding)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ConversationEmbedIconDisc(painterResource(R.drawable.ic_person))
                Spacer(Modifier.width(12.dp))
                Column {
                    EmojiLabel(
                        displayName,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    displayPhone?.let {
                        Text(
                            it,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    displayEmail?.let {
                        Text(
                            it,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            ContactCardActions(busy, error, onView, onAdd, onSave)
        }
    }
}

/** Keeps progress, retry feedback, and system contact actions on the same card as its caption. */
@Composable
@Suppress("FunctionNaming")
private fun ContactCardActions(
    busy: Boolean,
    error: String?,
    onView: () -> Unit,
    onAdd: () -> Unit,
    onSave: () -> Unit,
) {
    if (busy) CircularProgressIndicator(Modifier.padding(top = 8.dp).size(20.dp))
    if (error != null) {
        Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        ContactCardAction(Modifier.weight(1f), R.string.contact_view_short, R.string.contact_view, !busy, onView)
        ContactCardAction(Modifier.weight(1f), R.string.contact_add_short, R.string.contact_add, !busy, onAdd)
        ContactCardAction(Modifier.weight(1f), R.string.contact_save_short, R.string.contact_save_vcf, !busy, onSave)
    }
}

/** Compact visible labels keep all actions in one row; the full names remain available to accessibility. */
@Composable
@Suppress("FunctionNaming")
private fun ContactCardAction(
    modifier: Modifier,
    @StringRes labelRes: Int,
    @StringRes descriptionRes: Int,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val description = stringResource(descriptionRes)
    TextButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.heightIn(min = 48.dp).semantics { contentDescription = description },
        contentPadding = PaddingValues(horizontal = 0.dp),
    ) {
        Text(
            stringResource(labelRes),
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
