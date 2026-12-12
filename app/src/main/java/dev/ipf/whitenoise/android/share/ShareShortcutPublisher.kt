package dev.ipf.whitenoise.android.share

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.PersistableBundle
import android.os.SystemClock
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.core.app.Person
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import dev.ipf.whitenoise.android.MainActivity
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import dev.ipf.whitenoise.android.notifications.CONVERSATION_SHARE_TARGET_CATEGORY
import dev.ipf.whitenoise.android.notifications.ConversationShortcutWrites
import dev.ipf.whitenoise.android.notifications.InFlightConversationShortcuts
import dev.ipf.whitenoise.android.notifications.NotificationPreviewPreferences
import dev.ipf.whitenoise.android.notifications.NotificationPreviewToken
import dev.ipf.whitenoise.android.notifications.PinnedConversationTokens
import dev.ipf.whitenoise.android.notifications.ShortcutFingerprint
import dev.ipf.whitenoise.android.notifications.ShortcutPublicationReceipt
import dev.ipf.whitenoise.android.notifications.UserEventNotificationGroup
import dev.ipf.whitenoise.android.notifications.conversationShortcutAccountExtras
import dev.ipf.whitenoise.android.notifications.conversationShortcutId
import dev.ipf.whitenoise.android.notifications.conversationShortcutIsRich
import dev.ipf.whitenoise.android.notifications.directShareConversationShortcutId
import dev.ipf.whitenoise.android.notifications.emojiPlainText
import dev.ipf.whitenoise.android.notifications.genericNotificationShortcut
import dev.ipf.whitenoise.android.notifications.isConversationShortcutId
import dev.ipf.whitenoise.android.notifications.notificationConversationIcon
import dev.ipf.whitenoise.android.notifications.preferredConversationShortcutTitle
import dev.ipf.whitenoise.android.notifications.prepareEmojiLabels
import dev.ipf.whitenoise.android.notifications.shortcutFingerprint
import dev.ipf.whitenoise.android.notifications.shortcutPreviewAllowed
import dev.ipf.whitenoise.android.notifications.stampShortcutPreview
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.readyStoredAvatarBitmap

internal const val MAX_SHARE_SHORTCUTS = 8
private const val SHARE_SHORTCUT_SHORT_LABEL_MAX = 24
private const val UNCHANGED_INPUT_WINDOW_MILLIS = 30_000L

data class ShareShortcutTarget(
    val accountRef: String,
    val groupIdHex: String,
    val title: String,
    val avatarUrl: String? = null,
    val avatarBitmap: Bitmap? = null,
    val localContactAvatar: Boolean = false,
)

/**
 * The active account's recent chats as ranked Direct Share targets, skipping pending invites. A target's picture is
 * the one the chat list shows for the row: its first-frame seed, else the decoded pixels of the row's stored selected
 * avatar (#3635), so a refresh that rebuilds a card's shortcut keeps the picture its card shows.
 */
internal fun selectShareShortcutTargets(
    accountRef: String,
    chats: List<ChatListItem>,
    limit: Int = MAX_SHARE_SHORTCUTS,
    displayTitle: (ChatListItem) -> String,
): List<ShareShortcutTarget> =
    chats
        .filterNot { it.group.pendingConfirmation }
        .take(limit)
        .mapNotNull { item ->
            val groupId = item.group.groupIdHex.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            ShareShortcutTarget(
                accountRef = accountRef,
                groupIdHex = groupId,
                title = displayTitle(item),
                avatarUrl =
                    ProfileSanitizer.protocolImageUrl(item.group.avatarUrl)
                        ?: ProfileSanitizer.protocolImageUrl(item.projection?.avatarUrl),
                avatarBitmap =
                    item.firstFrameAvatar?.image?.asAndroidBitmap() ?: item.readyStoredAvatarBitmap(accountRef),
            )
        }

/** A shortcut ready to publish and the picture its icon was drawn from, which the platform cannot read back. */
private class PicturedShortcut(
    val shortcut: ShortcutInfoCompat,
    val picture: Any?,
)

/** The ranked targets to publish and the card-backed dynamic shortcuts that must stay published beside them. */
internal data class ShareShortcutPlan(
    val targets: List<ShareShortcutTarget>,
    val retained: List<ShortcutInfoCompat>,
)

