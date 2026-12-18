package dev.ipf.whitenoise.android.notifications

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.graphics.Bitmap
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.state.ChatUpgradeResources
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Request acceptance is distinct from the launcher's later approval; no app-owned pinned flag is stored. */
internal enum class ConversationPinResult { REQUESTED, ALREADY_PINNED, UNSUPPORTED, UNAVAILABLE, FAILED }

/** A transient source projection; no launcher presentation or protocol data is persisted by Android. */
internal data class PinnedConversationPresentation(
    val title: String,
    val avatar: Bitmap? = null,
    val contact: String? = null,
    val currentAvatar: (() -> Bitmap?)? = null,
    val currentPicture: (() -> PinnedConversationPicture)? = null,
)

/** The platform owns approved pins, including denial, duplicate requests and process recreation. */
internal interface PinnedShortcutPlatform {
    /** Availability belongs to the current launcher and may change while the app is backgrounded. */
    fun supported(): Boolean

    /** Reads OS inventory; accepted requests are absent until the user actually approves them. */
    fun shortcuts(): List<ShortcutInfoCompat>

    /** True means the request was handed off, not that the user approved or installed the shortcut. */
    fun request(
        shortcut: ShortcutInfoCompat,
        callback: IntentSender,
    ): Boolean

    /** Returns whether platform presentation updates were accepted so callers can try generic fallback. */
    fun update(shortcuts: List<ShortcutInfoCompat>): Boolean

    /** Retires only the exact IDs supplied; a recreated destination has a distinct generation-bound ID. */
    fun disable(ids: List<String>)
}

/** Android launcher adapter; app-private credentials remain separate from platform inventory. */
internal class AndroidPinnedShortcutPlatform(
    private val context: Context,
) : PinnedShortcutPlatform {
    /** Rechecks the active launcher instead of caching support across foreground sessions. */
    override fun supported(): Boolean = ShortcutManagerCompat.isRequestPinShortcutSupported(context)

    /** Includes cached and pinned variants so cleanup does not depend on dynamic-shortcut recency. */
    override fun shortcuts(): List<ShortcutInfoCompat> =
        ShortcutManagerCompat.getShortcuts(
            context,
            ShortcutManagerCompat.FLAG_MATCH_PINNED or ShortcutManagerCompat.FLAG_MATCH_DYNAMIC or
                ShortcutManagerCompat.FLAG_MATCH_CACHED,
        )

    /** The system owns approval and invokes the explicit callback only after a successful pin. */
    override fun request(
        shortcut: ShortcutInfoCompat,
        callback: IntentSender,
    ): Boolean = ConversationShortcutWrites.requestPin(context, shortcut, callback)

    /** Updates existing IDs in place without requesting approval or creating a new pin. */
    override fun update(shortcuts: List<ShortcutInfoCompat>): Boolean =
        ConversationShortcutWrites.update(
            context,
            shortcuts,
        )

    /** Disables removed destinations behind the localized unavailable message, then drops their other variants. */
    override fun disable(ids: List<String>) {
        if (ids.isEmpty()) return
        ShortcutManagerCompat.disableShortcuts(context, ids, context.getString(R.string.pinned_shortcut_unavailable))
        ShortcutManagerCompat.removeDynamicShortcuts(context, ids)
        ShortcutManagerCompat.removeLongLivedShortcuts(context, ids)
    }
}

