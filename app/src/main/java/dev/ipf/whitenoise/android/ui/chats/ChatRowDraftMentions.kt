package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.core.MentionComposer
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.draftMentionDisplayNameOrNull
import dev.ipf.whitenoise.android.state.warmDraftMentionDisplayNameOrNull
import dev.ipf.whitenoise.android.state.warmNostrEntityAccountIdsBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal const val PICKER_MENTION_PREFIX = "@npub1"
internal const val PENDING_DRAFT_MENTION_PLACEHOLDER = "@\u2026"

internal data class ChatDraftMention(
    val range: IntRange,
    val npub: String,
    val accountIdHex: String?,
)

/** First word-boundary `@npub1<bech32>` start in [text], or `-1` when no mention chip is present. */
internal fun firstPickerMentionStart(
    text: String,
    allowLeadingEllipsis: Boolean = false,
): Int {
    var idx = text.indexOf(PICKER_MENTION_PREFIX)
    while (idx >= 0) {
        val bodyIndex = idx + PICKER_MENTION_PREFIX.length
        val hasBoundary =
            idx == 0 ||
                text[idx - 1].isWhitespace() ||
                (allowLeadingEllipsis && idx == 1 && text[0] == '\u2026')
        if (hasBoundary && bodyIndex < text.length && isBech32BodyChar(text[bodyIndex])) {
            return idx
        }
        idx = text.indexOf(PICKER_MENTION_PREFIX, idx + 1)
    }
    return -1
}

/** True when [c] belongs to the lowercase Bech32 data alphabet (`[ac-hj-np-z02-9]`). */
private fun isBech32BodyChar(c: Char): Boolean =
    (c in 'a'..'z' && c != 'b' && c != 'i' && c != 'o') ||
        (c in '0'..'9' && c != '1')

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

/**
 * Returns a clean, non-identity display name for a draft mention chip, or null when [displayName] is
 * blank, `@`-only, a 64-character hex pubkey, or contains any `npub1` / `nprofile1` token (#5662).
 */
internal fun sanitizeDraftMentionDisplayName(
    npub: String,
    displayName: String?,
): String? {
    val cleaned = displayName?.trim { it.isWhitespace() || it == '@' } ?: return null
    val isHexPubkey64 =
        cleaned.length == HEX_PUBKEY_LENGTH &&
            cleaned.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
    val isIdentityShaped =
        cleaned.isEmpty() ||
            cleaned.equals(npub, ignoreCase = true) ||
            cleaned.contains("npub1", ignoreCase = true) ||
            cleaned.contains("nprofile1", ignoreCase = true) ||
            isHexPubkey64
    return cleaned.takeUnless { isIdentityShaped }
}

private const val HEX_PUBKEY_LENGTH = 64

/**
 * Formats one chat-list draft mention label using a valid non-key display name or `@…` so no draft
 * preview frame (pending, decoded before hydration, permanent miss, cut mention, or identity-shaped
 * nickname) exposes a raw `@npub1` or hex key (#5662).
 */
internal fun chatDraftMentionLabel(
    npub: String,
    displayName: String?,
): String = sanitizeDraftMentionDisplayName(npub, displayName)?.let { "@$it" } ?: PENDING_DRAFT_MENTION_PLACEHOLDER

/** Replaces a bare word-boundary trailing `@npub1` left when MDK truncates a long draft preview (#5662). */
internal fun sanitizeTruncatedDraftMentionText(
    text: String,
    textTruncated: Boolean,
): String {
    if (!textTruncated || !text.endsWith(PICKER_MENTION_PREFIX)) return text
    val prefixStart = text.length - PICKER_MENTION_PREFIX.length
    val hasBoundary = prefixStart == 0 || text[prefixStart - 1].isWhitespace()
    return if (hasBoundary) text.substring(0, prefixStart) + PENDING_DRAFT_MENTION_PLACEHOLDER else text
}

/** Changes only the preview labels, preserving punctuation, prose, and the saved source text. */
internal fun chatDraftMentionText(
    text: String,
    mentions: List<ChatDraftMention>,
    displayName: (String) -> String?,
): String = chatDraftMentionTextForMentions(text, mentions) { mention -> mention.accountIdHex?.let(displayName) }

