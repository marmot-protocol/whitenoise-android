package dev.ipf.whitenoise.android.ui.common

import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextDirection
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.state.PeerKeyNotice

/** Describe what the app observed. Keep Cancel fixed and the details reachable in a short window. */
@Composable
internal fun PeerKeyMissingReview(
    notice: PeerKeyNotice,
    npub: String,
    contactName: String?,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    confirmEnabled: Boolean,
    closeOnConfirm: Boolean = true,
    blocksJoin: Boolean = false,
    feedback: (@Composable () -> Unit)? = null,
    hideAction: (() -> Unit)? = null,
) {
    val displayName = warningDisplayName(contactName)
    val observation = peerKeyMissingObservation(notice, displayName)
    val consequence = stringResource(R.string.peer_key_review_missing_consequence)
    val requirement = stringResource(R.string.peer_key_review_missing_requirement)
    val inviteNote = if (blocksJoin) stringResource(R.string.peer_key_review_missing_wait_to_join) else null
    val compact = LocalWindowLayout.current.heightClass == WindowHeightClass.Compact
    val shortIdentity = IdentityFormatter.short(npub)
    val shortIdentityBeforeConfirm = compact && displayName == null
    ConfirmDialog(
        title = stringResource(R.string.peer_key_review_missing_title),
        message = if (compact) null else observation,
        identity = {
            if (!compact) {
                Text(consequence)
                Text(requirement)
                inviteNote?.let { Text(it) }
            }
            feedback?.invoke()
            if (!shortIdentityBeforeConfirm) PeerKeyMissingIdentity(shortIdentity)
            PeerKeyMissingIdentity(npub)
            if (hideAction != null) {
                TextButton(onClick = hideAction, enabled = confirmEnabled) {
                    Text(stringResource(R.string.peer_key_hide_warning))
                }
            }
        },
        confirmLabel = stringResource(R.string.peer_key_review_missing_accept),
        onConfirm = onConfirm,
        onDismiss = onDismiss,
        destructive = true,
        confirmEnabled = confirmEnabled,
        closeOnConfirm = closeOnConfirm,
        protectInput = true,
        emojiLabels = false,
        scrollTitleWithBody = true,
        compactNotice =
            if (compact) {
                {
                    val textStyle = MaterialTheme.typography.bodySmall
                    Text(
                        "$observation\n$consequence",
                        modifier = Modifier.semantics { heading() },
                        style =
                            textStyle.copy(
                                lineHeight = textStyle.fontSize * 1.2f,
                                textDirection = TextDirection.Content,
                            ),
                    )
                    Text(requirement)
                    inviteNote?.let { Text(it) }
                    if (shortIdentityBeforeConfirm) PeerKeyMissingIdentity(shortIdentity)
                }
            } else {
                null
            },
    )
}

/** A previous pin can be absent on a residual alert. Claim a previous key only when the observation has one. */
@Composable
private fun peerKeyMissingObservation(
    notice: PeerKeyNotice,
    displayName: String?,
): String {
    val hadKey = notice.alert.pinnedPqKeyHashHex != null
    return if (displayName == null) {
        stringResource(
            if (hadKey) R.string.peer_key_review_missing_unnamed else R.string.peer_key_review_unseen_unnamed,
        )
    } else {
        val template = if (hadKey) R.string.peer_key_review_missing_named else R.string.peer_key_review_unseen_named
        stringResource(template, displayName)
    }
}

/** Keep both forms of the contact ID left-to-right in every locale. */
@Composable
private fun PeerKeyMissingIdentity(identity: String) {
    if (identity.isEmpty()) return
    Text(identity, style = LocalTextStyle.current.copy(textDirection = TextDirection.Ltr))
}
