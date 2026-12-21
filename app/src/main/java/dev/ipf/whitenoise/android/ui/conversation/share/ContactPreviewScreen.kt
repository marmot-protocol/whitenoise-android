package dev.ipf.whitenoise.android.ui.conversation.share

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSelectionCheckbox
import dev.ipf.whitenoise.android.ui.common.nativePageBody
import dev.ipf.whitenoise.android.ui.common.nativePageFooter
import dev.ipf.whitenoise.android.ui.common.nativePageHeader
import dev.ipf.whitenoise.android.ui.conversation.MeasuredPlaybackDialog
import dev.ipf.whitenoise.android.ui.icons.Icons
import dev.ipf.whitenoise.android.ui.icons.filled.Email
import dev.ipf.whitenoise.android.ui.icons.filled.Phone
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder
import dev.ipf.whitenoise.android.ui.theme.floatingControlFabElevation
import dev.ipf.whitenoise.android.ui.theme.isAmoledSurfaceTheme

private val ContactRowInset = WhiteNoiseSpacing.CompactScreenMargin + Dimens.spaceXs

/**
 * Full-screen confirmation for a contact share: the picked contact's name plus
 * the (single) phone the user tapped and any best-effort email, each toggleable
 * before sending. Nothing is sent until [onSend]. A no-permission phone-row
 * pick only ever yields one number; multiple-number selection would require
 * READ_CONTACTS, which this flow deliberately avoids.
 */
@Composable
internal fun ContactPreviewScreen(
    contact: SharedContact,
    onDismiss: () -> Unit,
    origin: Rect? = null,
    onSend: (SharedContact) -> Unit,
) {
    MeasuredPlaybackDialog(
        origin = origin,
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        var includePhone by remember { mutableStateOf(contact.phone != null) }
        var includeEmail by remember { mutableStateOf(contact.email != null) }
        var sending by remember { mutableStateOf(false) }
        val canSend = (includePhone && contact.phone != null) || (includeEmail && contact.email != null)

        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Box(modifier = Modifier.fillMaxSize().nativePageBody()) {
                Column(modifier = Modifier.fillMaxSize()) {
                    Row(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .nativePageHeader()
                                .statusBarsPadding()
                                .padding(Dimens.spaceXs),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(onClick = dismiss) {
                            Icon(
                                painterResource(R.drawable.ic_close),
                                contentDescription = stringResource(R.string.close),
                            )
                        }
                        Text(
                            stringResource(R.string.share_contact_title),
                            style = MaterialTheme.typography.titleMedium,
                        )
                    }
                    Row(
                        modifier = Modifier.padding(horizontal = ContactRowInset, vertical = Dimens.spaceMd),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Surface(shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer) {
                            Icon(
                                painterResource(R.drawable.ic_person),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.padding(Dimens.spaceMd).size(28.dp),
                            )
                        }
                        Spacer(Modifier.width(Dimens.spaceLg))
                        EmojiLabel(
                            contact.displayName,
                            style = MaterialTheme.typography.titleLarge,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    contact.phone?.let { phone ->
                        ContactFieldRow(
                            icon = Icons.Default.Phone,
                            value = phone,
                            label = stringResource(R.string.contact_field_phone),
                            checked = includePhone,
                            onCheckedChange = { includePhone = it },
                        )
                    }
                    contact.email?.let { email ->
                        ContactFieldRow(
                            icon = Icons.Default.Email,
                            value = email,
                            label = stringResource(R.string.contact_field_email),
                            checked = includeEmail,
                            onCheckedChange = { includeEmail = it },
                        )
                    }
                }
                ContactPreviewSendButton(
                    canSend = canSend,
                    sending = sending,
                    onClick = {
                        if (sending || !canSend) return@ContactPreviewSendButton
                        sending = true
                        val selected =
                            contact.copy(
                                phone = contact.phone?.takeIf { includePhone },
                                email = contact.email?.takeIf { includeEmail },
                            )
                        close { onSend(selected) }
                    },
                    modifier =
                        Modifier
                            .align(Alignment.BottomEnd)
                            .nativePageFooter()
                            .navigationBarsPadding()
                            .padding(Dimens.spaceXl),
                )
            }
        }
    }
}

/** Keeps the existing contact Send placement and marks unavailable sends while the dialog closes. */
@Suppress("FunctionNaming")
@Composable
private fun ContactPreviewSendButton(
    canSend: Boolean,
    sending: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val amoled = isAmoledSurfaceTheme()
    val allowed = canSend && !sending
    val outline = amoledOutlineBorder(enabled = allowed)
    FloatingActionButton(
        onClick = onClick,
        modifier =
            modifier
                .then(if (outline != null) Modifier.border(outline, FloatingActionButtonDefaults.shape) else Modifier)
                .semantics { if (!allowed) disabled() },
        containerColor =
            when {
                amoled -> scheme.surface
                canSend -> scheme.primary
                else -> scheme.surfaceVariant
            },
        contentColor =
            when {
                amoled && canSend -> scheme.onSurface
                canSend -> scheme.onPrimary
                else -> scheme.onSurfaceVariant
            },
        elevation = floatingControlFabElevation(),
    ) {
        Icon(
            painterResource(R.drawable.ic_arrow_upward),
            contentDescription = stringResource(R.string.send),
        )
    }
}

/** The whole field row owns toggle semantics, including the space around its value and circular mark. */
@Composable
private fun ContactFieldRow(
    icon: ImageVector,
    value: String,
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .toggleable(value = checked, role = Role.Checkbox, onValueChange = onCheckedChange)
                .padding(horizontal = ContactRowInset, vertical = Dimens.spaceSm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimens.spaceLg),
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Column(modifier = Modifier.weight(1f)) {
            Text(value, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        WhiteNoiseSelectionCheckbox(checked = checked)
    }
}
