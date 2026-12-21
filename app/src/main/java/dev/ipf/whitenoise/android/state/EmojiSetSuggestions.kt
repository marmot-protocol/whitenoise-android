package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.EmojiSetFfi
import dev.ipf.marmotkit.UserEmojiListFfi

/** Why the suggestions from the account's emoji list are not shown in full. Both offer Retry. */
internal enum class EmojiSetSuggestionNotice { Error, Incomplete }

/**
 * The sets the account's own Nostr emoji list points to, as MDK read them. Transient: the browser reads the list
 * again each time it opens, so nothing here outlives the screen.
 */
internal data class EmojiSetSuggestions(
    /** The referenced sets in list order, before installed ones are taken out. */
    val candidates: List<EmojiSetFfi> = emptyList(),
    val loading: Boolean = false,
    val notice: EmojiSetSuggestionNotice? = null,
    /** The suggested set whose install is running, so its row shows the progress and Cancel. */
    val installing: String? = null,
)

/**
 * Replaces earlier suggestions with one list read. A read some relays did not answer keeps what it found and asks
 * for Retry; references MDK could not resolve are left out without a notice when every relay answered.
 */
internal fun UserEmojiListFfi.toSuggestions(): EmojiSetSuggestions =
    EmojiSetSuggestions(
        candidates = sets.filter { it.emoji.isNotEmpty() }.distinctBy { it.coordinate },
        notice = EmojiSetSuggestionNotice.Incomplete.takeIf { !complete },
    )

/**
 * The suggestions to list: none during a search, and never a set the local projection has installed, whatever the
 * list read said about it. The unfiltered projection lists every installed set, since MDK caps installs at the
 * same 50 its listing returns. Clear the list read's installed snapshot so a removed set opens as uninstalled.
 */
internal fun EmojiSetsState.suggestedSets(): List<EmojiSetFfi> {
    if (searched) return emptyList()
    val installed = sets.filter { it.installed != null }.mapTo(HashSet()) { it.coordinate }
    return suggestions.candidates.filter { it.coordinate !in installed }.map { it.copy(installed = null) }
}

/** Swaps the suggestion at [coordinate] for [current], or drops it when MDK no longer has a non-empty set. */
internal fun EmojiSetSuggestions.replacing(
    coordinate: String,
    current: EmojiSetFfi?,
): EmojiSetSuggestions {
    val replacement = current?.takeIf { it.emoji.isNotEmpty() }
    return copy(candidates = candidates.mapNotNull { if (it.coordinate == coordinate) replacement else it })
}

/**
 * Shows the local projection at once, then syncs once per account and runtime like the sticker browser, keeping the
 * rows usable meanwhile (#3882); Refresh forces another sync. Only then does it read the account's emoji list,
 * because discovery prunes stored sets outside its window and the list read keeps the ones the list points to.
 */
internal suspend fun EmojiSetsController.openBrowser(
    library: EmojiSetLibrary,
    account: String,
    generation: Int,
) {
    load()
    if (!library.hasDiscovered(account, generation) && discoverInBackground()) {
        library.markDiscovered(account, generation)
    }
    loadSuggestions(deferIfBusy = true)
}
