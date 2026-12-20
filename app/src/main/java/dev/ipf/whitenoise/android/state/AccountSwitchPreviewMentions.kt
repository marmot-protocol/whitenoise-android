package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.whitenoise.android.ui.markdownDocumentProfileReferenceBech32s
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.util.Locale

/** Bounds how many preview mentions one switch snapshot resolves for its first chat-list frame. */
private const val MAX_PREVIEW_MENTIONS = 32

/**
 * The target account's chat-preview mentions, resolved before publish so the first chat-list frame
 * after the switch cache clear shows `@name` instead of the raw npub. Holds only references from the
 * target's own rows and public profile names.
 */
internal class SwitchPreviewMentions(
    val accountIds: Map<String, String>,
    val profiles: List<AccountSwitchProfileSeed>,
) {
    companion object {
        val Empty = SwitchPreviewMentions(emptyMap(), emptyList())
    }
}

/** Distinct npub/nprofile references shown in [rows]' message previews, in row order. */
internal fun previewMentionReferences(rows: Iterable<ChatListRowFfi>): List<String> =
    rows
        .asSequence()
        .mapNotNull { chatRowPreviewTokens(it) }
        .flatMap { markdownDocumentProfileReferenceBech32s(it) }
        .map(String::trim)
        .filter(String::isNotEmpty)
        .distinct()
        .take(MAX_PREVIEW_MENTIONS)
        .toList()

/** Copies preview mentions the departing account already resolved, from memory only (Main, no FFI). */
internal fun WhiteNoiseAppState.cachedSwitchPreviewMentions(rows: List<ChatListRowFfi>): SwitchPreviewMentions {
    val accountIds =
        previewMentionReferences(rows)
            .mapNotNull { reference -> profiles.nostrEntityAccountIds.peekNonNull(reference)?.let { reference to it } }
            .toMap()
    val seeds =
        accountIds.values.distinct().mapNotNull { id ->
            profiles.cachedDisplayName(id)?.let { name ->
                AccountSwitchProfileSeed(id, profiles.cachedUserProfile(id), name, profiles.cachedAvatarUrl(id))
            }
        }
    return SwitchPreviewMentions(accountIds, seeds)
}

/** Resolves [rows]' preview mentions and their stored public names off the main thread; a failed read adds none. */
internal suspend fun WhiteNoiseAppState.loadSwitchPreviewMentions(rows: List<ChatListRowFfi>): SwitchPreviewMentions {
    val references = previewMentionReferences(rows)
    if (references.isEmpty()) return SwitchPreviewMentions.Empty
    val accountIds =
        coroutineScope {
            references
                .map { reference ->
                    async {
                        (profiles.nostrEntityAccountIds.peekNonNull(reference) ?: profiles.accountIdHex(reference))
                            ?.let { reference to it }
                    }
                }.awaitAll()
        }.filterNotNull().toMap()
    if (accountIds.isEmpty()) return SwitchPreviewMentions.Empty
    val seeds =
        runCatchingCancellable { loadSwitchProfileSeeds(accountIds.values.distinct()) }
            .getOrDefault(emptyList())
            .filter { it.displayName != null }
    return SwitchPreviewMentions(accountIds, seeds)
}

/** Adds [mentions]' profile seeds after [seeds], keeping the first seed for each account id. */
internal fun mergePreviewMentionSeeds(
    seeds: List<AccountSwitchProfileSeed>,
    mentions: SwitchPreviewMentions,
): List<AccountSwitchProfileSeed> =
    if (mentions.profiles.isEmpty()) {
        seeds
    } else {
        (seeds + mentions.profiles).distinctBy { it.accountIdHex.lowercase(Locale.ROOT) }
    }