/**
 * Fits the ranked [candidates] beside the [cardBacked] shortcuts under the platform's [maxShortcuts] cap.
 * Replacing the dynamic set deletes any dynamic shortcut it omits, and Android removes a deleted shortcut's
 * conversation channel together with the live cards posted into it, so a shortcut that still backs a card is
 * retained and the lowest-ranked targets give up their slots first. A card-backed shortcut that is also a
 * target is published once, as the target.
 */
internal fun planShareShortcuts(
    candidates: List<ShareShortcutTarget>,
    cardBacked: List<ShortcutInfoCompat>,
    maxShortcuts: Int,
): ShareShortcutPlan {
    val cards = cardBacked.distinctBy { it.id }.sortedBy { it.rank }
    for (count in candidates.size downTo 0) {
        val targets = candidates.take(count)
        val targetIds = targets.mapNotNull { directShareConversationShortcutId(it.accountRef, it.groupIdHex) }.toSet()
        val retained = cards.filterNot { it.id in targetIds }
        if (targets.size + retained.size <= maxShortcuts) return ShareShortcutPlan(targets, retained)
    }
    return ShareShortcutPlan(emptyList(), cards.take(maxShortcuts.coerceAtLeast(0)))
}

/** Shortcut ids of this app's live conversation cards, read from the platform so no card state is duplicated here. */
internal fun liveCardShortcutIds(context: Context): Set<String> =
    runCatching {
        context
            .getSystemService(NotificationManager::class.java)
            .activeNotifications
            .mapNotNull { it.notification.shortcutId }
            .filter(::isConversationShortcutId)
            .toSet()
    }.getOrDefault(emptySet())

internal fun buildShareShortcutIntent(context: Context): Intent =
    Intent(context, MainActivity::class.java).apply {
        action = Intent.ACTION_VIEW
        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
    }

/** Builds an account-routed recent-chat target with the captured preview policy and local conversation icon. */
internal fun buildShareShortcut(
    context: Context,
    target: ShareShortcutTarget,
    existingTitle: String? = null,
    rank: Int = 0,
    previewToken: NotificationPreviewToken? = null,
): ShortcutInfoCompat? {
    val shortcutId = directShareConversationShortcutId(target.accountRef, target.groupIdHex) ?: return null
    val title = preferredConversationShortcutTitle(context.emojiPlainText(target.title), existingTitle)
    return ShortcutInfoCompat
        .Builder(context, shortcutId)
        .setShortLabel(title.take(SHARE_SHORTCUT_SHORT_LABEL_MAX).ifBlank { context.getString(R.string.app_name) })
        .setLongLabel(title)
        .setIcon(
            notificationConversationIcon(
                title = title,
                seed = shortcutId,
                avatarBitmap = target.avatarBitmap.takeIf { target.localContactAvatar },
            ),
        ).setIntent(buildShareShortcutIntent(context))
        .setRank(rank)
        .setLongLived(true)
        .setCategories(setOf(CONVERSATION_SHARE_TARGET_CATEGORY))
        .setExtras(shareShortcutExtras(target.accountRef, null, previewToken))
        .build()
}

/**
 * Rebuild a notification-published shortcut through the public AndroidX API, drawing [picture] or the monogram.
 * AndroidX's shortcut copy constructor is library-internal, so copying it from
 * application code fails Android Lint's RestrictedApi check.
 */
private fun rebuildRichShareShortcut(
    context: Context,
    target: ShareShortcutTarget,
    existing: ShortcutInfoCompat,
    picture: Bitmap?,
    rank: Int,
    previewToken: NotificationPreviewToken,
): ShortcutInfoCompat {
    val requestedTitle = context.emojiPlainText(target.title)
    return rebuildShortcut(
        context = context,
        existing = existing,
        title = preferredConversationShortcutTitle(requestedTitle, existing.longLabel?.toString()),
        avatarBitmap = picture,
        rank = rank,
        categories = existing.categories.orEmpty() + CONVERSATION_SHARE_TARGET_CATEGORY,
        extras = shareShortcutExtras(target.accountRef, existing.extras, previewToken),
    )
}

