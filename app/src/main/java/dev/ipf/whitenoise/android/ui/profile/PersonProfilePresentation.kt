package dev.ipf.whitenoise.android.ui.profile

import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.AccountSelectionName
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ProfileAccountWideGroups
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.accountSelectionName
import dev.ipf.whitenoise.android.state.forwardTargets
import dev.ipf.whitenoise.android.state.mergeForwardTargets
import dev.ipf.whitenoise.android.ui.common.abbreviatesPublicKey
import kotlinx.coroutines.CancellationException

/** Resolves the profile heading's name without counting a shortened key as one. */
internal fun profileSheetName(
    state: WhiteNoiseAppState,
    accountIdHex: String?,
    publishedName: String?,
    npub: String,
): AccountSelectionName {
    val name =
        when {
            publishedName != null -> AccountSelectionName(publishedName)
            accountIdHex != null -> state.profiles.accountSelectionName(accountIdHex, cachedOnly = false)
            else -> AccountSelectionName(null)
        }
    return if (name.text?.let { abbreviatesPublicKey(it, npub) } == true) AccountSelectionName(null) else name
}

/** Preserves the profile heading and its name source when opening group creation. */
internal fun WhiteNoiseAppState.profileGroupRecipient(
    accountIdHex: String,
    title: String,
    npub: String,
    name: AccountSelectionName,
    nickname: String?,
): RecipientSearch.Candidate {
    val cached = profiles.cachedUserProfile(accountIdHex)
    // A cached name can supersede a stale directory name while discovery still supplies the address.
    val discovered =
        pendingProfileMetadata?.let { result ->
            val avatar = profiles.cachedPresentation(accountIdHex)?.avatarUrl
            val local = resolveProfileSheetMetadata(cached, null, avatar)
            val shown = resolveProfileSheetMetadata(cached, result, avatar)
            val addsClaim =
                shown.displayName != local.displayName ||
                    shown.nip05 != local.nip05 ||
                    shown.pictureUrl != local.pictureUrl
            result.takeIf { addsClaim }?.copy(
                // A secondary directory name can be the only reason the picker warns about this person.
                name = result.name.takeIf { local.displayName == null },
                displayName = shown.displayName,
                nip05 = shown.nip05,
                picture = shown.pictureUrl,
            )
        }
    return RecipientSearch.Candidate(
        accountIdHex,
        title,
        npub,
        searchProfile = discovered,
        displayNameIsRealName = nickname != null || name.text != null,
        hasNickname = nickname != null,
        cachedProfileAtSelection = discovered?.let { cached },
        displayNameIsNotificationHint = nickname == null && name.fromNotification,
    )
}

/** Presentation callbacks expire on account/runtime replacement or disposal; accepted native work keeps its owner. */
internal class PersonProfileOwner(
    private val available: () -> Boolean,
) {
    private var alive = true

    /** Checks the current account/runtime and local view lifetime at invocation. */
    fun canAct(): Boolean = alive && canPresent()

    /** Retains the closing decoration while the same account/runtime remains available. */
    fun canPresent(): Boolean = available()

    /** Stops a stale callback before it can enter the next native stage. */
    fun requireCurrent() {
        if (!canAct()) throw CancellationException("Profile presentation owner changed")
    }

    /** Claims permanent navigation synchronously, before a captured callback can admit more work. */
    fun leave(action: () -> Unit) {
        if (!canAct()) return
        dispose()
        action()
    }

    /** Permanently revokes this view without cancelling accepted process-owned native work. */
    fun dispose() {
        alive = false
    }
}

/** Only current, non-DM roster evidence contributes shared groups; unavailable rosters stay explicitly unresolved. */
internal data class PersonSharedGroups(
    val groups: List<ChatListItem>,
    val unresolvedGroupIds: Set<String>,
    val readFailed: Boolean = false,
) {
    /** Whether the list may be missing groups: a roster is still unresolved or the account-wide read failed. */
    val incomplete: Boolean get() = unresolvedGroupIds.isNotEmpty() || readFailed
}

/** Reads current immutable row snapshots without inferring membership from cached titles, counts or group names. */
internal fun personSharedGroups(
    items: List<ChatListItem>,
    activeAccountHex: String?,
    targetHex: String?,
): PersonSharedGroups {
    if (activeAccountHex.isNullOrBlank() || targetHex.isNullOrBlank() || activeAccountHex.equals(targetHex, true)) {
        return PersonSharedGroups(emptyList(), emptySet())
    }
    val candidates =
        items
            .filter {
                !it.isDm() && !it.group.pendingConfirmation && !it.removedFromGroup(activeAccountHex)
            }.distinctBy { it.group.groupIdHex.lowercase() }
    return PersonSharedGroups(
        groups =
            candidates.filter { item ->
                item.memberSnapshot?.let {
                    it.containsAccount(activeAccountHex) && it.containsAccount(targetHex)
                } == true
            },
        unresolvedGroupIds =
            candidates.filter { it.memberSnapshot == null }.mapTo(linkedSetOf()) {
                it.group.groupIdHex
            },
    )
}

/**
 * Public fields and local display name are separate; private notes never enter this share/copy presentation.
 * [titleIsPublicKey] selects the key heading; [publishedNameIsFallback] keeps generated names and keys out of
 * published-name presentation even when a private nickname replaces the heading. [nip05Check] offers the tap
 * that looks up a non-contact's address (#4803); null where no live sheet owns one.
 */
internal data class PersonProfilePresentation(
    val title: String,
    val publishedName: String,
    val seed: String,
    val pictureUrl: String?,
    val bannerUrl: String?,
    val avatarClickable: Boolean,
    val about: String?,
    val publicKey: String,
    val nip05: String?,
    val nip05Verified: Boolean,
    val lightningAddress: String?,
    val hasTarget: Boolean,
    val self: Boolean,
    val titleIsPublicKey: Boolean = false,
    val publishedNameIsFallback: Boolean = false,
    val nip05Check: ProfileNip05Check? = null,
    val avatarImage: androidx.compose.ui.graphics.ImageBitmap? = null,
)

/**
 * Reuses the existing live archived-inclusive projection, never the frozen foreground chat-list snapshot, and
 * adds the chats [accountWide] holds beyond the retained window (#2983).
 */
internal fun WhiteNoiseAppState.personSharedGroupsForProfile(
    targetHex: String?,
    accountWide: ProfileAccountWideGroups = ProfileAccountWideGroups(),
): PersonSharedGroups {
    val items = mergeForwardTargets(forwardTargets(), accountWide.items())
    return personSharedGroups(items, activeAccount?.accountIdHex, targetHex).copy(readFailed = accountWide.readFailed)
}
