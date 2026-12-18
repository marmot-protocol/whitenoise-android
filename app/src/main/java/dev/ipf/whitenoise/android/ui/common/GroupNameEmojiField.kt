@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.common

import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R

/**
 * Shared group-name input chrome; picker ownership stays with each screen. The screen passes the same
 * [emojiAnchor] to its picker sheet so the sheet opens underneath this field.
 */
@Suppress("FunctionNaming")
@Composable
internal fun GroupNameEmojiField(
    state: TextFieldState,
    label: String,
    emojiPickerOpen: Boolean,
    onEmojiPickerClick: () -> Unit,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    emojiAnchor: EmojiSheetFieldAnchor? = null,
) {
    val openBelowField = rememberEmojiSheetOpener(emojiAnchor)
    WhiteNoiseTextField(
        state = state,
        label = { Text(label) },
        lineLimits = TextFieldLineLimits.SingleLine,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
        enabled = enabled,
        emojiArtwork = true,
        leadingIcon = {
            TextEntryEmojiAction(
                pickerOpen = emojiPickerOpen,
                enabled = enabled,
                onClick = { openBelowField(onEmojiPickerClick) },
            )
        },
        modifier = emojiAnchor?.let { modifier.emojiSheetFieldAnchor(it) } ?: modifier,
    )
}

/**
 * The shared leading action for text entry surfaces that can insert emoji.
 * Containers still own their picker lifecycle (inline for the composer and a
 * sheet for forms), while this pins the visual and accessibility contract.
 */
@Suppress("FunctionNaming")
@Composable
internal fun TextEntryEmojiAction(
    pickerOpen: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    togglesKeyboard: Boolean = false,
    iconSize: Dp = TextEntryEmojiIconSize,
    emojiIcon: Painter? = null,
) {
    val showKeyboard = pickerOpen && togglesKeyboard
    val containerColor =
        if (pickerOpen) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.surface.copy(alpha = 0f)
        }
    val contentColor =
        if (pickerOpen) {
            MaterialTheme.colorScheme.onSecondaryContainer
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        }

    SlotIconButton(
        onClick = onClick,
        enabled = enabled,
        // The open-picker fill keeps the full 48 dp circle it always had in a square slot.
        highlightMax = TextEntryEmojiActionSize,
        containerColor = containerColor,
        contentColor = contentColor,
        modifier =
            modifier
                .size(TextEntryEmojiActionSize)
                .semantics {
                    role = Role.Button
                    selected = pickerOpen
                },
    ) {
        Icon(
            painter =
                if (!showKeyboard && emojiIcon != null) {
                    emojiIcon
                } else {
                    painterResource(if (showKeyboard) R.drawable.ic_keyboard else R.drawable.ic_emoji_smileys)
                },
            contentDescription =
                stringResource(
                    if (showKeyboard) R.string.show_keyboard else R.string.open_emoji_picker,
                ),
            modifier = Modifier.size(iconSize),
        )
    }
}

internal val TextEntryEmojiActionSize = 48.dp
internal val TextEntryEmojiIconSize = 22.dp
