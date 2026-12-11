package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.core.MentionComposer
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val PICKER_MENTION_PREFIX = "@npub1"

internal data class ChatDraftMention(
    val range: IntRange,
    val npub: String,
    val accountIdHex: String?,
)

/** Extracts picker-shaped mentions from the selected draft text. Cut references never reach the decoder. */
internal fun chatDraftMentions(
    text: String,
    decodeNpub: (String) -> String?,
): List<ChatDraftMention> =
    MentionComposer.chipRanges(text).map { range ->
        val npub = text.substring(range.first + 1, range.last + 1)
        val accountIdHex = npub.takeIf(MentionComposer::looksLikeFullNpub)?.let(decodeNpub)
        ChatDraftMention(range, npub, accountIdHex)
    }

/** Changes only the preview labels, preserving punctuation, prose, and the saved source text. */
internal fun chatDraftMentionText(
    text: String,
    mentions: List<ChatDraftMention>,
    displayName: (String) -> String?,
): String {
    if (mentions.isEmpty()) return text
    return buildString {
        var offset = 0
        for (mention in mentions) {
            append(text, offset, mention.range.first)
            append(MentionComposer.chipDisplayLabel(mention.npub, mention.accountIdHex?.let(displayName)))
            offset = mention.range.last + 1
        }
        append(text, offset, text.length)
    }
}

/** Parses only a visible draft off-main and observes names in the row account's existing presentation cache. */
@Composable
internal fun rememberChatDraftMentionText(
    text: String?,
    appState: WhiteNoiseAppState,
    accountRef: String?,
): String? {
    val firstMention = text?.indexOf(PICKER_MENTION_PREFIX) ?: -1
    if (text == null || firstMention < 0) return text

    val canHydrate = accountRef != null && accountRef == appState.activeAccountRef
    val mentions = remember(appState, accountRef, text) { mutableStateOf<List<ChatDraftMention>?>(null) }
    LaunchedEffect(mentions, canHydrate) {
        val parsed = withContext(Dispatchers.Default) { chatDraftMentions(text, appState::accountIdHexForMention) }
        mentions.value = parsed
        if (canHydrate && accountRef == appState.activeAccountRef) {
            val unresolved =
                parsed
                    .mapNotNull { it.accountIdHex }
                    .filter { appState.contactDisplayNameCachedOrNull(accountRef, it) == null }
            appState.requestProfiles(unresolved)
        }
    }
    return remember(mentions) {
        derivedStateOf {
            mentions.value?.let { parsed ->
                chatDraftMentionText(text, parsed) { appState.contactDisplayNameCachedOrNull(accountRef, it) }
            } ?: (text.take(firstMention + PICKER_MENTION_PREFIX.length) + "…")
        }
    }.value
}