/**
 * Keeps a card-backed shortcut through a refresh. A shortcut held for a pending card is retained as the presenter
 * published it moments ago, picture, Person and preview stamp included, but as its share-ineligible twin: a retained
 * entry is not a recent chat of the active account, and a pending card of the account just switched away from must
 * not become a share suggestion. AndroidX restricts copying a shortcut, and the public readback carries neither icon
 * nor Person, so the presenter builds that twin when it publishes. Any other is rebuilt from the readback, which
 * carries no icon, so the presenter is told to publish its picture again. The caller's final privacy pass still
 * turns a hidden-preview shortcut generic.
 */
private fun retainCardBackedShortcut(
    context: Context,
    existing: ShortcutInfoCompat,
    rank: Int,
    previewToken: NotificationPreviewToken,
    candidate: ShareShortcutTarget? = null,
): PicturedShortcut =
    InFlightConversationShortcuts.retainedShortcut(existing.id)?.let { held -> PicturedShortcut(held, held) } ?: run {
        val picture = candidate?.let { it.avatarBitmap ?: AvatarImageLoader.peekBitmap(it.avatarUrl) }
        if (picture == null) {
            InFlightConversationShortcuts.markIdentityLost(existing.id, ifPictured = candidate != null)
        }
        PicturedShortcut(rebuildCardBackedShortcut(context, existing, rank, previewToken, picture), picture)
    }

/**
 * Re-expresses a dynamic shortcut that still backs a live card so replacing the dynamic set cannot delete its
 * conversation. Ownership and routing carry over unchanged. A card's own shortcut is never stamped, so a label that
 * is not already hidden is stamped with [previewToken] and the privacy gate that follows keeps it only while the
 * policy still allows previews, as it does for every other entry. The share-target category is dropped because a
 * retained entry is not a recent chat of the active account.
 */
private fun rebuildCardBackedShortcut(
    context: Context,
    existing: ShortcutInfoCompat,
    rank: Int,
    previewToken: NotificationPreviewToken,
    avatarBitmap: Bitmap? = null,
): ShortcutInfoCompat {
    val label = existing.longLabel?.toString()
    val extras = existing.extras?.let { PersistableBundle(it) } ?: PersistableBundle()
    if (!extras.getBoolean(NotificationPreviewPreferences.EXTRA_HIDDEN)) {
        stampShortcutPreview(previewToken, extras)
    }
    return rebuildShortcut(
        context = context,
        existing = existing,
        title = if (label.isNullOrBlank()) context.getString(R.string.app_name) else context.emojiPlainText(label),
        avatarBitmap = avatarBitmap,
        rank = rank,
        categories = existing.categories.orEmpty() - CONVERSATION_SHARE_TARGET_CATEGORY,
        extras = extras,
    )
}

/** Copies the routing fields of a platform readback onto a fresh long-lived shortcut with a rebuilt icon and person. */
private fun rebuildShortcut(
    context: Context,
    existing: ShortcutInfoCompat,
    title: String,
    avatarBitmap: Bitmap?,
    rank: Int,
    categories: Set<String>,
    extras: PersistableBundle?,
): ShortcutInfoCompat {
    val icon =
        notificationConversationIcon(
            title = title,
            seed = existing.id,
            avatarBitmap = avatarBitmap,
        )
    val person =
        Person
            .Builder()
            .setName(title)
            .setKey(existing.id)
            .setIcon(icon)
            .build()
    val builder =
        ShortcutInfoCompat
            .Builder(context, existing.id)
            .setShortLabel(title.take(SHARE_SHORTCUT_SHORT_LABEL_MAX).ifBlank { context.getString(R.string.app_name) })
            .setLongLabel(title)
            .setIcon(icon)
            .setIntents(existing.intents)
            .setPerson(person)
            .setRank(rank)
            .setLongLived(true)
            .setCategories(categories)
    extras?.let(builder::setExtras)
    existing.activity?.let(builder::setActivity)
    existing.disabledMessage?.let(builder::setDisabledMessage)
    existing.locusId?.let(builder::setLocusId)
    if (existing.excludedFromSurfaces != 0) {
        builder.setExcludedFromSurfaces(existing.excludedFromSurfaces)
    }
    return builder.build()
}