/** Changes preview labels using both mention npub and hex id so invalid nicknames fall back to public names. */
internal fun chatDraftMentionTextForMentions(
    text: String,
    mentions: List<ChatDraftMention>,
    resolveDisplayName: (ChatDraftMention) -> String?,
): String {
    if (mentions.isEmpty()) return text
    return buildString {
        var offset = 0
        for (mention in mentions) {
            append(text, offset, mention.range.first)
            append(chatDraftMentionLabel(mention.npub, resolveDisplayName(mention)))
            offset = mention.range.last + 1
        }
        append(text, offset, text.length)
    }
}

/**
 * Decodes visible preview mentions once per `(appState, text)` off the main thread and hydrates unresolved
 * profiles for the active account. Keeping parsing independent of [accountRef] avoids re-decoding or flashing
 * fallbacks across account switches.
 */
@Composable
internal fun rememberDecodedPreviewMentions(
    text: String,
    appState: WhiteNoiseAppState,
    accountRef: String?,
    cacheKey: Any? = null,
    extract: (String, (String) -> String?) -> List<ChatDraftMention> = ::chatDraftMentions,
): List<ChatDraftMention>? {
    val mentions = remember(appState, text, cacheKey) { mutableStateOf<List<ChatDraftMention>?>(null) }
    LaunchedEffect(mentions) {
        val candidates =
            withContext(Dispatchers.Default) {
                buildList {
                    extract(text) { npub ->
                        add(npub)
                        null
                    }
                }
            }
        if (candidates.isNotEmpty()) appState.warmNostrEntityAccountIdsBlocking(candidates)
        mentions.value = withContext(Dispatchers.Default) { extract(text, appState::accountIdHexForMention) }
    }
    val parsed = mentions.value
    val canHydrate = accountRef != null && accountRef == appState.activeAccountRef
    LaunchedEffect(parsed, accountRef, canHydrate) {
        if (parsed != null && canHydrate && accountRef == appState.activeAccountRef) {
            val unresolved =
                parsed
                    .filter { mention ->
                        val hex = mention.accountIdHex ?: return@filter false
                        appState.draftMentionDisplayNameOrNull(accountRef, hex) { candidate ->
                            sanitizeDraftMentionDisplayName(mention.npub, candidate) != null
                        } == null
                    }.mapNotNull { it.accountIdHex }
                    .distinct()
            if (unresolved.isNotEmpty()) appState.requestProfiles(unresolved)
        }
    }
    return parsed
}

/**
 * Renders a draft preview while off-main mention parsing is still pending: uses any already-warm
 * contact name immediately and replaces unresolved or key-shaped mention tokens with `@…` so no
 * frame exposes a raw `@npub1` prefix (#5662).
 */
internal fun pendingChatDraftMentionText(
    text: String,
    firstMention: Int,
    cachedDisplayName: (String) -> String?,
): String {
    val ranges = MentionComposer.chipRanges(text)
    if (ranges.isEmpty()) return text.take(firstMention) + PENDING_DRAFT_MENTION_PLACEHOLDER
    return buildString {
        var offset = 0
        for (range in ranges) {
            append(text, offset, range.first)
            val npub = text.substring(range.first + 1, range.last + 1)
            val resolvedName = npub.takeIf(MentionComposer::looksLikeFullNpub)?.let(cachedDisplayName)
            append(chatDraftMentionLabel(npub, resolvedName))
            offset = range.last + 1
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
    textTruncated: Boolean = false,
): String? {
    val sanitized = text?.let { sanitizeTruncatedDraftMentionText(it, textTruncated) }
    val firstMention = sanitized?.let(::firstPickerMentionStart) ?: -1
    if (sanitized == null || firstMention < 0) return sanitized

    val parsed = rememberDecodedPreviewMentions(sanitized, appState, accountRef)
    return remember(appState, accountRef, sanitized, parsed) {
        derivedStateOf {
            parsed?.let { mentions ->
                chatDraftMentionTextForMentions(sanitized, mentions) { mention ->
                    mention.accountIdHex?.let { hex ->
                        appState.draftMentionDisplayNameOrNull(accountRef, hex) { candidate ->
                            sanitizeDraftMentionDisplayName(mention.npub, candidate) != null
                        }
                    }
                }
            } ?: pendingChatDraftMentionText(sanitized, firstMention) { npub ->
                appState.warmDraftMentionDisplayNameOrNull(accountRef, npub) { candidate ->
                    sanitizeDraftMentionDisplayName(npub, candidate) != null
                }
            }
        }
    }.value
}
