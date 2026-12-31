package dev.ipf.whitenoise.android.ui.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.whitenoise.android.core.AvatarByteFetchResult
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.GROUP_AVATAR_MAX_PAYLOAD_BYTES
import dev.ipf.whitenoise.android.core.GroupAvatarImageLoader
import dev.ipf.whitenoise.android.core.PicturePermission
import dev.ipf.whitenoise.android.core.PrivateContactAvatarLoader
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import dev.ipf.whitenoise.android.core.encryptedGroupAvatarCacheKey
import dev.ipf.whitenoise.android.core.forOwner
import dev.ipf.whitenoise.android.core.loadWhenAllowed
import dev.ipf.whitenoise.android.core.withholdsPictures
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.state.ChatListAvatarSeed
import dev.ipf.whitenoise.android.state.ChatListAvatarSource
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.adoptableSelectedAvatarAsset
import dev.ipf.whitenoise.android.state.cacheKey
import dev.ipf.whitenoise.android.state.currentGroupAvatarItem
import dev.ipf.whitenoise.android.state.downloadGroupPicture
import dev.ipf.whitenoise.android.state.headerRemoteAvatarFetchBlocked
import dev.ipf.whitenoise.android.state.isPeerSourced
import dev.ipf.whitenoise.android.state.privateContactAvatarSource
import dev.ipf.whitenoise.android.state.retainedAvatarBytesReader
import dev.ipf.whitenoise.android.ui.chats.OpenedConversationPeerInput
import dev.ipf.whitenoise.android.ui.chats.withOpenedConversationPeerPicture

/**
 * All group surfaces consume the selected MDK asset; legacy acquisition is only a compatibility path.
 * [durableAvatarIsPersonPicture] marks a selected asset that is a member's profile picture, which alone
 * may animate under the shared profile-avatar policy. Each download that had to wait asks this chat's own permission
 * again, whichever surface draws it (#6279).
 */
@Composable
// Ordered private, durable and legacy presentation fallbacks.
@Suppress("LongParameterList", "ReturnCount", "CyclomaticComplexMethod")
internal fun rememberGroupAvatarPresentation(
    appState: WhiteNoiseAppState,
    group: AppGroupRecordFfi,
    durableAvatar: AvatarAssetFfi?,
    accountRef: String? = appState.activeAccountRef,
    fallbackPictureUrl: String? = null,
    firstFrameAvatar: ChatListAvatarSeed? = null,
    durableAvatarIsPersonPicture: Boolean = false,
    compatibility: RetainedGroupCompatibilityPixels? = null,
    allowRemoteFetch: Boolean = !group.withholdsPictures,
    profileOwner: String? = null,
    rowCopyEdgePx: Int? = null,
): GroupAvatarPresentation {
    val effectiveAllowRemoteFetch = allowRemoteFetch && !group.withholdsPictures
    val pictures = rememberChatPictures(appState, accountRef, group.groupIdHex)
    val ownedFallback =
        allowedGroupAvatarFallback(appState, group, accountRef, fallbackPictureUrl, effectiveAllowRemoteFetch)
    val groupOwnsPicture =
        dev.ipf.whitenoise.android.core.GroupProjector
            .ownsGroupPicture(group, durableAvatar, durableAvatarIsPersonPicture)
    val privateSource =
        ownedFallback
            ?.takeUnless { groupOwnsPicture }
            ?.takeIf(dev.ipf.whitenoise.android.core.PrivateContactAvatarLoader::isPrivate)
    val (privateImage, privateStoredMissing) =
        rememberPrivateGroupAvatar(appState, privateSource, accountRef, profileOwner, pictures)
    if (privateSource != null && privateImage != null) {
        return GroupAvatarPresentation(privateImage, privateSource, permission = pictures)
    }
    // Until the stored override is read, the row shows its monogram: the public picture it replaces never flashes.
    if (privateSource != null && !privateStoredMissing) {
        return GroupAvatarPresentation(null, privateSource, permission = pictures)
    }
    // When remote fetches are off, a missing/corrupt local override renders the monogram without remote fallback.
    if (privateSource != null && !effectiveAllowRemoteFetch) return GroupAvatarPresentation(null, null)
    // A missing/corrupt local image may still use this account's native public-avatar selection.
    val allowLocalDurable = !group.withholdsPictures
    val ownedSeed =
        firstFrameAvatar?.takeIf { allowLocalDurable && it.matchesAvatarPresentationOwner(accountRef) }
    if (durableAvatar != null && allowLocalDurable) {
        return rememberSelectedDurableGroupAvatar(
            appState,
            group,
            durableAvatar,
            accountRef,
            ownedSeed,
            durableAvatarIsPersonPicture,
            durableGroupPictureDomain(group, groupOwnsPicture, accountRef),
            permission = pictures,
            acquireMissing = effectiveAllowRemoteFetch,
            rowCopyEdgePx = rowCopyEdgePx,
        )
    }
    return rememberCompatibilityGroupAvatar(
        appState,
        group,
        accountRef,
        ownedFallback,
        ownedSeed,
        groupOwnsPicture,
        compatibility,
        effectiveAllowRemoteFetch,
        profileOwner,
        pictures,
    )
}

