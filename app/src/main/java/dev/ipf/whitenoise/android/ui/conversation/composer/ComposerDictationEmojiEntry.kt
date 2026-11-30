package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Test tag of the Emoji entry the short active dictation row keeps once its toolbar groups are gone. */
internal const val COMPOSER_DICTATION_EMOJI_TAG = "composer.dictation.emoji"

/** Room the short dictation row's Emoji entry takes at the start of the pill: one slot and the toolbar gutter. */
internal val DictationEmojiWidth = ComposerShortcutPitch + ComposerToolbarGutter

/**
 * Whether the short active dictation row has room for its Emoji entry, where this is the compact tool room: the row's
 * width less its protected controls, which include the current [dictationControlsWidth], and a readable editor. The
 * entry also leaves room for the widest dictation commands, so it never makes the mandatory outcomes scroll and does
 * not come and go as those commands resize.
 */
internal fun Float.fitsDictationEmoji(dictationControlsWidth: Dp): Boolean {
    val commandGrowth = (DICTATION_ACTIVE_ACTIONS_WIDTH - dictationControlsWidth).coerceAtLeast(0.dp)
    return this - commandGrowth.value - DictationEmojiWidth.value >= 0f
}

/** Sizes the short dictation row's Emoji entry like a toolbar slot. */
internal val ComposerDictationEmojiSlot: Modifier =
    Modifier
        .width(ComposerShortcutPitch)
        .height(ComposerShortcutTarget)
        .testTag(COMPOSER_DICTATION_EMOJI_TAG)
