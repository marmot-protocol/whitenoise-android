package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import dev.ipf.whitenoise.android.ui.EmojiData
import dev.ipf.whitenoise.android.ui.EmojiEntry
import dev.ipf.whitenoise.android.ui.EmojiShortcodes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Lazily pre-warms [EmojiData] off Main once per composer mount so opening the picker is instant. */
@Composable
internal fun prewarmEmojiDataEffect() {
    val context = LocalContext.current
    LaunchedEffect(context) { EmojiData.prewarm(context) }
}

/** Loads localized emoji entries with warm-cache initial value and purpose-aware filtering. */
@Composable
internal fun rememberLoadedEmojiEntries(purpose: EmojiPickerPurpose): List<EmojiEntry> {
    val context = LocalContext.current
    val initialEntries =
        remember(context, purpose) {
            val cached = EmojiData.cachedOrNull(context) ?: return@remember emptyList()
            filterEmojiEntriesForPurpose(cached, purpose)
        }
    val loadedEntries by produceState(initialValue = initialEntries, context, purpose) {
        if (initialEntries.isNotEmpty()) {
            value = initialEntries
            return@produceState
        }
        value = withContext(Dispatchers.IO) { filterEmojiEntriesForPurpose(EmojiData.load(context), purpose) }
    }
    return loadedEntries
}

private fun filterEmojiEntriesForPurpose(
    entries: List<EmojiEntry>,
    purpose: EmojiPickerPurpose,
): List<EmojiEntry> =
    if (purpose == EmojiPickerPurpose.GROUP_IMAGE) {
        entries.filter { !(it.emoji.startsWith(':') && EmojiShortcodes.isShortcode(it.emoji)) }
    } else {
        entries
    }
