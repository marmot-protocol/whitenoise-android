package dev.ipf.whitenoise.android.ui.common

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType

/**
 * Keyboard options for text that has to stay exactly as typed: keys, links, relay addresses and color codes. Compose
 * leaves the keyboard's corrections on for every text keyboard, `KeyboardType.Uri` included. Use `copy` to add a
 * keyboard type or action.
 */
internal val ExactTextKeyboard =
    KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false)

/** [ExactTextKeyboard] with the link layout, for web links and relay addresses. */
internal val ExactLinkKeyboard = ExactTextKeyboard.copy(keyboardType = KeyboardType.Uri)