/** Resolves and retains the displayed compatibility picture using the group's current source order. */
@Composable
private fun rememberCompatibilityGroupAvatar(
    appState: WhiteNoiseAppState,
    group: AppGroupRecordFfi,
    accountRef: String?,
    ownedFallback: String?,
    ownedSeed: ChatListAvatarSeed?,
    groupOwnsPicture: Boolean,
    compatibility: RetainedGroupCompatibilityPixels?,
    allowRemoteFetch: Boolean,
    profileOwner: String?,
    pictures: PicturePermission,
): GroupAvatarPresentation {
    val legacyUrl = ProfileSanitizer.protocolImageUrl(group.avatarUrl).takeIf { allowRemoteFetch }
    val encryptedKey = encryptedGroupAvatarCacheKey(accountRef, group).takeIf { allowRemoteFetch }
    val encryptedImage =
        rememberEncryptedGroupAvatar(
            appState,
            group,
            accountRef,
            encryptedKey?.let { compatibility?.imageFor(group.groupIdHex, ChatListAvatarSource.ENCRYPTED_GROUP, it) },
            allowRemoteFetch = allowRemoteFetch,
        )
    val remoteImage =
        rememberLegacyRemoteGroupAvatar(
            appState,
            accountRef,
            legacyUrl,
            legacyUrl?.let { compatibility?.imageFor(group.groupIdHex, ChatListAvatarSource.LEGACY_URL, it) },
            pictures,
        )
    val seededImage = ownedSeed?.legacyImageFor(legacyUrl, encryptedKey, encryptedImage, ownedFallback)
    val image = seededImage ?: remoteImage ?: encryptedImage
    if (compatibility != null && image != null) {
        val (source, key) =
            when {
                seededImage != null && ownedSeed != null -> ownedSeed.source to ownedSeed.key
                remoteImage != null -> ChatListAvatarSource.LEGACY_URL to legacyUrl
                else -> ChatListAvatarSource.ENCRYPTED_GROUP to encryptedKey
            }
        SideEffect { compatibility.record(group.groupIdHex, source, key, image) }
    }
    val originalReader =
        rememberLegacyGroupAvatarBytes(appState, group, accountRef, legacyUrl, encryptedKey, pictures)
    val profileUrl = fallbackProfileUrl(ownedFallback, legacyUrl, encryptedImage)
    return GroupAvatarPresentation(
        image = image,
        pictureUrl = legacyUrl ?: profileUrl,
        pictureDomain = legacyGroupPictureDomain(legacyUrl, accountRef),
        legacyPublicUrl = legacyUrl != null,
        profileOwner = profileOwner.takeIf { profileUrl != null },
        readOriginalBytes = originalReader,
        permission = pictures,
        groupAnimation =
            originalReader?.takeIf { groupOwnsPicture }?.let {
                GroupAvatarAnimation(
                    "${appState.runtimeGeneration}|${AvatarImageLoader.currentCacheLifetime()}|" +
                        "$accountRef|${group.groupIdHex}|${legacyUrl ?: encryptedKey}",
                    appState.legacyGroupAnimationReader(accountRef, legacyUrl) {
                        GroupAvatarImageLoader.peekAnimatedSource(encryptedKey)
                    },
                )
            },
    )
}

/**
 * Keeps legacy public acquisition scoped to the same runtime and account as its presentation. The URL's host
 * chooses the bytes, not a member, so the image decodes single-use rather than in the conversation's worker.
 */
