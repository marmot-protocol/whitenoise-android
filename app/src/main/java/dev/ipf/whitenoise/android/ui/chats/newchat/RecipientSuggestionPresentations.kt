package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.res.stringResource
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.core.PicturePermission
import dev.ipf.whitenoise.android.core.PrivateContactAvatarLoader
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.core.canonicalNpubFromHex
import dev.ipf.whitenoise.android.state.AccountWideForwardTargets
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.PeoplePictures
import dev.ipf.whitenoise.android.state.ProfilePresentation
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.authoredDisplayNameOrNull
import dev.ipf.whitenoise.android.state.cachedNpub
import dev.ipf.whitenoise.android.state.groupPresentationChatsController
import dev.ipf.whitenoise.android.state.networkDisplayNameFallback
import dev.ipf.whitenoise.android.state.notificationDisplayNameHint
import dev.ipf.whitenoise.android.state.readDefaultPseudonymOffMain
import dev.ipf.whitenoise.android.state.readNpubPresentationOffMain
import dev.ipf.whitenoise.android.state.retainedRecipientPictureEvidence
import dev.ipf.whitenoise.android.ui.common.LocalFollowsNow
import dev.ipf.whitenoise.android.ui.profile.ProfileAccountWideGroupsHolder
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.yield

/** Loaded chat rows and the surviving older rows for the current picker session, read through [accountWide]. */
internal data class RecipientChats(
    val active: List<ChatListItem>,
    val snapshot: AccountWideForwardTargets?,
    val accountWide: ProfileAccountWideGroupsHolder,
)

/** The locally known candidates, the live permission for their pictures and the complete chat list behind them. */
internal data class RecipientSuggestions(
    val candidates: List<RecipientSearch.Candidate>,
    val pictures: PicturePermission,
    val selectedPictures: SelectedRecipientPictures,
    val accountWide: ProfileAccountWideGroupsHolder,
)

/** A picker's current permission and the profile publications retained for its selected recipients. */
internal data class SelectedRecipientPictures(
    val permission: PicturePermission,
    val published: Map<String, ProfilePresentation>,
    val publishedProfiles: Map<String, UserProfileMetadataFfi>,
)

private data class RecipientLocalPresentation(
    val name: String?,
    val avatarUrl: String?,
    val npub: String?,
    val pseudonym: String?,
)

private const val RECIPIENT_PRESENTATION_BATCH = 64

/**
 * Reads each local suggestion once during the same account/runtime visit, independently of eviction in the shared
 * profile cache. Publishing a batch here never invalidates anybody else's profile presentation.
 */
@Composable
internal fun rememberRecipientPresentations(
    appState: WhiteNoiseAppState,
    candidates: List<RecipientSearch.Candidate>,
    published: Map<String, ProfilePresentation>,
): List<RecipientSearch.Candidate> {
    val account = appState.activeAccountRef
    val runtime = appState.runtimeGeneration
    val owns = appState.ownsRecipientPicker(account, runtime)
    val ids = remember(candidates) { candidates.map { it.accountIdHex } }
    val epoch = appState.profiles.revisions.epoch
    val local =
        remember(appState, account, runtime, epoch, owns) { mutableStateMapOf<String, RecipientLocalPresentation>() }
    val batch = remember(local) { mutableMapOf<String, RecipientLocalPresentation>() }
    LaunchedEffect(local, ids, owns) {
        if (!owns) return@LaunchedEffect
        batch.keys.retainAll(ids.toSet())
        for (id in ids) {
            if (id in local) continue
            val presentation = batch[id] ?: appState.readRecipientPresentation(id)
            ensureActive()
            if (!appState.ownsRecipientPicker(account, runtime)) return@LaunchedEffect
            batch[id] = presentation
            if (batch.size == RECIPIENT_PRESENTATION_BATCH) {
                local.putAll(batch)
                batch.clear()
                yield()
            }
        }
        local.putAll(batch)
        batch.clear()
    }
    return remember(
        appState,
        account,
        runtime,
        candidates,
        local.toMap(),
        published,
        appState.profileRevisionForCompose,
        owns,
    ) {
        if (!owns) {
            emptyList()
        } else {
            candidates.map { candidate ->
                val id = candidate.accountIdHex
                appState.presentLocalRecipient(candidate, local[id], published[id])
            }
        }
    }
}

