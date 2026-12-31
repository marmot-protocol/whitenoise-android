package dev.ipf.whitenoise.android.state

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.notifications.LocalNotificationContent
import dev.ipf.whitenoise.android.notifications.NotificationIdentityPictureSources
import kotlin.collections.MutableMap.MutableEntry

/** MDK's stored avatar a notification shows for its conversation, and the worker domain that decodes it. */
internal data class StoredNotificationAvatar(
    val asset: AvatarAssetFfi,
    val domain: MediaTrustDomain,
)

/**
 * #3635: the stored avatar the chat list draws for this row, through the chat list's own adoption rule, so a named
 * group never borrows a member's face while a direct chat shows its contact. Null when the row selects no stored
 * picture the device holds now.
 */
internal fun PresentedChatRowFfi.storedNotificationAvatar(accountRef: String): StoredNotificationAvatar? =
    chatListItemFromProjection(row, presentation, avatarAsset).storedNotificationAvatar(accountRef)

/** #3635: [storedNotificationAvatar] for a row already projected as the chat list's item. */
internal fun ChatListItem.storedNotificationAvatar(accountRef: String): StoredNotificationAvatar? {
    val asset = selectedAvatarAsset?.takeIf { it.isRenderable() } ?: return null
    return StoredNotificationAvatar(asset, chatListAvatarDomain(this, accountRef))
}

/**
 * #3635: the peer whose private contact picture this chat row shows instead of its stored picture, by the chat row's
 * own rule: the account the projector names for a direct chat or an unnamed pair, unless the group owns its picture.
 */
internal fun ChatListItem.privatePictureContact(): String? =
    avatarAccount
        ?.takeUnless { GroupProjector.ownsGroupPicture(this) }

/** #3635: the pixels the chat list already decoded for this row's stored selected avatar, or null without them. */
internal fun ChatListItem.readyStoredAvatarBitmap(accountRef: String): Bitmap? =
    selectedAvatarAsset
        ?.takeIf { it.isRenderable() }
        ?.cacheKey(accountRef)
        ?.let(AvatarImageLoader::cachedImage)
        ?.asAndroidBitmap()

/**
 * #3635: the stored picture a chat row shows for [contact] when no private picture of theirs is in memory, such as
 * after a Clear, from the pixels the chat list already decoded. A cleared choice then shows what the row shows instead
 * of a monogram. Null when no row names [contact] as its peer, or none of their rows has decoded pixels.
 */
internal fun List<ChatListItem>.readyContactRowPicture(
    accountRef: String,
    contact: String,
): Bitmap? =
    firstNotNullOfOrNull { item ->
        item
            .takeIf { it.privatePictureContact().equals(contact, ignoreCase = true) }
            ?.readyStoredAvatarBitmap(accountRef)
    }

/**
 * #3635: the stored picture a notification's late refresh last decoded for each contact's chat row, so a cleared
 * private choice still shows what that row shows when no chat list holds the row, as for a push into a dead process
 * or an account whose chat list is not open. It keeps only [AvatarImageLoader] cache keys, in memory and bounded by
 * [capacity]: the pixels stay in the loader's own bounded cache, so a key whose pixels were evicted reads as nothing.
 * Notification extras never carry the key, since it holds MDK's asset reference, which MDK keeps out of logs.
 */
