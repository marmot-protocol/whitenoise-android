@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.automaticMediaBlockedFor
import dev.ipf.whitenoise.android.state.labelFor
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.common.allowedAvatarSource
import dev.ipf.whitenoise.android.ui.group.groupMemberRowKeys
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSizes
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder

/** One person an outgoing message was delivered to. Only a composed row calls [identity] for the name and picture. */
internal class MessageDetailsRecipient(
    val key: String,
    val identity: () -> MessageRecipientIdentity,
)

/** The name and picture a delivery row shows for one recipient. */
internal data class MessageRecipientIdentity(
    val title: String,
    val seed: String,
    val avatarUrl: String?,
    val allowRemoteAvatarFetch: Boolean = true,
)

/** Outgoing messages list the other members as recipients; incoming ones show the sender instead. */
internal fun messageDetailsRecipients(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    mine: Boolean,
): List<MessageDetailsRecipient> {
    if (!mine) return emptyList()
    val self = appState.activeAccount?.accountIdHex
    val members = controller.presentedMembers.filterNot { it.memberIdHex.equals(self, ignoreCase = true) }
    return members.zip(groupMemberRowKeys(members)) { member, key ->
        MessageDetailsRecipient(key) { messageRecipientIdentity(controller, appState, member.memberIdHex) }
    }
}

/** Resolves one recipient's name and picture, failing closed for people whose media is blocked. */
private fun messageRecipientIdentity(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    memberIdHex: String,
): MessageRecipientIdentity {
    val allowRemote = !controller.automaticMediaBlockedFor(memberIdHex)
    return MessageRecipientIdentity(
        title = appState.displayName(memberIdHex),
        seed = memberIdHex,
        avatarUrl =
            allowedAvatarSource(
                appState.contactAvatarSource(memberIdHex, controller.boundAccountRef),
                allowRemoteFetch = allowRemote,
            ),
        allowRemoteAvatarFetch = allowRemote,
    )
}

/** Every recipient of an outgoing message with its delivery state, on one card below the overview. */
internal fun LazyListScope.messageRecipientItems(
    recipients: List<MessageDetailsRecipient>,
    status: MessageStatus,
) {
    itemsIndexed(
        recipients,
        key = { _, person -> person.key },
        contentType = { _, _ -> "recipient" },
    ) { index, recipient ->
        Box(Modifier.padding(top = if (index == 0) WhiteNoiseSpacing.FormField else 0.dp).clipToBounds()) {
            MessageRecipientsCardSlice(first = index == 0, last = index == recipients.lastIndex)
            MessageRecipientRow(recipient, status)
        }
    }
}

/** One recipient's name, picture and delivery state. */
@Composable
private fun MessageRecipientRow(
    delivery: MessageDetailsRecipient,
    status: MessageStatus,
) {
    val recipient = delivery.identity()
    val statusText = labelFor(status, messageStatusLabels())
    ListItem(
        headlineContent = { EmojiLabel(recipient.title) },
        supportingContent = { Text(statusText) },
        leadingContent = {
            Avatar(
                title = recipient.title,
                seed = recipient.seed,
                size = DeliveryAvatarSize,
                pictureUrl = recipient.avatarUrl,
                pictureDomain = AvatarImageLoader.publicProfiles(),
                followedAccount = recipient.seed,
                allowRemoteFetch = recipient.allowRemoteAvatarFetch,
            )
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

/**
 * Draws one row's part of the card all recipients share. The card runs a row's height past an edge that joins
 * another row, and the clipping parent hides that part, so the corners and outline appear only at the ends.
 */
@Composable
private fun BoxScope.MessageRecipientsCardSlice(
    first: Boolean,
    last: Boolean,
) {
    val shape = MaterialTheme.shapes.large
    val outline = amoledOutlineBorder()
    Box(
        Modifier
            .matchParentSize()
            .layout { measurable, constraints ->
                val row = constraints.maxHeight
                val above = if (first) 0 else row
                val below = if (last) 0 else row
                val card = measurable.measure(Constraints.fixed(constraints.maxWidth, above + row + below))
                layout(constraints.maxWidth, row) { card.place(0, -above) }
            }.then(if (outline != null) Modifier.border(outline, shape) else Modifier)
            .background(MaterialTheme.colorScheme.surfaceContainerLow, shape),
    )
}

/** The picture size of the sender and of every recipient. */
internal val DeliveryAvatarSize = WhiteNoiseSizes.AvatarCompact