private suspend fun WhiteNoiseAppState.readRecipientPresentation(id: String): RecipientLocalPresentation {
    val seed = profiles.loadAccountSwitchProfileSeed(id)
    return RecipientLocalPresentation(
        name = seed.displayName,
        avatarUrl = seed.avatarUrl,
        npub = profiles.readNpubPresentationOffMain(id),
        pseudonym = if (seed.displayName == null) profiles.readDefaultPseudonymOffMain(id) else null,
    )
}

private fun WhiteNoiseAppState.presentLocalRecipient(
    candidate: RecipientSearch.Candidate,
    local: RecipientLocalPresentation?,
    published: ProfilePresentation?,
): RecipientSearch.Candidate {
    val id = candidate.accountIdHex
    val cached = published ?: profiles.cachedPresentation(id)
    val publishedName = if (cached == null || cached == ProfilePresentation.Empty) local?.name else cached.displayName
    val publishedAvatar = cached.avatarWithLocalFallback(local?.avatarUrl)
    val accountLabel = accounts.firstOrNull { it.accountIdHex == id }?.label
    val nickname = contactNickname(id)
    val hint = profiles.notificationDisplayNameHint(id).takeIf { nickname == null && publishedName == null }
    val name =
        nickname ?: publishedName ?: hint
            ?: networkDisplayNameFallback(accountLabel, id) { "" }.takeIf(String::isNotEmpty)
    val npub = profiles.cachedNpub(id) ?: local?.npub.orEmpty()
    return candidate.copy(
        displayName = name ?: local?.pseudonym ?: npub.shortRecipientKey().orEmpty(),
        displayNameIsRealName = name != null,
        hasNickname = nickname != null,
        npub = npub,
        localChatAvatarUrl = publishedAvatar,
        displayNameIsNotificationHint = hint != null,
    )
}

/** A resolved key can display a generated label without claiming it as the person's name. */
internal fun WhiteNoiseAppState.resolvedRecipient(accountIdHex: String): RecipientSearch.Candidate {
    val nickname = contactNickname(accountIdHex)
    val publishedName = ProfileSanitizer.displayName(profiles.profilePresentation(accountIdHex).displayName)
    val hint =
        if (nickname == null && publishedName == null) {
            notificationDisplayNameHint(profiles.notificationDisplayNameHint(accountIdHex))
        } else {
            null
        }
    val name = nickname ?: publishedName ?: hint ?: authoredDisplayNameOrNull(accountIdHex, nickname)
    return RecipientSearch.Candidate(
        accountIdHex = accountIdHex,
        displayName = name ?: networkDisplayName(accountIdHex),
        npub = npubForDisplay(accountIdHex),
        isLookedUp = true,
        displayNameIsRealName = name != null,
        hasNickname = nickname != null,
        displayNameIsNotificationHint = hint != null,
    )
}

/** A list subtitle can format its already resolved key without warming the shared identity cache. */
internal fun String.shortRecipientKey(): String? {
    if (isBlank()) return null
    return IdentityFormatter.short(this, prefix = 10, suffix = 8)
}

/** Supplies a canonical copy key for a visible row without warming the shared presentation cache. */
@Composable
internal fun contactPickerListedPerson(
    appState: WhiteNoiseAppState,
    candidate: RecipientSearch.Candidate,
    addressQuery: Boolean,
    pictures: PicturePermission,
): NewMessagePerson {
    val npub = remember(candidate.accountIdHex) { canonicalNpubFromHex(candidate.accountIdHex).orEmpty() }
    val subtitle =
        when {
            addressQuery -> stringResource(R.string.user_search_address_result)
            candidate.isFollowing -> stringResource(R.string.user_search_you_follow)
            candidate.searchProfile != null -> stringResource(R.string.user_search_result)
            else -> npub.shortRecipientKey()
        }
    return listedPerson(
        appState,
        candidate.copy(npub = npub),
        subtitle,
        refreshOnMiss = candidate.isLookedUp,
        suggestionPictures = pictures,
    )
}

