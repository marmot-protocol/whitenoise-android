package dev.ipf.whitenoise.android.ui.common

import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextDirection
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.state.PeerKeyNotice

/**
 * Says which part of the quantum-safe upgrade is missing, that messages stay encrypted, and what to ask the contact.
 * A notice that holds an invite back can be continued past with [onContinue]. Any other can only be hidden, since
 * there is nothing to accept until someone invites that device again.
 */
@Composable
internal fun PeerKeyMissingReview(
    notice: PeerKeyNotice,
    npub: String,
    contactName: String?,
    onDismiss: () -> Unit,
    onContinue: () -> Unit,
    onHide: () -> Unit,
    confirmEnabled: Boolean,
    closeOnConfirm: Boolean = true,
    feedback: (@Composable () -> Unit)? = null,
) {
    val name = warningDisplayName(contactName)
    ConfirmDialog(
        title = peerKeyTitle(missing = true, contactName),
        message = peerKeyUpgradeText(notice, name),
        identity = {
            feedback?.invoke()
            PeerKeyIdentity(IdentityFormatter.short(npub))
        },
        confirmLabel = stringResource(if (notice.held) R.string.peer_key_continue else R.string.peer_key_hide_notice),
        dismissLabel = stringResource(if (notice.held) R.string.link_request_not_now else R.string.close),
        onConfirm = if (notice.held) onContinue else onHide,
        onDismiss = onDismiss,
        destructive = false,
        confirmEnabled = confirmEnabled,
        closeOnConfirm = closeOnConfirm,
        protectInput = true,
        emojiLabels = false,
        scrollTitleWithBody = true,
    )
}

/**
 * The whole explanation. MDK had a quantum-safe key for a contact with a pinned one, so a device without it may not
 * be theirs, and the last line says to check with them.
 */
@Composable
private fun peerKeyUpgradeText(
    notice: PeerKeyNotice,
    name: String?,
): String =
    listOfNotNull(
        peerKeyUpgradeState(name),
        peerKeyUpgradeStep(name, notice.held),
        notice.alert.pinnedPqKeyHashHex?.let { stringResource(R.string.peer_key_upgrade_check) },
    ).joinToString("\n\n")

/** What is missing and what still protects the messages. [name] is already sanitized and isolated. */
@Composable
internal fun peerKeyUpgradeState(name: String?): String =
    name?.let { stringResource(R.string.peer_key_upgrade_state_named, it) }
        ?: stringResource(R.string.peer_key_upgrade_state_unnamed)

/** What to ask the contact, and the way on without it when the notice is [held]. */
@Composable
private fun peerKeyUpgradeStep(
    name: String?,
    held: Boolean,
): String {
    val named = if (held) R.string.peer_key_upgrade_ask_or_continue_named else R.string.peer_key_upgrade_ask_named
    val unnamed = if (held) R.string.peer_key_upgrade_ask_or_continue_unnamed else R.string.peer_key_upgrade_ask_unnamed
    return name?.let { stringResource(named, it) } ?: stringResource(unnamed)
}

/** The contact's ID in a quiet line, left-to-right in every locale, since names can be copied. */
@Composable
internal fun PeerKeyIdentity(identity: String) {
    if (identity.isEmpty()) return
    Text(
        identity,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style =
            LocalTextStyle.current
                .merge(MaterialTheme.typography.bodySmall)
                .copy(textDirection = TextDirection.Ltr),
    )
}

/** The lines of body text a window needs to fit an invite, its notice and the notice's explanation. */
private const val HELD_NOTICE_DETAIL_LINES = 24

/**
 * Whether a notice above an invite can explain itself without pushing its action under Accept and Decline. Counting
 * lines covers both the system text size and the app's own.
 */
@Composable
private fun heldNoticeFitsDetail(): Boolean {
    val height = LocalWindowInfo.current.containerSize.height
    val lineHeight = MaterialTheme.typography.bodyMedium.lineHeight
    val line = with(LocalDensity.current) { lineHeight.toPx() }
    return height >= line * HELD_NOTICE_DETAIL_LINES
}

/** What [notice] tells the reader about the contact [name], or null above an invite with no room for it. */
@Composable
internal fun peerKeyNoticeDetail(
    notice: PeerKeyNotice,
    name: String?,
): String? =
    when {
        notice.held && !heldNoticeFitsDetail() -> null
        notice.alert.observedPqKeyHashHex == null -> peerKeyUpgradeState(name)
        name != null -> stringResource(R.string.peer_key_changed_detail_named, name)
        else -> stringResource(R.string.peer_key_changed_detail_unnamed)
    }