internal class NotificationContactRowPictures(
    private val capacity: Int = 64,
) {
    private val keys =
        object : LinkedHashMap<ContactSlot, String>(16, 0.75f, true) {
            /** Drops the least recently used contact once more than [capacity] are recorded. */
            override fun removeEldestEntry(eldest: MutableEntry<ContactSlot, String>?): Boolean = size > capacity
        }

    /** Records [asset] as the stored picture [account]'s chat row shows for [contact]. */
    fun record(
        account: String,
        contact: String,
        asset: AvatarAssetFfi,
    ) {
        val key = asset.cacheKey(account) ?: return
        synchronized(keys) { keys[slot(account, contact)] = key }
    }

    /** The decoded pixels last recorded for [contact] in [account], or null when none were or they were evicted. */
    fun ready(
        account: String,
        contact: String,
    ): Bitmap? =
        synchronized(keys) { keys[slot(account, contact)] }
            ?.let(AvatarImageLoader::cachedImage)
            ?.asAndroidBitmap()

    /** One record per account and contact, matching the contact in any case. */
    private fun slot(
        account: String,
        contact: String,
    ): ContactSlot = account to contact.lowercase(java.util.Locale.ROOT)
}

/** An account and a lowercase contact, the key of one [NotificationContactRowPictures] record. */
private typealias ContactSlot = Pair<String, String>

/**
 * Avatar warmup metadata or exact ready-local bitmaps retained across first publication and correction.
 * [storedConversationBitmap] holds the pixels the chat list decoded for the row's stored selected avatar (#3635).
 * [identityContact] is the peer whose private picture the chat row shows instead (#3635). The snapshot never holds
 * that private picture: the card records the peer, and each write applies the choice current at that moment.
 * [senderSelected] preserves MDK ownership even if the late row read fails or the first post has no pixels.
 */
internal data class PreWarmedNotificationAvatars(
    val senderAvatarUrl: String?,
    val groupAvatarUrl: String?,
    val senderAvatarBitmap: Bitmap? = null,
    val groupAvatarBitmap: Bitmap? = null,
    val storedConversationBitmap: Bitmap? = null,
    val identityContact: String? = null,
    val senderSelected: Boolean = false,
) {
    val senderStored: Boolean get() = senderSelected && senderAvatarBitmap != null

    /**
     * Chooses the card image from the same immutable snapshot as the sender image: the picture the chat list shows
     * for the row first (#3635), then the sender's picture for a direct chat or the group's own picture for a group.
     */
    fun conversationBitmap(isDm: Boolean): Bitmap? {
        val own = if (isDm) senderAvatarBitmap else groupAvatarBitmap
        return storedConversationBitmap ?: own
    }
}

/**
 * #3311: where a card first drawn from this ready snapshot may still get a missing picture, using the URLs the
 * post-write prewarm resolved in [warmed]. A direct chat's identity picture is its sender's, so both slots follow
 * the sender URL, and a group's identity comes only from the group URL. Every sender row draws its sender's picture,
 * in a group too (#3635). [reactorOnly] omits the conversation slot for a reaction without a native group header.
 * A picture the card already showed is kept.
 */
internal fun PreWarmedNotificationAvatars.lateIdentitySources(
    warmed: PreWarmedNotificationAvatars,
    isDm: Boolean,
    conversationDomain: dev.ipf.whitenoise.android.media.MediaTrustDomain =
        dev.ipf.whitenoise.android.media.MediaTrustDomain.Unique,
    senderDomain: dev.ipf.whitenoise.android.media.MediaTrustDomain =
        dev.ipf.whitenoise.android.media.MediaTrustDomain.Unique,
    reactorOnly: Boolean = false,
): NotificationIdentityPictureSources =
    NotificationIdentityPictureSources(
        conversationBitmap = conversationBitmap(isDm).takeUnless { reactorOnly },
        conversationUrl = (if (isDm) warmed.senderAvatarUrl else warmed.groupAvatarUrl).takeUnless { reactorOnly },
        senderBitmap = senderAvatarBitmap,
        senderUrl = warmed.senderAvatarUrl,
        conversationDomain = if (isDm) senderDomain else conversationDomain,
        senderDomain = senderDomain,
    )

/**
 * #3635: adds what the chat row shows for this conversation, [item], to a first-post snapshot: the pixels the chat
 * list already decoded for its stored picture, and the peer whose private picture the row shows instead. A missing
 * row, such as on an account whose chat list is not loaded, adds neither.
 */
