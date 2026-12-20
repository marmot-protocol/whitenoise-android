@file:Suppress("FunctionNaming") // Jetpack Compose functions use UpperCamelCase.

package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.ProseTextField
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseDropdownMenu
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseFilledIconButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseMenuItem
import dev.ipf.whitenoise.android.ui.common.explainOnLongPress
import dev.ipf.whitenoise.android.ui.conversation.composer.composerExplanation
import dev.ipf.whitenoise.android.ui.theme.Radii

private val ADD_MORE_TILE = 56.dp

/**
 * Caption and send affordance for the legacy staging route, which is the only path that still sends
 * from this screen. The redesigned preview opened from the composer shelf has no bottom bar at all.
 */
@Composable
internal fun MediaPreviewSendBar(
    initialCaption: String,
    sending: Boolean,
    sendEnabled: Boolean,
    preparing: Boolean = false,
    onSend: (String) -> Unit,
) {
    // Seeded from the composer draft so text typed before attaching carries
    // into the caption instead of silently waiting behind the send.
    val caption = rememberTextFieldState(initialCaption)
    Column(Modifier.fillMaxWidth().imePadding()) {
        if (preparing) AttachmentPreparationStatus()
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ProseTextField(
                state = caption,
                containerModifier = Modifier.weight(1f),
                placeholder = { Text(stringResource(R.string.add_caption)) },
                maxLines = 4,
                enabled = !sending,
                colors = previewCaptionFieldColors(),
            )
            WhiteNoiseFilledIconButton(
                onClick = { onSend(caption.text.toString()) },
                enabled = sendEnabled,
                modifier =
                    Modifier
                        .size(56.dp)
                        .explainOnLongPress(
                            composerExplanation(
                                R.string.send,
                                R.string.explanation_media_preview_send,
                            ),
                        ),
                shape = CircleShape,
                colors =
                    IconButtonDefaults.filledIconButtonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                        disabledContainerColor = MaterialTheme.colorScheme.surface,
                    ),
            ) {
                Icon(
                    painterResource(R.drawable.ic_arrow_upward),
                    contentDescription = stringResource(R.string.send),
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

/** Pairs native caption, cursor and outline colors with the current viewer surface. */
@Composable
private fun previewCaptionFieldColors() =
    OutlinedTextFieldDefaults.colors(
        focusedTextColor = MaterialTheme.colorScheme.onBackground,
        unfocusedTextColor = MaterialTheme.colorScheme.onBackground,
        disabledTextColor = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.6f),
        cursorColor = MaterialTheme.colorScheme.primary,
        focusedBorderColor = MaterialTheme.colorScheme.primary,
        unfocusedBorderColor = MaterialTheme.colorScheme.outline,
        focusedPlaceholderColor = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.6f),
        unfocusedPlaceholderColor = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.6f),
    )

/** Retains the native photo/document acquisition choices beside the staged send-order thumbnails. */
@Composable
internal fun AddMoreThumb(
    enabled: Boolean,
    onAddPhotos: () -> Unit,
    onAddDocuments: () -> Unit,
) {
    // Anchor a DropdownMenu to the tile so the user can add either kind to a
    // mixed shelf — the tile alone can't know which the user wants to append.
    var menuOpen by remember { mutableStateOf(false) }
    Box {
        IconButton(
            onClick = { if (enabled) menuOpen = true },
            enabled = enabled,
            modifier =
                Modifier
                    .size(ADD_MORE_TILE)
                    .clip(RoundedCornerShape(Radii.md))
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .explainOnLongPress(
                        composerExplanation(
                            R.string.media_attachment_add_more,
                            R.string.explanation_media_preview_add_more,
                        ),
                    ),
        ) {
            Icon(
                painterResource(R.drawable.ic_add),
                contentDescription = stringResource(R.string.media_attachment_add_more),
                tint = MaterialTheme.colorScheme.onBackground,
            )
        }
        WhiteNoiseDropdownMenu(
            expanded = menuOpen,
            onDismissRequest = { menuOpen = false },
            keyboardPreserving = true,
            items =
                listOf(
                    WhiteNoiseMenuItem(label = stringResource(R.string.attach_photo_library), onClick = onAddPhotos),
                    WhiteNoiseMenuItem(label = stringResource(R.string.attach_document), onClick = onAddDocuments),
                ),
        )
    }
}
