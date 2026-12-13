@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.clickable
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.EmojiLabel

/** Sender name above an agent operation; opens the profile when wide group mode hides the avatar. */
@Composable
internal fun AgentOperationSenderLabel(
    name: String,
    clickable: Boolean,
    senderModifier: Modifier,
    onSenderClick: () -> Unit,
) {
    val labelModifier =
        if (clickable) {
            senderModifier.clickable(
                onClickLabel = stringResource(R.string.chat_list_search_open_profile),
                role = Role.Button,
                onClick = onSenderClick,
            )
        } else {
            Modifier
        }
    EmojiLabel(
        text = name,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = labelModifier,
    )
}
