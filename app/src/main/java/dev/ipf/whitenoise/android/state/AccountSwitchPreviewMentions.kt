package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.whitenoise.android.ui.markdownDocumentToPreviewText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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

/**
 * Distinct mention references the row flattener reaches in [rows]' previews, in row order. Each preview runs
 * through the row's own flattener with empty names, the shortest a resolved mention can render, so text past
 * a block's character budget spends none of the preload cap. The flattener gives each block the full budget
 * before trimming the joined text, so a later block can still count mentions the row trims.
 */
internal fun previewMentionReferences(rows: Iterable<ChatListRowFfi>): List<String> {
    val references = LinkedHashSet<String>()
    for (row in rows) {
        if (references.size >= MAX_PREVIEW_MENTIONS) break
        chatRowPreviewTokens(row)?.let { tokens ->
            markdownDocumentToPreviewText(tokens) { reference ->
                reference.trim().takeIf(::isProfileBech32)?.let(references::add)
                ""
            }
        }
    }
    return references.take(MAX_PREVIEW_MENTIONS)
}

/** Only npub and nprofile references name a profile; other Nostr mentions keep their short form. */
private fun isProfileBech32(reference: String): Boolean =
    reference.startsWith("npub1", ignoreCase = true) || reference.startsWith("nprofile1", ignoreCase = true)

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

/**
 * Re-reads the stored names of the mentions a switch just published once, off the main thread, and applies
 * any that changed while [accountRef] and the profile-cache lifetime are still current. A snapshot can carry
 * a name captured before a later profile refresh, and a cached name never triggers its own re-read.
 */
internal fun WhiteNoiseAppState.refreshSwitchPreviewMentionNames(
    accountRef: String,
    accountIds: Collection<String>,
) {
    val ids = accountIds.distinct()
    if (ids.isEmpty()) return
    val lifetime = profileCacheLifetime.capture()
    mutationsScope.launch(Dispatchers.Default) {
        val seeds = runCatchingCancellable { loadSwitchProfileSeeds(ids) }.getOrNull() ?: return@launch
        withContext(Dispatchers.Main.immediate) {
            if (activeAccountRef == accountRef && profileCacheLifetime.isCurrent(lifetime)) {
                seeds.filter { it.displayName != null }.forEach(::applyAccountSwitchProfileSeed)
            }
        }
    }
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
