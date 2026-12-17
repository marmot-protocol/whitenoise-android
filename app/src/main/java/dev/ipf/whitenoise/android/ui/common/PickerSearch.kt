package dev.ipf.whitenoise.android.ui.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.whitenoise.android.core.GROUP_ID_SEARCH_MIN_LENGTH
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import dev.ipf.whitenoise.android.core.canonicalNpubHex
import dev.ipf.whitenoise.android.core.localeInvariantFold
import dev.ipf.whitenoise.android.core.looksLikeGroupIdNeedle
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.cachedNpub
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Names match from the first character. Short words such as "cafe" must not match unrelated keys. */
internal class PickerQuery(
    query: String,
) {
    private val needle = localeInvariantFold(query.trim())
    val empty = needle.isEmpty()
    private val npub = needle.length >= GROUP_ID_SEARCH_MIN_LENGTH && needle.startsWith("npub1")
    private val hex = if (npub) canonicalNpubHex(needle) else null
    val needsEncodedKeys = npub && hex == null
    private val identity = npub || looksLikeGroupIdNeedle(needle)

    fun matchesName(value: String): Boolean = value.contains(needle, ignoreCase = true)

    fun matchesKey(value: String): Boolean = identity && value.contains(needle, ignoreCase = true)

    fun matchesAccount(value: String): Boolean = matchesKey(value) || (hex != null && value.equals(hex, ignoreCase = true))

    fun matchesFolded(
        names: List<String>,
        keys: List<String>,
    ): Boolean = names.any { it.contains(needle) } || (identity && keys.any { it.contains(needle) })
}

/** Only cached presentation data is read here. Private names belong to the destination account. */
internal fun WhiteNoiseAppState.pickerNames(
    ownerAccountRef: String?,
    accountIdHex: String,
): List<String> {
    val profile = userProfileCached(accountIdHex)
    return listOfNotNull(
        contactDisplayNameCachedOrNull(ownerAccountRef, accountIdHex),
        profile?.displayName,
        profile?.name,
        profile?.nip05,
    ).mapNotNull(ProfileSanitizer::displayName).distinct()
}

/** Match aliases only within the caller's eligible rows. A result never adds a new destination. */
@Composable
internal fun rememberChatAliasMatches(
    appState: WhiteNoiseAppState,
    targets: List<ChatListItem>,
    owner: String?,
    ownerHex: String?,
    query: PickerQuery,
): Set<String> {
    if (query.empty || targets.isEmpty()) return emptySet()
    val peers =
        remember(targets, ownerHex) {
            targets.associate { it.group.groupIdHex to pickerPeerIds(it, ownerHex) }
        }
    val ids = remember(peers) { peers.values.flatten().distinct() }
    val names =
        remember(appState, owner, ids, appState.profileRevisionForCompose) {
            ids.associateWith { appState.pickerNames(owner, it) }
        }
    val keys = appState.rememberPickerKeys(owner, ids, query.needsEncodedKeys)
    return remember(peers, names, query, keys) {
        peers
            .filter { (group, accounts) ->
                query.matchesKey(group) ||
                    accounts.any { hex ->
                        val npub = if (query.needsEncodedKeys) keys[hex] ?: appState.profiles.cachedNpub(hex) else null
                        query.matchesAccount(hex) ||
                            names[hex].orEmpty().any(query::matchesName) ||
                            npub?.let(query::matchesKey) == true
                    }
            }.keys
    }
}

/** Partial keys and failed decodes need canonical encodings, including for named members off screen. */
@Composable
internal fun WhiteNoiseAppState.rememberPickerKeys(
    owner: String?,
    eligible: List<String>,
    needed: Boolean,
): Map<String, String> {
    val keys =
        remember(this, owner, runtimeGeneration, eligible) { mutableStateOf<Map<String, String>?>(null) }
    LaunchedEffect(keys, needed) {
        if (needed && keys.value == null) {
            keys.value =
                withContext(Dispatchers.Default) {
                    buildMap {
                        for (hex in eligible) {
                            profiles.readNpubPresentation(hex)?.let { put(hex, it) }
                        }
                    }
                }
        }
    }
    return keys.value.orEmpty()
}

/** The other people a direct target names, excluding the sending account, so their profiles can load. */
internal fun pickerPeerIds(
    item: ChatListItem,
    selectedAccountIdHex: String?,
): List<String> =
    buildList {
        item.presentationOtherMemberAccount?.let(::add)
        val directTarget =
            item.presentationOtherMemberAccount != null ||
                item.projection?.conversationKind == ChatConversationKindFfi.DIRECT
        if (directTarget) {
            item.memberSnapshot
                ?.members
                .orEmpty()
                .forEach { add(it.memberIdHex) }
            item.group.welcomerAccountIdHex?.let(::add)
            item.latest?.sender?.let(::add)
        }
    }.filter { it.isNotBlank() && !it.equals(selectedAccountIdHex, ignoreCase = true) }.distinct()

@Composable
internal fun rememberEntityPickerRows(
    items: List<WhiteNoisePickerItem>,
    query: String,
    onlyIds: Set<String>?,
    appState: WhiteNoiseAppState?,
): List<WhiteNoisePickerItem> {
    val search = remember(query) { PickerQuery(query) }
    val matches =
        if (appState == null || search.empty) {
            emptySet()
        } else {
            val chats = remember(items) { items.mapNotNull { it.chat } }
            val ownerHex = appState.activeAccount?.accountIdHex
            rememberChatAliasMatches(appState, chats, appState.activeAccountRef, ownerHex, search)
        }
    return remember(items, search, onlyIds, matches) { entityPickerRows(items, search, onlyIds, matches) }
}

/** An avatar seed can be a folder ID. Only a person has a searchable public key. */
internal fun entityPickerRows(
    items: List<WhiteNoisePickerItem>,
    search: PickerQuery,
    onlyIds: Set<String>? = null,
    matchingChats: Set<String> = emptySet(),
): List<WhiteNoisePickerItem> =
    items.filter { row ->
        (onlyIds == null || row.id in onlyIds) &&
            (
                search.matchesName(row.title) ||
                    row.chat
                        ?.group
                        ?.groupIdHex
                        ?.let(matchingChats::contains) == true ||
                    row.officialAccount?.let(search::matchesAccount) == true ||
                    row.searchNpub?.let(search::matchesKey) == true
            )
    }