/** Explicit launcher requests and refreshes share the notification privacy publication lock. */
internal class PinnedConversationShortcuts(
    private val context: Context,
    private val platform: PinnedShortcutPlatform = AndroidPinnedShortcutPlatform(context),
    private val tokens: PinnedConversationTokens = PinnedConversationTokens.create(context),
) {
    /** Runs off-main after credential creation; revalidates ownership under the publication lock at commit. */
    fun request(
        capability: PinnedConversationCapability,
        title: String,
        avatarUrl: String?,
        avatar: Bitmap? = null,
        presentation: PinnedConversationPresentation? = null,
        stillCurrent: () -> Boolean,
    ): ConversationPinResult =
        synchronized(UserEventNotificationGroup.mutationLock) {
            runCatching {
                when {
                    !platform.supported() -> ConversationPinResult.UNSUPPORTED
                    !stillCurrent() || !tokens.isValid(capability) -> ConversationPinResult.UNAVAILABLE
                    platform.findEnabledPin(context, capability) != null -> {
                        val prior = platform.findEnabledPin(context, capability)
                        val current = build(capability, title, avatarUrl, avatar, presentation, prior).shortcut
                        if (!stillCurrent() || !tokens.isValid(capability)) {
                            return@synchronized ConversationPinResult.UNAVAILABLE
                        }
                        if (!runCatching { platform.update(listOf(current)) }.getOrDefault(false)) {
                            platform.update(listOf(genericNotificationShortcut(context, current)))
                        }
                        ConversationPinResult.ALREADY_PINNED
                    }
                    else -> {
                        val callback =
                            PendingIntent
                                .getBroadcast(
                                    context,
                                    0,
                                    PinnedConversationNavigation.callbackIntent(context, capability),
                                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                                ).intentSender
                        val current = build(capability, title, avatarUrl, avatar, presentation).shortcut
                        if (!stillCurrent() || !tokens.isValid(capability)) {
                            return@synchronized ConversationPinResult.UNAVAILABLE
                        }
                        val accepted = platform.request(current, callback)
                        if (accepted) ConversationPinResult.REQUESTED else ConversationPinResult.FAILED
                    }
                }
            }.getOrDefault(ConversationPinResult.FAILED)
        }

    /**
     * Scrubs peer-owned pixels captured before approval; true asks the caller to rebuild from a current native row.
     * A stale approval can disable only its old platform ID, and group-owned pictures retain precedence. Every
     * approval counts as a pin write, since the launcher may have installed a captured payload over a refreshed pin.
     */
    fun approved(capability: PinnedConversationCapability): Boolean =
        synchronized(UserEventNotificationGroup.mutationLock) {
            ConversationShortcutWrites.pinApproved()
            val matches =
                runCatching {
                    platform.shortcuts().filter { it.matchesCapability(context, capability) }
                }.getOrDefault(emptyList())
            val keyedId = capability.keyedShortcutIdOrNull(context)
            val prior =
                matches.firstOrNull { it.isPinned && it.id == keyedId }
                    ?: matches.firstOrNull { it.isPinned }
                    ?: matches.firstOrNull { it.id == keyedId }
                    ?: matches.firstOrNull()
            val targetIds = matches.map { it.id }.ifEmpty { listOf(keyedId ?: capability.shortcutId) }
            if (!tokens.isValid(capability)) {
                try {
                    if (matches.isNotEmpty()) {
                        platform.update(matches.map { genericNotificationShortcut(context, it) })
                    }
                } finally {
                    platform.disable(targetIds)
                }
                return@synchronized false
            }
            if (prior == null) return@synchronized false
            val previewAllowed = shortcutPreviewAllowed(context, prior)
            val contactOwned = contactPictureOwnsConversationIcon(prior)
            val toScrub =
                matches.filter {
                    !shortcutPreviewAllowed(context, it) || contactPictureOwnsConversationIcon(it)
                }
            if (toScrub.isNotEmpty()) {
                val scrubbed =
                    runCatching {
                        platform.update(toScrub.map { genericNotificationShortcut(context, it) })
                    }
                if (!scrubbed.getOrDefault(false)) {
                    platform.disable(toScrub.map { it.id })
                    scrubbed.getOrThrow()
                    return@synchronized false
                }
            }
            previewAllowed && contactOwned
        }

    /**
     * Queries launcher ownership off-main before the caller prepares titles or cached avatar pixels. A remembered
     * empty answer in [noPins] skips the lock and the launcher query.
     */
    fun hasPinnedConversations(
        accountRef: String,
        noPins: NoPinnedConversations? = null,
    ): Boolean {
        if (noPins?.holds(accountRef) == true) return false
        return synchronized(UserEventNotificationGroup.mutationLock) {
            val writesSeen = ConversationShortcutWrites.pins()
            val has = platform.shortcuts().any { it.isPinned && pinCapability(it)?.accountRef == accountRef }
            if (has) noPins?.forget() else noPins?.record(accountRef, writesSeen)
            has
        }
    }

    /**
     * Current labels come from source projections; omitted valid pins retain only current-privacy presentations.
     * Obsolete refreshes cannot publish after waiting for the lock. With a [receipt], a refresh that would write
     * exactly what it last wrote, to the same pins, with no other pin write since, leaves the launcher alone (#4847).
     */
    fun refresh(
        accountRef: String,
        presentations: Map<String, PinnedConversationPresentation>,
        receipt: ShortcutPublicationReceipt<PinRefreshFingerprint>? = null,
        isCurrent: () -> Boolean = { true },
    ): Boolean =
        synchronized(UserEventNotificationGroup.mutationLock) {
            if (!isCurrent()) return@synchronized false
            val pinned = platform.shortcuts().filter { it.isPinned && pinCapability(it)?.accountRef == accountRef }
            if (pinned.isEmpty()) return@synchronized true
            val heads = runCatching { ChatUpgradeResources(context).entries(accountRef) }.getOrDefault(emptyMap())
            val revoked = mutableListOf<String>()
            val prepared =
                pinned.mapNotNull { original ->
                    val capability = checkNotNull(pinCapability(original))
                    val presentation = presentations.forPinnedId(heads, capability.groupIdHex)
                    if (!tokens.isValid(capability)) {
                        revoked += original.id
                        BuiltPin(genericNotificationShortcut(context, original))
                    } else if (presentation == null && shortcutPreviewAllowed(context, original)) {
                        null
                    } else if (presentation == null) {
                        BuiltPin(genericNotificationShortcut(context, original))
                    } else {
                        runCatching {
                            build(capability, presentation.title, null, presentation.avatar, presentation, original)
                        }.getOrElse { BuiltPin(genericNotificationShortcut(context, original)) }
                    }
                }
            if (!isCurrent()) return@synchronized false
            if (prepared.isEmpty()) {
                platform.disable(revoked)
                return@synchronized true
            }
            val fingerprint = pinRefreshFingerprint(receipt, pinned, revoked, prepared)
            if (receipt?.matches(fingerprint) == true) return@synchronized true
            receipt?.forget()
            val shortcuts = prepared.map { it.shortcut }
            val written = runCatching { platform.update(shortcuts) }.getOrDefault(false)
            val updated = written || platform.updateGeneric(context, shortcuts, isCurrent)
            platform.disable(revoked)
            if (written) receipt?.record(fingerprint)
            updated
        }

    /** Revoke pending requests before consulting inventory, which cannot yet contain an unapproved launcher request. */
    fun removeGroup(
        accountRef: String,
        groupIdHex: String,
    ) = synchronized(UserEventNotificationGroup.mutationLock) {
        tokens.revokeGroup(accountRef, groupIdHex)
        removeRevokedGroup(accountRef, groupIdHex)
    }

    /**
     * Replaces the group's shortcut labels with the generic app label without disabling or removing them,
     * so a pending channel cleanup retry cannot have its linked channel soft-deleted with a private name.
     */
    fun relabelGroup(
        accountRef: String,
        groupIdHex: String,
    ) = synchronized(UserEventNotificationGroup.mutationLock) {
        val old = platform.groupShortcuts(accountRef, groupIdHex)
        if (old.isNotEmpty()) platform.update(old.map { genericNotificationShortcut(context, it) })
    }

    /** Platform-only cleanup; the caller must already hold the durable account/group revocation fence. */
    fun removeRevokedGroup(
        accountRef: String,
        groupIdHex: String,
    ) = synchronized(UserEventNotificationGroup.mutationLock) {
        val old = platform.groupShortcuts(accountRef, groupIdHex)
        if (old.isEmpty() && conversationShortcutId(accountRef, groupIdHex) == null) return@synchronized
        val redacted =
            old.isEmpty() ||
                runCatching {
                    platform.update(old.map { genericNotificationShortcut(context, it) })
                }.getOrDefault(false)
        // A pinned shortcut keeps its label on the launcher after disablement, so it is disabled only once redacted.
        platform.disable(old.filter { redacted || !it.isPinned }.map { it.id })
        check(redacted) { "Pinned shortcut labels were not replaced" }
    }

    /**
     * Builds privacy-checked labels and cached pixels only; it never acquires media or includes message text. It also
     * returns the decoded picture its icon was drawn from, none when the icon is generic or retained.
     */
    @Suppress("LongParameterList") // Initial requests and updates share the same privacy-checked builder.
    private fun build(
        capability: PinnedConversationCapability,
        title: String,
        avatarUrl: String?,
        avatar: Bitmap?,
        presentation: PinnedConversationPresentation?,
        original: ShortcutInfoCompat? = null,
    ): BuiltPin {
        val privacy = NotificationPreviewPreferences.capture(context)
        val label =
            if (privacy.allowed) {
                context.emojiPlainText(title.trim()).ifBlank { context.getString(R.string.app_name) }
            } else {
                context.getString(R.string.app_name)
            }
        val picture =
            if (privacy.allowed) {
                currentPicture(presentation, avatar, avatarUrl)
            } else {
                PinnedConversationPicture(null)
            }
        val platformId = original?.id ?: capability.shortcutId
        val retainedIdentity =
            original
                ?.extras
                ?.getString(PICTURE_IDENTITY)
                ?.takeIf {
                    privacy.allowed && it in picture.missingIdentities && shortcutPreviewAllowed(context, original)
                }
        val resolvedIcon =
            if (retainedIdentity != null) {
                ResolvedPinIcon(icon = null, identity = retainedIdentity, drawnPicture = null)
            } else {
                resolvePinIcon(context, privacy.allowed, label, platformId, picture)
            }
        val extras =
            checkNotNull(conversationShortcutAccountExtras(capability.accountRef)).apply {
                stampShortcutPreview(privacy, this)
                putBoolean(NotificationPreviewPreferences.EXTRA_HIDDEN, !privacy.allowed)
                if (resolvedIcon.identity != null) putString(PICTURE_IDENTITY, resolvedIcon.identity)
            }
        val shortcut =
            ShortcutInfoCompat
                .Builder(context, platformId)
                .setShortLabel(label.take(MAX_LABEL_LENGTH))
                .setLongLabel(label)
                // Android preserves its existing icon when an update omits that property.
                .apply { if (resolvedIcon.icon != null) setIcon(resolvedIcon.icon) }
                .setIntent(PinnedConversationNavigation.intent(context, capability))
                .setLongLived(true)
                .setExtras(extras)
                .build()
        presentation?.contact?.let { stampContactPictureShortcut(shortcut, it, conversationIcon = true) }
        // The source pixels, not their bounded copy, which is a new bitmap on every build.
        return BuiltPin(shortcut, resolvedIcon.drawnPicture)
    }

    /** Evaluate live selection only at the final privacy-checked write; legacy callers supply pixels directly. */
    private fun currentPicture(
        presentation: PinnedConversationPresentation?,
        avatar: Bitmap?,
        avatarUrl: String?,
    ): PinnedConversationPicture =
        presentation?.currentPicture?.invoke()
            ?: PinnedConversationPicture(
                if (presentation?.currentAvatar != null) {
                    presentation.currentAvatar.invoke()
                } else {
                    avatar ?: AvatarImageLoader.peekBitmap(avatarUrl)
                },
            )

    /** Bound platform icon bytes without acquiring media or mutating the source bitmap. */
    internal fun boundedPinnedAvatar(bitmap: Bitmap): Bitmap? {
        val software =
            dev.ipf.whitenoise.android.media.DisplayBitmaps
                .ensureSoftware(bitmap) ?: return null
        val edge = maxOf(software.width, software.height)
        return if (edge <= MAX_ICON_EDGE) {
            software
        } else {
            val scale = MAX_ICON_EDGE.toFloat() / edge
            var handedOff = false
            try {
                val scaled =
                    Bitmap.createScaledBitmap(
                        software,
                        (software.width * scale).toInt().coerceAtLeast(1),
                        (software.height * scale).toInt().coerceAtLeast(1),
                        true,
                    )
                if (software !== bitmap && scaled !== software) software.recycle()
                handedOff = true
                scaled
            } finally {
                if (!handedOff && software !== bitmap) software.recycle()
            }
        }
    }

    /** Recognizes app-owned launcher entries by their stored pin action and matching shortcut ID. */
    private fun pinCapability(shortcut: ShortcutInfoCompat): PinnedConversationCapability? =
        PinnedConversationNavigation.launcherInventoryCapability(shortcut.intent, shortcut.id, context)

    private companion object {
        const val PICTURE_IDENTITY = "dev.ipf.whitenoise.PINNED_PICTURE_IDENTITY"
        const val MAX_LABEL_LENGTH = 24
        const val MAX_ICON_EDGE = 192
    }
}

