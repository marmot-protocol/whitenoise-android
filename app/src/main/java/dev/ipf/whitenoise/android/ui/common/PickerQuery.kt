package dev.ipf.whitenoise.android.ui.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.core.GROUP_ID_SEARCH_MIN_LENGTH
import dev.ipf.whitenoise.android.core.NPUB_PREFIX
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import dev.ipf.whitenoise.android.core.canonicalNpubHex
import dev.ipf.whitenoise.android.core.isNpubBodyChar
import dev.ipf.whitenoise.android.core.localeInvariantFold
import dev.ipf.whitenoise.android.core.looksLikeGroupIdNeedle
import dev.ipf.whitenoise.android.core.matchesFullNpubShape
import dev.ipf.whitenoise.android.core.nameSearchNeedle
import dev.ipf.whitenoise.android.core.withoutAccents
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.cachedNpub
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Names match from the first character. Short words such as "cafe" must not match unrelated keys. */
internal class PickerQuery(
    query: String,
) {
    // Full lowercasing can expand a single letter such as İ. Compare raw names with the original text.
    private val trimmed = query.trim()
    private val needle = localeInvariantFold(trimmed)
    private val nameNeedle = nameSearchNeedle(trimmed)
    val empty = needle.isEmpty()
    private val npub = needle.length >= GROUP_ID_SEARCH_MIN_LENGTH && needle.startsWith(NPUB_PREFIX)
    private val hex = if (npub) canonicalNpubHex(needle) else null
    private val identity = npub || looksLikeGroupIdNeedle(needle)

    val needsEncodedKeys = identity && hex == null

    /** A blank query keeps every displayed row. Case and accents do not matter. */
    fun matchesName(value: String): Boolean = matchesPlainName(withoutAccents(value))

    /** [matchesName] for a [plainName] that already went through [withoutAccents]. */
    fun matchesPlainName(plainName: String): Boolean = plainName.contains(nameNeedle, ignoreCase = true)

    /** A key used as a fallback title still needs an identity query. */
    fun matchesPersonTitle(
        title: String,
        account: String?,
    ): Boolean {
        val matches = matchesName(title)
        if (!matches || empty || identity) return matches
        val label = title.substringBefore(" · ")
        val shortHex = label.endsWith("…") && account?.startsWith(label.dropLast(1), ignoreCase = true) == true
        return !shortHex && !label.equals(account, ignoreCase = true) && !isPickerNpubLabel(label)
    }

    /** Group names remain ordinary text even when they resemble a key. */
    fun matchesChatTitle(
        item: ChatListItem,
        title: String,
    ): Boolean = if (item.isDm()) matchesPersonTitle(title, item.presentationOtherMemberAccount) else matchesName(title)

    /** Match identifiers only after the minimum length, even when the value is a group ID. */
    fun matchesKey(value: String): Boolean = identity && value.contains(needle, ignoreCase = true)

    /** Decode a pasted npub once so a contact with no cached key label still matches. */
    fun matchesAccount(value: String): Boolean = matchesKey(value) || hex.equals(value, ignoreCase = true)
}

/** A person can choose a name starting with npub1. Only full keys and shortened key labels are fallbacks. */
private fun isPickerNpubLabel(label: String): Boolean {
    if (!label.startsWith(NPUB_PREFIX, ignoreCase = true)) return false
    val prefix = label.substringBefore("...")
    val suffix = label.substringAfter("...", "")
    val abbreviated =
        prefix.length > NPUB_PREFIX.length &&
            suffix.isNotEmpty() &&
            (prefix.drop(NPUB_PREFIX.length) + suffix).all { isNpubBodyChar(it.lowercaseChar()) }
    return abbreviated || matchesFullNpubShape(label)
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
    val matching = rememberMatchingAccounts(appState, owner, ids, query)
    return remember(peers, query, matching) {
        peers.filter { (group, accounts) -> query.matchesKey(group) || accounts.any(matching::contains) }.keys
    }
}

/** People and direct chats use the same account-scoped aliases, including saved keys outside the chat list. */
@Composable
private fun rememberMatchingAccounts(
    appState: WhiteNoiseAppState,
    owner: String?,
    ids: List<String>,
    query: PickerQuery,
): Set<String> {
    if (query.empty || ids.isEmpty()) return emptySet()
    val names =
        remember(appState, owner, ids, appState.profileRevisionForCompose) {
            ids.associateWith { appState.pickerNames(owner, it).map(::withoutAccents) }
        }
    val keys = appState.rememberPickerKeys(owner, ids, query.needsEncodedKeys)
    return remember(names, query, keys) {
        ids.filterTo(hashSetOf()) { hex ->
            val npub = if (query.needsEncodedKeys) keys[hex] ?: appState.profiles.cachedNpub(hex) else null
            query.matchesAccount(hex) ||
                names[hex].orEmpty().any(query::matchesPlainName) ||
                npub?.let(query::matchesKey) == true
        }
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

/** Search the other end of a DM, never the sending account or a group roster. */
internal fun pickerPeerIds(
    item: ChatListItem,
    selectedAccountIdHex: String?,
): List<String> {
    if (!item.isDm()) return emptyList()
    val owner = selectedAccountIdHex ?: item.ownerAccountIdHex
    return buildList {
        item.presentationOtherMemberAccount?.let(::add)
        item.memberSnapshot?.members?.forEach { add(it.memberIdHex) }
        item.group.welcomerAccountIdHex?.let(::add)
        item.latest?.sender?.let(::add)
    }.filter { it.isNotBlank() && !it.equals(owner, ignoreCase = true) }.distinct()
}

/** Keep a sheet’s Selected filter independent of alias and key matches. */
@Composable
internal fun rememberEntityPickerRows(
    items: List<WhiteNoisePickerItem>,
    query: String,
    onlyIds: Set<String>?,
    appState: WhiteNoiseAppState?,
): List<WhiteNoisePickerItem> {
    val search = remember(query) { PickerQuery(query) }
    if (appState == null || search.empty) {
        return remember(items, search, onlyIds) { entityPickerRows(items, search, onlyIds) }
    }
    val chats = remember(items) { items.mapNotNull { it.chat } }
    val ids = remember(items) { items.mapNotNull { it.officialAccount } }
    val owner = appState.activeAccountRef
    val matches = rememberChatAliasMatches(appState, chats, owner, appState.activeAccount?.accountIdHex, search)
    val people = rememberMatchingAccounts(appState, owner, ids, search)
    return remember(items, search, onlyIds, matches, people) {
        entityPickerRows(items, search, onlyIds, matches, people)
    }
}

/** An avatar seed can be a folder ID. Only a person has a searchable public key. */
internal fun entityPickerRows(
    items: List<WhiteNoisePickerItem>,
    search: PickerQuery,
    onlyIds: Set<String>? = null,
    matchingChats: Set<String> = emptySet(),
    matchingPeople: Set<String> = emptySet(),
): List<WhiteNoisePickerItem> =
    items.filter { row ->
        if (onlyIds != null && row.id !in onlyIds) return@filter false
        when {
            row.chat != null ->
                search.matchesChatTitle(row.chat, row.title) || row.chat.group.groupIdHex in matchingChats
            row.officialAccount != null ->
                row.officialAccount in matchingPeople ||
                    search.matchesPersonTitle(row.title, row.officialAccount) ||
                    search.matchesAccount(row.officialAccount) ||
                    row.searchNpub?.let(search::matchesKey) == true
            else -> search.matchesName(row.title)
        }
    }