internal fun PreWarmedNotificationAvatars.withChatRow(
    item: ChatListItem?,
    accountRef: String,
): PreWarmedNotificationAvatars =
    copy(
        storedConversationBitmap = item?.readyStoredAvatarBitmap(accountRef),
        identityContact = item?.privatePictureContact(),
    )

/**
 * #3635: what MDK's presented chat row adds to a late refresh: [storedLoader] reads MDK's stored copy of its picture,
 * [contact] is the peer whose private picture the row shows instead, and [storedPeer] is the peer whose published
 * picture MDK holds for the row (#6081).
 */
internal data class LateRowIdentity(
    val storedLoader: (suspend () -> Bitmap?)?,
    val contact: String?,
    val storedPeer: String? = null,
)

/**
 * #3635: gives each picture a late refresh may still supply a loader, so the refresh fetches only through loaders
 * and never through a raw URL. A [reactorOnly] card or a card already showing the stored picture reads no [row].
 * Otherwise the stored copy comes first and the row's peer is carried along, a
 * missing URL picture gets a [urlLoader], and a group picture that has no URL, such as a Marmot encrypted image,
 * gets the [encryptedGroupLoader]. A missing sender picture with a URL gets a [urlLoader] too.
 */
internal suspend fun NotificationIdentityPictureSources.withLateLoaders(
    isDm: Boolean,
    reactorOnly: Boolean,
    storedShown: Boolean,
    row: suspend () -> LateRowIdentity?,
    encryptedGroupLoader: suspend () -> (suspend () -> Bitmap?)?,
    urlLoader: (String, MediaTrustDomain, Boolean) -> suspend () -> Bitmap?,
): NotificationIdentityPictureSources {
    val conversation =
        if (reactorOnly || storedShown) {
            this
        } else {
            val shown = conversationBitmap != null
            val url = conversationUrl?.takeUnless { shown || it.isBlank() }
            val stored = row()
            copy(
                storedConversationLoader = stored?.storedLoader,
                identityContact = stored?.contact,
                conversationLoader =
                    when {
                        url != null -> urlLoader(url, conversationDomain, !isDm)
                        !isDm && !shown -> encryptedGroupLoader()
                        else -> null
                    },
            )
        }
    return conversation.senderUrl
        ?.takeIf { conversation.senderBitmap == null }
        ?.let { url -> conversation.copy(senderLoader = urlLoader(url, conversation.senderDomain, false)) }
        ?: conversation
}

/**
 * #3635: a late picture loader for [url] that starts nothing while [locked] and drops a picture that finishes after
 * the lock appears. A download already running when the lock appears is not cancelled, only its result is dropped.
 */
internal fun lockCheckedPictureLoader(
    url: String,
    domain: MediaTrustDomain,
    locked: () -> Boolean,
    load: suspend (String, MediaTrustDomain) -> Bitmap?,
): suspend () -> Bitmap? = { if (locked()) null else load(url, domain)?.takeUnless { locked() } }

/**
 * #3311: a late picture refresh prepared inside the enrichment permit, from the content the card shows and where its
 * missing pictures may still come from, and run after the permit is released.
 */
internal data class LateNotificationIdentity(
    val content: LocalNotificationContent,
    val sources: NotificationIdentityPictureSources,
)

/** Snapshots only decoded cache hits; no URL reaches a presenter that could start enrichment. */
internal fun readyNotificationAvatarSnapshot(
    senderUrl: String?,
    groupUrl: String?,
): PreWarmedNotificationAvatars =
    PreWarmedNotificationAvatars(
        senderAvatarUrl = null,
        groupAvatarUrl = null,
        senderAvatarBitmap = AvatarImageLoader.peekBitmap(ProfileSanitizer.protocolImageUrl(senderUrl)),
        groupAvatarBitmap = AvatarImageLoader.peekBitmap(ProfileSanitizer.protocolImageUrl(groupUrl)),
    )