/** Receives only the app-created explicit success callback; denial produces no callback or persisted pin state. */
class PinnedConversationPinReceiver : BroadcastReceiver() {
    /** Scrubs approval off-main, then bounds optional native lookup to the broadcast lifetime. */
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        if (intent.action != PinnedConversationNavigation.ACTION_PINNED) return
        val capability = PinnedConversationNavigation.capability(intent, context) ?: return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                withTimeoutOrNull(APPROVAL_REFRESH_TIMEOUT_MS) {
                    runCatchingCancellable {
                        if (PinnedConversationShortcuts(context).approved(capability)) {
                            val appState = (context.applicationContext as? WhiteNoiseApplication)?.initializedAppState()
                            withContext(Dispatchers.Main.immediate) {
                                appState?.refreshApprovedPinnedShortcut(capability)
                            }
                        }
                    }
                }
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        const val APPROVAL_REFRESH_TIMEOUT_MS = 2_000L
    }
}

/**
 * Builds and writes generic presentations of [prepared] only after Android rejected them, rechecking that this refresh
 * is still current once they are built, so a refresh superseded meanwhile writes nothing.
 */
private fun PinnedShortcutPlatform.updateGeneric(
    context: Context,
    prepared: List<ShortcutInfoCompat>,
    isCurrent: () -> Boolean,
): Boolean =
    isCurrent() &&
        prepared
            .map { genericNotificationShortcut(context, it) }
            .let { generic -> isCurrent() && runCatching { update(generic) }.getOrDefault(false) }

