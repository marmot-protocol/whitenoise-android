package dev.ipf.whitenoise.android.state

import androidx.compose.ui.graphics.asAndroidBitmap
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.media.DisplayAvatarGeneration
import dev.ipf.whitenoise.android.media.DisplayAvatarKey
import dev.ipf.whitenoise.android.media.DisplayAvatarPixels
import dev.ipf.whitenoise.android.ui.common.PreparedGroupAvatarPixels
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

private const val ENTERING_AVATARS_BUDGET_MS = 20L

// Leave room in the shared bitmap cache for pictures near the viewport.
private const val IDLE_AVATAR_ROW_LIMIT = 8
private const val IDLE_AVATAR_YIELD_MS = 20L

/** Pages and folder windows can admit disk hits before publishing the new rows. */
internal suspend fun WhiteNoiseAppState.prepareEnteringDisplayAvatars(
    accountRef: String,
    rows: List<PresentedChatRowFfi>,
    alreadyShown: Set<String>,
) {
    val keys =
        rows
            .asSequence()
            .filterNot { it.row.groupIdHex.lowercase(Locale.ROOT) in alreadyShown }
            .mapNotNull { row ->
                val item = chatListItemFromProjection(row.row, row.presentation, row.avatarAsset)
                item.selectedAvatarAsset?.let { item.displayAvatarKey(accountRef, it) }
            }.distinct()
            .take(FIRST_FRAME_DURABLE_AVATAR_ROWS)
            .toList()
    prepareDisplayAvatarWindow(accountRef, keys)
}

/** A folder chip can expose rows that the controller already holds. */
internal suspend fun WhiteNoiseAppState.prepareFolderDisplayAvatars(
    accountRef: String,
    rows: List<ChatListItem>,
) {
    val keys =
        rows.take(FIRST_FRAME_DURABLE_AVATAR_ROWS).mapNotNull { item ->
            item.selectedAvatarAsset?.let { item.displayAvatarKey(accountRef, it) }
        }
    prepareDisplayAvatarWindow(accountRef, keys)
}

private suspend fun WhiteNoiseAppState.prepareDisplayAvatarWindow(
    accountRef: String,
    keys: List<DisplayAvatarKey>,
) {
    withTimeoutOrNull(ENTERING_AVATARS_BUDGET_MS) {
        restoreStartupDisplayAvatars(keys, displayAvatars.generation(accountRef), readPack = false)
    }
}

/**
 * Backfill disk entries after the list settles, with one abandonable local decode at a time. [attempted] records
 * the generation each key was tried under, so a write dropped by a later generation is tried again.
 */
internal suspend fun WhiteNoiseAppState.backfillChatListDisplayAvatars(
    generation: DisplayAvatarGeneration,
    rows: List<ChatListItem>,
    attempted: MutableMap<DisplayAvatarKey, DisplayAvatarGeneration>,
    retained: PreparedGroupAvatarPixels?,
    ownsWindow: () -> Boolean,
) {
    val accountRef = generation.accountRef
    val candidates =
        rows
            .asSequence()
            .mapNotNull { item -> item.selectedAvatarAsset?.let { item.displayAvatarKey(accountRef, it) } }
            .take(IDLE_AVATAR_ROW_LIMIT)
            .toSet()
    attempted.keys.retainAll(candidates)
    for (key in candidates.filter { attempted[it] != generation }) {
        val present = withContext(Dispatchers.IO) { displayAvatars.hasEntry(key) }
        if (!ownsWindow() || generation != displayAvatars.generation(accountRef)) return
        val attemptedFill = !present && fillMissingDisplayAvatar(key, generation, retained)
        if (present || attemptedFill) attempted[key] = generation
        if (attemptedFill) delay(IDLE_AVATAR_YIELD_MS)
    }
}

private suspend fun WhiteNoiseAppState.fillMissingDisplayAvatar(
    key: DisplayAvatarKey,
    generation: DisplayAvatarGeneration,
    retained: PreparedGroupAvatarPixels?,
): Boolean {
    // The authoritative row can change before Compose receives the new list.
    val item = currentGroupAvatarItem(key.accountRef, key.groupIdHex)
    val selected = item?.selectedAvatarAsset
    if (item == null || selected == null || item.displayAvatarKey(key.accountRef, selected) != key) return false
    val prepared = retained?.displayPixelsFor(selected, key)
    if (prepared != null || AvatarImageLoader.cachedImage(key.storedKey()) != null) {
        persistDisplayAvatar(key, generation, prepared = prepared)
    } else {
        durableAvatar(
            selected,
            key.accountRef,
            acquireMissing = false,
            domain = chatListAvatarDomain(item, key.accountRef),
            abandonable = true,
            displayKey = key,
        )
    }
    return true
}

private fun PreparedGroupAvatarPixels.displayPixelsFor(
    asset: AvatarAssetFfi,
    key: DisplayAvatarKey,
): DisplayAvatarPixels? {
    val image = imageFor(asset, key.storedKey()) ?: return null
    return DisplayAvatarPixels(image.asAndroidBitmap(), animationClassificationFor(asset))
}

/**
 * Restores this account's source avatar identity before MDK's selected display URL/hash rewrite.
 * Header hydration may lag the opening transition; preserving source identity lets its existing strict
 * avatar checks reuse the row's selected pixels. Other tapped fields, including optimistic archive state,
 * remain intact. Routes outside the current projection keep their seed.
 */
internal fun WhiteNoiseAppState.conversationSourceGroup(
    item: ChatListItem,
    accountRef: String?,
): AppGroupRecordFfi {
    val source = currentGroupAvatarItem(accountRef, item.group.groupIdHex)?.group ?: return item.group
    return item.group.copy(
        avatarUrl = source.avatarUrl,
        avatarDim = source.avatarDim,
        avatarThumbhash = source.avatarThumbhash,
        imageHashHex = source.imageHashHex,
    )
}

/** Reads the live source projection without ever crossing an account owner. */
internal fun WhiteNoiseAppState.currentGroupAvatarItem(
    accountRef: String?,
    groupIdHex: String,
): ChatListItem? {
    forwardTargetsRevision // Compose observes updates folded while the list is hidden.
    return groupPresentationChatsController
        ?.takeIf { accountRef != null && it.boundAccountRef == accountRef }
        ?.currentGroupAvatarItem(groupIdHex)
}

/** Keeps retry admission at the existing controller boundary. */
internal fun WhiteNoiseAppState.requestProfileGroupMembers(
    groupIds: Iterable<String>,
    retry: Boolean = false,
) {
    if (retry) {
        groupPresentationChatsController?.retryMemberSnapshots(groupIds)
    } else {
        groupPresentationChatsController?.requestMemberSnapshots(groupIds)
    }
}