private fun shareShortcutExtras(
    accountRef: String,
    original: PersistableBundle?,
    token: NotificationPreviewToken?,
): PersistableBundle {
    val extras = PersistableBundle(original ?: checkNotNull(conversationShortcutAccountExtras(accountRef)))
    if (token != null) {
        extras.remove(NotificationPreviewPreferences.EXTRA_HIDDEN)
        stampShortcutPreview(token, extras)
    }
    return extras
}

/**
 * Publishes the active account's recent chats as Direct Share targets. [dynamicShortcuts] and [cardShortcutIds]
 * identify the dynamic shortcuts that still back live cards, which every publication keeps. A publication identical to
 * this process's last one is skipped while Android still holds it and nothing else has rewritten a shortcut (#4847).
 */
class ShareShortcutPublisher(
    private val context: Context,
    private val maxShortcutCount: () -> Int = {
        ShortcutManagerCompat.getMaxShortcutCountPerActivity(context).coerceAtLeast(0)
    },
    private val setDynamicShortcuts: (List<ShortcutInfoCompat>) -> Boolean = { shortcuts ->
        ShortcutManagerCompat.setDynamicShortcuts(context, shortcuts)
    },
    private val avatarOverride: (String, ChatListItem) -> Pair<Boolean, Bitmap?> = { _, _ -> false to null },
    private val existingShortcuts: () -> List<ShortcutInfoCompat> = {
        ShortcutManagerCompat.getShortcuts(
            context,
            ShortcutManagerCompat.FLAG_MATCH_DYNAMIC or ShortcutManagerCompat.FLAG_MATCH_CACHED,
        )
    },
    private val dynamicShortcuts: () -> List<ShortcutInfoCompat> = {
        ShortcutManagerCompat.getDynamicShortcuts(context)
    },
    private val cardShortcutIds: () -> Set<String> = { liveCardShortcutIds(context) },
    private val unchangedInputWindowMillis: Long = UNCHANGED_INPUT_WINDOW_MILLIS,
    private val elapsedMillis: () -> Long = SystemClock::elapsedRealtime,
) {
    private val receipt = ShortcutPublicationReceipt<List<ShortcutFingerprint>>(ConversationShortcutWrites::shared)

    /**
     * The in-memory inputs of the last publication that was verified against Android, and when. An identical input
     * inside [unchangedInputWindowMillis] returns before any platform read, bitmap render or lock; the window bounds
     * how long a change only Android can see, as a dismissed card or an evicted shortcut, goes unnoticed.
     */
    private val inputReceipt = ShortcutPublicationReceipt<ShareInputSignature>(ConversationShortcutWrites::shared)

    @Volatile private var inputVerifiedAt = 0L

    /**
     * Publish recent-chat Direct Share targets for the active account only.
     * Preserves rich notification shortcuts (person + locus) instead of
     * downgrading them, and applies the ranked list in one [setDynamicShortcuts]
     * call so recency is not reversed by per-item pushes.
     */
    fun publish(
        accountRef: String,
        chats: List<ChatListItem>,
        displayTitle: (ChatListItem) -> String,
    ) = publish(accountRef, chats, { true }, displayTitle)

    /** Rechecks a replaceable off-main refresh under the privacy lock before changing Direct Share inventory. */
    fun publish(
        accountRef: String,
        chats: List<ChatListItem>,
        isCurrent: () -> Boolean,
        displayTitle: (ChatListItem) -> String,
    ) = publish(accountRef, chats, isCurrent, displayTitle) {}

    /** Prepare both active and platform-readback titles before entering the publication lock. */
    internal suspend fun publishWithEmojiLabels(
        accountRef: String,
        chats: List<ChatListItem>,
        isCurrent: () -> Boolean,
        displayTitle: (ChatListItem) -> String,
    ) = publish(accountRef, chats, isCurrent, displayTitle) { labels -> context.prepareEmojiLabels(labels) }

    /**
     * Selects the targets outside the publication lock, then plans, privacy-gates and publishes them inside it,
     * skipping the platform write when nothing changed since this process's last publication.
     */
    @Suppress("LongMethod") // Selection and final privacy-gated publication form one platform operation.
    private inline fun publish(
        accountRef: String,
        chats: List<ChatListItem>,
        isCurrent: () -> Boolean,
        noinline displayTitle: (ChatListItem) -> String,
        prepareLabels: (List<String>) -> Unit,
    ) {
        val publicationGeneration = PinnedConversationTokens.captureRequest()
        val stale = accountRef.isBlank() || !isCurrent()
        if (stale || !PinnedConversationTokens.isPublicationCurrent(publicationGeneration)) return
        val previewToken = NotificationPreviewPreferences.capture(context)
        val chatsByGroup = chats.associateBy { it.group.groupIdHex }
        val candidates =
            selectShareShortcutTargets(accountRef, chats, MAX_SHARE_SHORTCUTS, displayTitle).map { target ->
                val item = chatsByGroup[target.groupIdHex] ?: return@map target
                val (changed, bitmap) = avatarOverride(accountRef, item)
                if (changed) target.copy(avatarBitmap = bitmap, avatarUrl = null, localContactAvatar = true) else target
            }
        val inFlightRevision = InFlightConversationShortcuts.revision
        val signature = shareInputSignature(accountRef, previewToken, candidates, chatsByGroup, inFlightRevision)
        if (unchangedInputWindowMillis > 0 &&
            inputReceipt.matches(signature) &&
            elapsedMillis() - inputVerifiedAt in 0 until unchangedInputWindowMillis
        ) {
            return
        }
        val maxShortcuts = maxShortcutCount().coerceAtLeast(0)
        val existingById = existingShortcuts().associateBy { it.id }
        val readbackLabels =
            existingById.values.mapNotNull { shortcut ->
                shortcut.longLabel?.toString()?.takeIf { isConversationShortcutId(shortcut.id) }
            }
        prepareLabels(candidates.map { it.title } + readbackLabels)
        synchronized(UserEventNotificationGroup.mutationLock) {
            // Forgotten before the currency check: a newer request either saw this forget and takes the locked path,
            // or replaced this one first, so the check below stops it before it can overwrite the newer inventory.
            inputReceipt.forget()
            if (!isCurrent()) return@synchronized
            if (!PinnedConversationTokens.isPublicationCurrent(publicationGeneration)) return@synchronized
            val writesSeen = ConversationShortcutWrites.shared()
            // Card posts hold this lock while they publish a shortcut, so the live-card read cannot miss one.
            val dynamic = lazy(LazyThreadSafetyMode.NONE) { dynamicShortcuts() }
            val plan = planShareShortcuts(candidates, cardBackedShortcuts(dynamic), maxShortcuts)
            val targetShortcuts = targetShortcuts(accountRef, plan.targets, existingById, previewToken)
            val retainedShortcuts =
                retainCardBackedShortcuts(accountRef, plan.retained, candidates, targetShortcuts.size, previewToken)
            val publication = currentPublicationShortcuts(accountRef, chats, targetShortcuts + retainedShortcuts)
            if (publishUnlessUnchanged(publication, dynamic)) {
                inputReceipt.record(signature, writesSeen)
                inputVerifiedAt = elapsedMillis()
            }
        }
    }

    /**
     * Replaces the dynamic set with [publication] unless this process last published exactly it, Android's dynamic
     * set still holds exactly those ids, and no other path has rewritten a shortcut since. Only a write Android
     * accepts is remembered, so a rate-limited one is retried. The caller holds the publication lock, which
     * notification posts take to push their shortcuts, so no push can land between the check and the write. Returns
     * whether Android now holds [publication].
     */
    private fun publishUnlessUnchanged(
        publication: List<PicturedShortcut>,
        dynamic: Lazy<List<ShortcutInfoCompat>>,
    ): Boolean {
        val fingerprint = publication.map { shortcutFingerprint(it.shortcut, it.picture) }
        val unchanged =
            receipt.matches(fingerprint) &&
                dynamic.value.mapTo(HashSet()) { it.id } == fingerprint.mapTo(HashSet()) { it.id }
        if (unchanged) return true
        val writeCount = ConversationShortcutWrites.shared()
        receipt.forget()
        val accepted = setDynamicShortcuts(publication.map { it.shortcut })
        if (accepted) receipt.record(fingerprint, writeCount)
        return accepted
    }

    /**
     * Dynamic conversation shortcuts that still back a live card, or that the presenter published for a card it is
     * about to post, which replacing the dynamic set must not delete. Both are read under the shared publication lock,
     * and [dynamic] is read only when a card needs it.
     */
    private fun cardBackedShortcuts(dynamic: Lazy<List<ShortcutInfoCompat>>): List<ShortcutInfoCompat> {
        val cards = cardShortcutIds() + InFlightConversationShortcuts.ids()
        if (cards.isEmpty()) return emptyList()
        return dynamic.value.filter { it.id in cards && isConversationShortcutId(it.id) }
    }

    private fun retainCardBackedShortcuts(
        accountRef: String,
        retained: List<ShortcutInfoCompat>,
        candidates: List<ShareShortcutTarget>,
        rankOffset: Int,
        previewToken: NotificationPreviewToken,
    ): List<PicturedShortcut> {
        val candidatesByConversationId =
            buildMap(candidates.size) {
                candidates.forEach { target ->
                    conversationShortcutId(accountRef, target.groupIdHex)?.let { put(it, target) }
                }
            }
        return retained.mapIndexed { index, shortcut ->
            retainCardBackedShortcut(
                context = context,
                existing = shortcut,
                rank = rankOffset + index,
                previewToken = previewToken,
                candidate = candidatesByConversationId[shortcut.id],
            )
        }
    }

    /**
     * Builds the ranked recent-chat shortcuts, upgrading rich notification shortcuts instead of downgrading them. A
     * rich shortcut rebuilt with no picture is marked, so a card whose picture it drops gets it back at its next post.
     */
    private fun targetShortcuts(
        accountRef: String,
        targets: List<ShareShortcutTarget>,
        existingById: Map<String, ShortcutInfoCompat>,
        previewToken: NotificationPreviewToken,
    ): List<PicturedShortcut> =
        targets.mapIndexedNotNull { rank, target ->
            val shortcutId =
                directShareConversationShortcutId(accountRef, target.groupIdHex)
                    ?: return@mapIndexedNotNull null
            val existing = existingById[shortcutId]
            if (existing != null && conversationShortcutIsRich(existing)) {
                val picture = target.avatarBitmap ?: AvatarImageLoader.peekBitmap(target.avatarUrl)
                if (picture == null) InFlightConversationShortcuts.markIdentityLost(shortcutId, ifPictured = true)
                val rebuilt = rebuildRichShareShortcut(context, target, existing, picture, rank, previewToken)
                PicturedShortcut(rebuilt, picture)
            } else {
                buildShareShortcut(
                    context,
                    target,
                    existing?.longLabel?.toString(),
                    rank,
                    previewToken,
                )?.let { PicturedShortcut(it, target.avatarBitmap.takeIf { target.localContactAvatar }) }
            }
        }

    /** Resolves final privacy and private-contact pixels only inside the caller's publication lock. */
    private fun currentPublicationShortcuts(
        accountRef: String,
        chats: List<ChatListItem>,
        shortcuts: List<PicturedShortcut>,
    ): List<PicturedShortcut> =
        shortcuts.map { pictured ->
            val shortcut = pictured.shortcut
            if (shortcutPreviewAllowed(context, shortcut)) {
                val item =
                    chats.firstOrNull {
                        directShareConversationShortcutId(accountRef, it.group.groupIdHex) == shortcut.id ||
                            conversationShortcutId(accountRef, it.group.groupIdHex) == shortcut.id
                    }
                val peer =
                    item?.let {
                        it.avatarAccount
                    }
                val current = item?.let { avatarOverride(accountRef, it) }
                if (peer != null) stampPeerShortcut(shortcut, peer, item)
                if (peer != null && current?.first == true) {
                    val withPicture =
                        dev.ipf.whitenoise.android.notifications
                            .withContactPictureIcon(context, shortcut, peer, current.second)
                    PicturedShortcut(withPicture, current.second)
                } else {
                    pictured
                }
            } else {
                PicturedShortcut(genericNotificationShortcut(context, shortcut), null)
            }
        }

    /** Preserve contact ownership before the first override, without borrowing group-owned icons. */
    private fun stampPeerShortcut(
        shortcut: ShortcutInfoCompat,
        peer: String,
        item: ChatListItem,
    ) {
        val ownsConversationIcon =
            !dev.ipf.whitenoise.android.core.GroupProjector
                .ownsGroupPicture(item)
        dev.ipf.whitenoise.android.notifications
            .stampContactPictureShortcut(shortcut, peer, ownsConversationIcon)
    }
}