/** What one broad pin refresh wrote: each pin's id and enabled state, the revoked pins, and the shortcuts written. */
internal data class PinRefreshFingerprint(
    val pins: List<Pair<String, Boolean>>,
    val revoked: List<String>,
    val shortcuts: List<ShortcutFingerprint>,
)

/** A pin shortcut ready to write and the decoded picture its icon was drawn from, if any. */
private class BuiltPin(
    val shortcut: ShortcutInfoCompat,
    val picture: Bitmap? = null,
)

/** Resolved shortcut icon, picture identity, and source bitmap drawn for a pinned shortcut build. */
private class ResolvedPinIcon(
    val icon: IconCompat?,
    val identity: String?,
    val drawnPicture: Bitmap?,
)

/** Resolves the shortcut icon, picture identity, and drawn source bitmap without stamping undrawn avatars. */
private fun PinnedConversationShortcuts.resolvePinIcon(
    context: Context,
    privacyAllowed: Boolean,
    label: String,
    platformId: String,
    picture: PinnedConversationPicture,
): ResolvedPinIcon {
    if (!privacyAllowed) {
        return ResolvedPinIcon(
            icon = IconCompat.createWithResource(context, R.drawable.ic_conversation_shortcut_mark),
            identity = picture.identity,
            drawnPicture = null,
        )
    }
    val bounded = picture.bitmap?.let(::boundedPinnedAvatar)
    return ResolvedPinIcon(
        icon = notificationConversationIcon(label, platformId, bounded),
        identity = picture.identity.takeIf { bounded != null || picture.bitmap == null },
        drawnPicture = picture.bitmap.takeIf { bounded != null },
    )
}

