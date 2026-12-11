@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.core.ShortcodeComposer
import dev.ipf.whitenoise.android.ui.BuiltinEmojiSet
import dev.ipf.whitenoise.android.ui.EmojiData
import dev.ipf.whitenoise.android.ui.EmojiEntry
import dev.ipf.whitenoise.android.ui.EmojiShortcodes
import dev.ipf.whitenoise.android.ui.LocalCustomEmoji
import dev.ipf.whitenoise.android.ui.LocalHiddenBuiltinEmojiSets
import dev.ipf.whitenoise.android.ui.hides
import dev.ipf.whitenoise.android.ui.navigation.floatingDictationAnchor
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal const val EMOJI_SUGGESTIONS_TEST_TAG = "composer.emoji_suggestions"
private const val MAX_EMOJI_SUGGESTIONS = 12
private val EmojiSuggestionGlyphSize = 28.dp

/** Stable test tag for one suggestion. */
internal fun emojiSuggestionTestTag(index: Int): String = "composer.emoji_suggestion.$index"

/**
 * User-defined aliases retain priority while bundled families compete with Unicode name matches.
 * Removed pre-installed sets are left out before ranking, so they never take a slot.
 */
internal fun emojiSuggestions(
    entries: List<EmojiEntry>,
    customShortcodes: List<String>,
    query: String,
    hiddenSets: Set<BuiltinEmojiSet> = emptySet(),
): List<String> {
    val custom = customShortcodes.filterNot { it in EmojiShortcodes.builtins }
    val visible = entries.filterNot { hiddenSets.hides(it.emoji) }
    val named = EmojiData.search(visible, query, MAX_EMOJI_SUGGESTIONS).map { it.emoji }
    return (ShortcodeComposer.matchingShortcodes(custom, query) + named).distinct().take(MAX_EMOJI_SUGGESTIONS)
}

/**
 * Emoji completion for a `:token` before the caret, prioritizing user-defined shortcodes, then
 * ranking bundled and Unicode emoji together by name. A sibling strip above the composer, like the mention picker.
 */
@Composable
internal fun EmojiShortcodeSuggestions(
    field: TextFieldValue,
    onPick: (TextFieldValue) -> Unit,
    modifier: Modifier = Modifier,
) {
    val active =
        remember(field.text, field.selection) {
            field.selection
                .takeIf { it.collapsed }
                ?.let { ShortcodeComposer.activeQuery(field.text, it.start) }
        }
    val context = LocalContext.current
    val custom = LocalCustomEmoji.current
    val hiddenSets = LocalHiddenBuiltinEmojiSets.current
    val suggestions by produceState(emptyList<String>(), active?.query, custom, hiddenSets) {
        val query = active?.query
        if (query == null) {
            value = emptyList()
            return@produceState
        }
        val entries = withContext(Dispatchers.IO) { EmojiData.load(context) }
        value =
            withContext(Dispatchers.Default) {
                emojiSuggestions(entries, custom.composerShortcodes, query, hiddenSets)
            }
    }
    val visibleSuggestions =
        suggestions.filter {
            !EmojiShortcodes.isShortcode(it) ||
                (!hiddenSets.hides(it) && (it in custom.composerShortcodes || it in EmojiShortcodes.builtins))
        }
    val present = active != null && visibleSuggestions.isNotEmpty()
    ComposerSuggestionReveal(present = present, modifier = modifier) {
        val activeQuery = active ?: return@ComposerSuggestionReveal
        Surface(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .floatingDictationAnchor()
                    .padding(horizontal = 8.dp, vertical = 4.dp)
                    .testTag(EMOJI_SUGGESTIONS_TEST_TAG),
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surfaceContainer,
            border = amoledOutlineBorder(),
        ) {
            LazyRow(contentPadding = PaddingValues(horizontal = 4.dp)) {
                itemsIndexed(visibleSuggestions, key = { _, emoji -> emoji }) { index, emoji ->
                    EmojiTapTarget(
                        emoji = emoji,
                        onClick = {
                            val insertion =
                                ShortcodeComposer.insert(field.text, activeQuery, field.selection.start, emoji)
                            onPick(TextFieldValue(insertion.text, TextRange(insertion.selection)))
                        },
                        modifier = Modifier.testTag(emojiSuggestionTestTag(index)),
                        glyphSize = EmojiSuggestionGlyphSize,
                    )
                }
            }
        }
    }
}