@Composable
private fun rememberLegacyRemoteGroupAvatar(
    appState: WhiteNoiseAppState,
    accountRef: String?,
    legacyUrl: String?,
    retained: ImageBitmap?,
    pictures: PicturePermission,
): ImageBitmap? =
    AvatarImageLoader.currentCacheLifetime().let { lifetime ->
        key(appState, appState.runtimeGeneration, accountRef, legacyUrl, lifetime, pictures) {
            val image by rememberRecoverableAvatar(
                initialImage = AvatarImageLoader.peek(legacyUrl) ?: retained,
                enabled = legacyUrl != null,
                awaitCached = { AvatarImageLoader.awaitCached(checkNotNull(legacyUrl), lifetime) },
            ) {
                loadWhenAllowed(pictures.forOwner(null)) {
                    val url = checkNotNull(legacyUrl)
                    AvatarImageLoader.load(url, MediaTrustDomain.Unique, publicUrl = true, allowRemoteFetch = it)
                }
            }
            image
        }
    }

/** A legacy viewer/thumbnail reads only the still-selected image of a current authoritative row. */
@Composable
private fun rememberLegacyGroupAvatarBytes(
    appState: WhiteNoiseAppState,
    group: AppGroupRecordFfi,
    accountRef: String?,
    legacyUrl: String?,
    encryptedKey: String?,
    pictures: PicturePermission,
): (suspend () -> ByteArray?)? =
    remember(
        appState,
        appState.runtimeGeneration,
        AvatarImageLoader.currentCacheLifetime(),
        accountRef,
        group.groupIdHex,
        legacyUrl,
        encryptedKey,
        pictures,
    ) {
        val mayStart = pictures.forOwner(null)
        val runtime = appState.runtimeGeneration
        val lifetime = AvatarImageLoader.currentCacheLifetime()
        val ownsSource = {
            appState.activeAccountRef == accountRef &&
                appState.runtimeGeneration == runtime &&
                AvatarImageLoader.currentCacheLifetime() == lifetime
        }
        if (accountRef != null && (legacyUrl != null || encryptedKey != null)) {
            suspend {
                readLegacyGroupAvatarBytes(
                    expected = group,
                    accountRef = accountRef,
                    ownerIsCurrent = ownsSource,
                    currentGroup = { appState.currentGroupAvatarItem(accountRef, group.groupIdHex)?.group },
                    readSnapshotGroup = {
                        appState.marmotIo { groupConversationSnapshot(accountRef, group.groupIdHex).details.group }
                    },
                    readBytes = {
                        if (legacyUrl != null) {
                            AvatarImageLoader.peekAnimatedSource(legacyUrl)
                                ?: (
                                    AvatarImageLoader.fetchBytes(
                                        legacyUrl,
                                        GROUP_AVATAR_MAX_PAYLOAD_BYTES,
                                        publicUrl = true,
                                        allowRemoteFetch = mayStart,
                                    )
                                        as? AvatarByteFetchResult.Success
                                )?.bytes
                        } else {
                            appState.downloadGroupPicture(accountRef, group.groupIdHex, mayStart)
                        }
                    },
                )
            }
        } else {
            null
        }
    }

/** The public-URL compatibility seed may be unscoped; retained private seeds may not be retired. */
private fun ChatListAvatarSeed.matchesAvatarPresentationOwner(accountRef: String?): Boolean {
    val currentOwner = this.accountRef == null || this.accountRef == accountRef
    val currentLifetime = cacheLifetime == null || cacheLifetime == AvatarImageLoader.currentCacheLifetime()
    return currentOwner && currentLifetime
}

/** The row's selected asset already includes MDK's group/peer selection and membership checks. */
@Composable
internal fun rememberChatListGroupAvatar(
    appState: WhiteNoiseAppState,
    item: ChatListItem,
    accountRef: String? = appState.activeAccountRef,
    fallbackPictureUrl: String? = null,
): GroupAvatarPresentation =
    rememberGroupAvatarPresentation(
        appState = appState,
        group = item.group,
        durableAvatar = item.selectedAvatarAsset,
        accountRef = accountRef,
        fallbackPictureUrl =
            item.avatarAccount
                ?.let { appState.privateContactAvatarSource(it, accountRef) }
                ?: fallbackPictureUrl,
        firstFrameAvatar = item.firstFrameAvatar,
        profileOwner = item.avatarAccount,
        durableAvatarIsPersonPicture = item.selectedPresentation?.avatarSource?.isPeerSourced() == true,
    )