/** What a broad refresh is about to write to [pinned], built only when the caller keeps a [receipt]. */
private fun pinRefreshFingerprint(
    receipt: ShortcutPublicationReceipt<PinRefreshFingerprint>?,
    pinned: List<ShortcutInfoCompat>,
    revoked: List<String>,
    prepared: List<BuiltPin>,
): PinRefreshFingerprint? {
    if (receipt == null) return null
    return PinRefreshFingerprint(
        pinned.map { it.id to it.isEnabled },
        revoked.toList(),
        prepared.map { shortcutFingerprint(it.shortcut, it.picture) },
    )
}

/** Matches either a post-migration keyed pin ID or a pre-upgrade legacy unkeyed pin ID. */
private fun ShortcutInfoCompat.matchesCapability(
    context: Context,
    capability: PinnedConversationCapability,
): Boolean = id == capability.keyedShortcutIdOrNull(context) || id == capability.legacyShortcutId

/** Finds an existing enabled pin for [capability], matching both keyed and pre-upgrade legacy IDs. */
private fun PinnedShortcutPlatform.findEnabledPin(
    context: Context,
    capability: PinnedConversationCapability,
): ShortcutInfoCompat? =
    shortcuts().firstOrNull {
        it.matchesCapability(context, capability) && it.isPinned && it.isEnabled
    }

