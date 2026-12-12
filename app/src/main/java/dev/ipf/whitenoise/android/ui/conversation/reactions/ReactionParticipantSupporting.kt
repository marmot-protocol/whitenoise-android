package dev.ipf.whitenoise.android.ui.conversation.reactions

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import dev.ipf.whitenoise.android.ui.common.PublicKeyCopyText
import dev.ipf.whitenoise.android.ui.common.abbreviatesPublicKey

/** Builds the supporting row slot for a reaction participant while keeping `Reactions.kt` within size limits. */
internal fun reactionParticipantSupporting(
    mine: Boolean,
    subtitle: String?,
    npub: String,
): (@Composable () -> Unit)? =
    subtitle?.let { text ->
        {
            if (!mine && abbreviatesPublicKey(text, npub)) {
                PublicKeyCopyText(
                    text,
                    npub,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    keyboardFocusable = true,
                )
            } else {
                ReactionParticipantSupportingText(text)
            }
        }
    }