/** Details, editing and full-picture presentation share the conversation's account and current asset. */
@Composable
internal fun rememberConversationGroupAvatar(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
): GroupAvatarPresentation {
    val item = appState.currentGroupAvatarItem(controller.boundAccountRef, controller.group.groupIdHex)
    val projected = conversationGroupAvatarAsset(controller, item)
    val selected = controller.window.header?.selected ?: item?.selectedPresentation
    val peerPicture = selected?.avatarSource?.isPeerSourced() == true
    val lendsPeer =
        dev.ipf.whitenoise.android.core.GroupProjector
            .lendsPeerAvatar(controller.group, controller.memberCount)
    val peer = (selected?.peerId?.takeIf { peerPicture } ?: controller.avatarAccount).takeIf { lendsPeer }
    val remote = selected?.avatar as? dev.ipf.marmotkit.SelectedAvatarFfi.RemoteImage
    val selection = rememberChatAvatarSelection(appState, controller, projected, peer, remote)
    val asset = selection.asset
    val peerPictureUrl = peer?.let { appState.contactAvatarSource(it, controller.boundAccountRef) }
    val privatePicture = peerPictureUrl?.takeIf(PrivateContactAvatarLoader::isPrivate)
    val lifetime = AvatarImageLoader.currentCacheLifetime()
    val originalBytes =
        remember(appState, controller, asset, controller.boundAccountRef, appState.runtimeGeneration, lifetime) {
            appState.retainedAvatarBytesReader(asset, controller.boundAccountRef)
        }
    val opened = OpenedConversationPeerInput(controller, asset, selected, peer, privatePicture != null)
    val selectedByNative = controller.window.header != null || item?.selectedAvatarAsset != null
    if (privatePicture == null && asset == null && selectedByNative) {
        // An explicit placeholder, removal or identity mismatch must not resurrect older group bytes.
        return GroupAvatarPresentation(null, null).withOpenedConversationPeerPicture(appState, opened)
    }
    val matchingItem =
        item?.takeIf {
            it.group.avatarUrl == controller.group.avatarUrl &&
                it.group.imageHashHex == controller.group.imageHashHex
        }
    val presentation =
        rememberGroupAvatarPresentation(
            appState,
            controller.group,
            asset,
            controller.boundAccountRef,
            privatePicture ?: controller.group.avatarUrl ?: peerPictureUrl,
            matchingItem?.firstFrameAvatar,
            durableAvatarIsPersonPicture = peerPicture,
            profileOwner = peer,
            allowRemoteFetch = !controller.headerRemoteAvatarFetchBlocked(peer),
        )
    return presentation
        .withOpenedConversationPeerPicture(appState, opened)
        .copy(
            loadHeldPicture = selection.load,
            profileOwner = peer?.takeIf { presentation.pictureUrl != null && !presentation.legacyPublicUrl },
            readOriginalBytes =
                (originalBytes ?: presentation.readOriginalBytes).takeUnless {
                    dev.ipf.whitenoise.android.core.PrivateContactAvatarLoader
                        .isPrivate(presentation.pictureUrl)
                },
        )
}

/** Reads current MDK selection without initiating any acquisition or borrowing another account's row. */
internal fun conversationGroupAvatarAsset(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
): AvatarAssetFfi? =
    conversationGroupAvatarAsset(
        controller,
        appState.currentGroupAvatarItem(controller.boundAccountRef, controller.group.groupIdHex),
    )

private fun conversationGroupAvatarAsset(
    controller: ConversationController,
    currentItem: ChatListItem?,
): AvatarAssetFfi? {
    val header = controller.window.header
    if (header != null) {
        return adoptableSelectedAvatarAsset(
            header.avatarAsset,
            header.selected.avatarSource,
            controller.group,
            controller.presentedMemberCount,
            header.selected.avatar,
        )
    }
    return currentItem
        ?.takeIf {
            it.group.avatarUrl == controller.group.avatarUrl &&
                it.group.imageHashHex == controller.group.imageHashHex
        }?.selectedAvatarAsset
}

/**
 * Resolves encrypted pixels only within the current owner, runtime, and authoritative image identity. MDK downloads the
 * image after two waits, so the chat's permission is asked again right before it starts.
 */
@Composable
internal fun rememberEncryptedGroupAvatar(
    appState: WhiteNoiseAppState,
    group: AppGroupRecordFfi,
    accountRef: String? = appState.activeAccountRef,
    retained: ImageBitmap? = null,
    allowRemoteFetch: Boolean = !group.withholdsPictures,
): ImageBitmap? {
    val cacheKey =
        encryptedGroupAvatarCacheKey(accountRef, group).takeIf { allowRemoteFetch && !group.withholdsPictures }
    val pictures = rememberChatPictures(appState, accountRef, group.groupIdHex)
    val lifetime = AvatarImageLoader.currentCacheLifetime()
    val image by key(appState, appState.runtimeGeneration, lifetime, cacheKey, pictures) {
        rememberRecoverableAvatar(
            initialImage = GroupAvatarImageLoader.peek(cacheKey) ?: retained,
            enabled = cacheKey != null && accountRef != null,
        ) {
            loadWhenAllowed(pictures.forOwner(null)) {
                GroupAvatarImageLoader.load(checkNotNull(cacheKey), allowRemoteFetch = it) { mayStart ->
                    appState.downloadGroupPicture(checkNotNull(accountRef), group.groupIdHex, mayStart)
                }
            }
        }
    }
    return image
}