/** The group's channel, reaction, Direct Share, and pinned shortcuts (both legacy and keyed) on the platform. */
private fun PinnedShortcutPlatform.groupShortcuts(
    accountRef: String,
    groupIdHex: String,
): List<ShortcutInfoCompat> {
    val baseId = conversationShortcutId(accountRef, groupIdHex) ?: return emptyList()
    val keyedBaseId = keyedConversationShortcutId(accountRef, groupIdHex)
    val directShareId = directShareConversationShortcutId(accountRef, groupIdHex)
    val reactionId = reactionConversationShortcutId(accountRef, groupIdHex)
    return shortcuts().filter { shortcut ->
        val id = shortcut.id
        id == baseId ||
            id == reactionId ||
            id == directShareId ||
            id.startsWith("$baseId-pin-") ||
            (keyedBaseId != null && (id == keyedBaseId || id.startsWith("$keyedBaseId-pin-")))
    }
}

/** Never change the authority on the installed intent. Only the displayed presentation follows its head. */
private fun Map<String, PinnedConversationPresentation>.forPinnedId(
    heads: Map<String, String>,
    id: String,
): PinnedConversationPresentation? = get(heads[id] ?: id) ?: get(id)

/** Read existing launcher destinations for reconciliation without issuing new credentials. */
internal fun Context.pinnedGroupIds(): Map<String, List<String>> =
    synchronized(UserEventNotificationGroup.mutationLock) {
        val tokens = PinnedConversationTokens.create(this)
        AndroidPinnedShortcutPlatform(this)
            .shortcuts()
            .filter { it.isPinned }
            .mapNotNull { PinnedConversationNavigation.launcherInventoryCapability(it.intent, it.id, this) }
            .filter(tokens::isValid)
            .groupBy({ it.accountRef }, { it.groupIdHex })
    }