/** Keeps an eligible local picture while an explicit selection warms the shared presentation. */
internal fun WhiteNoiseAppState.selectedSuggestedAvatar(
    candidate: RecipientSearch.Candidate,
    published: ProfilePresentation? = null,
    localSearchPicture: String? = null,
): String? {
    val latest = published ?: profiles.cachedPresentation(candidate.accountIdHex)
    if (latest?.avatarUrl != null || latest?.avatarExplicitlyAbsent == true) {
        return localSuggestedAvatar(candidate, latest, localSearchPicture)
    }
    return contactAvatarSource(candidate.accountIdHex) ?: localSuggestedAvatar(candidate, latest, localSearchPicture)
}

/** The locally held avatar and private override, without an implicit profile lookup. */
internal fun WhiteNoiseAppState.localSuggestedAvatar(
    candidate: RecipientSearch.Candidate,
    published: ProfilePresentation? = null,
    localSearchPicture: String? = null,
): String? {
    val publicUrl = suggestedPublicAvatar(candidate, localSearchPicture, published)
    val picture = contactDetails.privatePicture(candidate.accountIdHex, activeAccountRef) ?: return publicUrl
    return PrivateContactAvatarLoader.source(picture, publicUrl)
}

/** An authoritative cached removal supersedes the local picture carried by a selected suggestion. */
internal fun WhiteNoiseAppState.suggestedPublicAvatar(
    candidate: RecipientSearch.Candidate,
    localSearchPicture: String? = null,
    published: ProfilePresentation? = null,
): String? {
    val latest = published ?: profiles.cachedPresentation(candidate.accountIdHex)
    return latest.avatarWithLocalFallback(candidate.localChatAvatarUrl ?: localSearchPicture)
}

/** A completed miss can use allowed local metadata. An explicitly absent picture takes precedence. */
private fun ProfilePresentation?.avatarWithLocalFallback(local: String?): String? {
    val fallback = local.takeUnless { this?.avatarExplicitlyAbsent == true }
    return this?.avatarUrl ?: fallback
}

/** Rechecks the account, block list and active-chat evidence when a picker picture can load. */
@Composable
internal fun rememberRecipientPicturePermission(
    appState: WhiteNoiseAppState,
    chats: RecipientChats,
): PicturePermission {
    val account = appState.activeAccountRef
    val runtime = appState.runtimeGeneration
    val controller = appState.groupPresentationChatsController
    val current = rememberUpdatedState(chats)
    val follows = LocalFollowsNow.current
    val active = remember(appState, account, runtime, controller) { mutableStateOf(true) }
    DisposableEffect(active) { onDispose { active.value = false } }
    return remember(active, follows) {
        val people =
            PeoplePictures(
                appState = appState,
                accountRef = account,
                others = { current.value.active },
                isFollowed = follows,
                isBlocked = { appState.runtimeMirrors.blocks.isBlockedOrUnresolved(account, it) },
                knowsFromOtherChat = { chat, person ->
                    controller?.retainedRecipientPictureEvidence(chat.group.groupIdHex, person) == true ||
                        current.value.snapshot?.stillSupportsRecipientPictures(chat, person) == true
                },
                // The visible list can lag the retained window while a chat covers it.
                usePublishedChats = false,
            )
        PicturePermission {
            val ownsAccount = appState.ownsRecipientPicker(account, runtime)
            val ownsChats = appState.groupPresentationChatsController === controller
            active.value && ownsAccount && ownsChats && people.allows(it)
        }
    }
}