/**
 * Renders the URL component first, then the encrypted MDK image, then an
 * optional DM-peer profile URL, matching AppGroupRecordFfi precedence.
 */
@Composable
// Compatibility and selected-asset presentations share the existing avatar entry point.
@Suppress("FunctionNaming", "LongParameterList")
internal fun GroupAvatar(
    appState: WhiteNoiseAppState,
    group: AppGroupRecordFfi,
    title: String,
    seed: String,
    size: Dp,
    fallbackPictureUrl: String? = null,
    firstFrameAvatar: ChatListAvatarSeed? = null,
    // MarmotKit 0.10.1 keeps avatars durably; its bytes are preferred over fetching the URL, so a row
    // keeps its picture offline and costs no request. Null falls back to the URL path unchanged.
    durableAvatar: AvatarAssetFfi? = null,
    accountRef: String? = appState.activeAccountRef,
    // True only when [durableAvatar] is a member's profile picture (a DM peer), never a group image.
    durableAvatarIsPersonPicture: Boolean = false,
    retainCompatibility: Boolean = false,
    // The direct chat's peer, as public-key hex, so the avatar carries the followed-person badge; null for groups.
    followedAccount: String? = null,
    // The profile that owns a fallback picture can differ from the monogram seed and the follow badge.
    profileOwner: String? = followedAccount,
    allowRemoteFetch: Boolean = !group.withholdsPictures,
    openedPeerPicture: ImageBitmap? = null,
) {
    val effectiveAllowRemoteFetch = allowRemoteFetch && !group.withholdsPictures
    val compatibility =
        if (retainCompatibility && durableAvatar == null) {
            LocalPreparedGroupAvatarPixels.current
                ?.takeIf {
                    it.accountRef == accountRef &&
                        it.runtimeGeneration == appState.runtimeGeneration &&
                        it.lifetime == AvatarImageLoader.currentCacheLifetime()
                }?.compatibility
                ?.takeIf { it.includes(group.groupIdHex) }
        } else {
            null
        }
    val presentation =
        rememberGroupAvatarPresentation(
            appState,
            group,
            durableAvatar,
            accountRef,
            fallbackPictureUrl,
            firstFrameAvatar,
            durableAvatarIsPersonPicture,
            compatibility,
            allowRemoteFetch = effectiveAllowRemoteFetch,
            profileOwner = profileOwner,
            // No larger than a chat row, the avatar draws the row-sized copy while its full pixels load.
            rowCopyEdgePx = with(LocalDensity.current) { size.roundToPx() },
        )
    val url = presentation.pictureUrl?.takeIf { presentation.image == null }
    // Private contact pictures have their own acquisition and invalidation boundaries.
    val publicUrl = url?.takeUnless(PrivateContactAvatarLoader::isPrivate)
    val urlSource =
        if (publicUrl != null && publicUrl == ProfileSanitizer.protocolImageUrl(group.avatarUrl)) {
            ChatListAvatarSource.LEGACY_URL
        } else {
            ChatListAvatarSource.FALLBACK_URL
        }
    Avatar(
        title = title,
        seed = seed,
        size = size,
        pictureUrl = url,
        picture = presentation.image ?: openedPeerPicture?.takeIf { effectiveAllowRemoteFetch },
        animationKey = presentation.animationKey,
        groupAnimation = presentation.groupAnimation,
        pictureDomain = presentation.pictureDomain,
        publicUrl = presentation.legacyPublicUrl,
        profileOwner = presentation.profileOwner,
        initialUrlImage = publicUrl?.let { compatibility?.imageFor(group.groupIdHex, urlSource, it) },
        onUrlImageDisplayed =
            compatibility?.takeIf { presentation.image == null }?.let { retained ->
                { image -> retained.record(group.groupIdHex, urlSource, publicUrl, image) }
            },
        followedAccount = followedAccount,
        allowRemoteFetch = effectiveAllowRemoteFetch,
        permission = presentation.permission,
    )
}
