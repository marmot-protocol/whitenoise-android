package dev.ipf.whitenoise.android.notifications

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.service.notification.StatusBarNotification
import androidx.annotation.VisibleForTesting
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import dev.ipf.whitenoise.android.share.ShareRequest
import dev.ipf.whitenoise.android.state.NotificationOpenPriorityCoordinator
import dev.ipf.whitenoise.android.ui.decodeEmojiImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import java.security.MessageDigest
import java.util.Base64

/** Transient SystemUI handoff; never place its plaintext in saved-instance state or diagnostics. */
data class NotificationReplyDraft(
    val id: String,
    val text: String,
) {
    /** Diagnostic interpolation must never expose unsent message text. */
    override fun toString(): String = "NotificationReplyDraft(redacted)"
}

/** Accept bounded message-only input once; Android's task-history replay is not a new delivery. */
internal fun notificationReplyDraftFrom(
    intent: Intent,
    kind: NotificationTargetKind,
    signature: String,
): NotificationReplyDraft? =
    if (kind == NotificationTargetKind.MESSAGE && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) {
        intent
            .getStringExtra(Notification.EXTRA_REMOTE_INPUT_DRAFT)
            ?.takeIf { it.isNotBlank() && it.length <= MAX_REMOTE_DRAFT_CHARS }
            ?.let { NotificationReplyDraft(notificationDraftReceiptId(signature, it), it) }
    } else {
        null
    }

/** Identical deliveries of one signed card share a receipt; a new card or changed text is a separate intake. */
private fun notificationDraftReceiptId(
    signature: String,
    text: String,
): String {
    val input = "${signature.length}:$signature${text.length}:$text".toByteArray(Charsets.UTF_8)
    val digest = MessageDigest.getInstance("SHA-256").digest(input)
    return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
}

/**
 * The generation every chat link takes when it is accepted and checks before it applies its result, so the newest
 * route or link wins (#4186).
 */
interface InboundRouteGenerations {
    /** Advances for every accepted route or link. */
    val routeGeneration: Long

    /** The generation the pending inbound link was delivered under. Each delivery, even of the same link, is new. */
    val linkRequestId: Long

    /** Records a newer route or link: one that bypasses intent routing, or a chat link tapped inside the app. */
    fun supersede()

    /**
     * Marks [link] settled when it is still the pending inbound link: it opened, showed its notice, chooser or profile,
     * or a newer route dropped it.
     */
    fun settleLink(link: String)
}

/** Retains an accepted tap through unlock and Activity recreation without serializing its text. */
class NotificationInboundState(
    private val savedState: SavedStateHandle = SavedStateHandle(),
) : ViewModel(),
    InboundRouteGenerations {
    var target by mutableStateOf<NotificationTarget?>(null)
    var requestId by mutableLongStateOf(0L)

    /**
     * Advances for every routed intent and accepted link. It is saved with the Activity, so a chooser restored after
     * process death still matches the generation it was offered under.
     */
    override var routeGeneration by mutableLongStateOf(savedState[ROUTE_GENERATION_KEY] ?: 0L)
        private set

    override var linkRequestId by mutableLongStateOf(0L)
        private set

    /**
     * The link a recreated Activity routes again: the last link accepted, while it is still the newest route and has
     * not settled. It is saved with the generation it was accepted under, so a newer route or in-app link retires it,
     * and it survives process death, when Android may hand back an older launch intent instead (#4186).
     */
    val pendingLink: String?
        get() =
            savedState.get<String>(PENDING_LINK_KEY)?.takeIf {
                savedState.get<Long>(PENDING_LINK_GENERATION_KEY) == routeGeneration
            }

    /** The unfinished notification delivered after launch, while it still owns the latest route. */
    internal val pendingNotificationTap: NotificationTarget?
        get() =
            savedState
                .get<Bundle>(PENDING_NOTIFICATION_KEY)
                ?.takeIf { it.getLong(NOTIFICATION_GENERATION_KEY, -1L) == routeGeneration }
                ?.let {
                    NotificationNavigation.parseTargetExtras(
                        it.getString(NOTIFICATION_ACCOUNT_KEY),
                        it.getString(NOTIFICATION_GROUP_KEY),
                        it.getString(NOTIFICATION_MESSAGE_KEY),
                        it.getString(NOTIFICATION_KIND_KEY),
                    )
                }

    /** Saves only the accepted destination. Reply drafts and launcher capabilities stay in memory. */
    internal fun rememberPendingNotificationTap(target: NotificationTarget) {
        if (target.shortcutCapability != null) return
        savedState[PENDING_NOTIFICATION_KEY] =
            Bundle().apply {
                putLong(NOTIFICATION_GENERATION_KEY, routeGeneration)
                putString(NOTIFICATION_ACCOUNT_KEY, target.accountRef)
                putString(NOTIFICATION_GROUP_KEY, target.groupIdHex)
                putString(NOTIFICATION_MESSAGE_KEY, target.messageIdHex)
                putString(NOTIFICATION_KIND_KEY, target.kind.name)
            }
    }

    /** Retires the live and saved target when the shell acknowledges the current request. */
    internal fun settleNotificationTap(
        handledTarget: NotificationTarget,
        handledRequestId: Long,
    ): Boolean {
        if (!inboundNotificationHandledMatchesCurrent(target, requestId, handledTarget, handledRequestId)) return false
        target = null
        savedState.remove<Bundle>(PENDING_NOTIFICATION_KEY)
        return true
    }

    /** Records a newer route that bypasses [route] (a sign-in alert, a profile chooser or an update tap) or a link. */
    override fun supersede() {
        routeGeneration += 1
        savedState[ROUTE_GENERATION_KEY] = routeGeneration
        savedState.remove<Bundle>(PENDING_NOTIFICATION_KEY)
    }

    /**
     * Records a route that bypasses [route] (a sign-in alert, profile chooser, update tap or held pinned-shortcut tap;
     * a held tap is the newest route, so older ones yield) and retires an unacknowledged tap's open priority with it.
     */
    internal fun supersedeTap(priority: NotificationOpenPriorityCoordinator) {
        val pendingTap = target?.let { requestId }
        supersede()
        priority.supersedeTap(pendingTap)
    }

    /** Forgets [link] if it is the pending link, so a recreated Activity does not route the settled link again. */
    override fun settleLink(link: String) {
        if (savedState.get<String>(PENDING_LINK_KEY) != link) return
        savedState.remove<String>(PENDING_LINK_KEY)
        savedState.remove<Long>(PENDING_LINK_GENERATION_KEY)
    }

    /** Merges a parsed inbound route into the pending routes, keeping the notification half here. */
    fun route(
        parsedTarget: NotificationTarget?,
        parsedShare: ShareRequest?,
        dataString: String?,
        profilePayload: String?,
        shareRequest: ShareRequest?,
    ): InboundIntentRouting {
        val current = InboundIntentRouting(target, profilePayload, shareRequest, requestId)
        if (parsedTarget != null || parsedShare != null || dataString != null) supersede()
        if (parsedTarget == null && parsedShare == null && dataString != null) {
            linkRequestId = routeGeneration
            savedState[PENDING_LINK_KEY] = dataString
            savedState[PENDING_LINK_GENERATION_KEY] = routeGeneration
        }
        val replacesTap = parsedTarget == null && (parsedShare != null || dataString != null)
        val supersededTap = target?.let { requestId }?.takeIf { replacesTap }
        val routed = routeInboundIntent(parsedTarget, parsedShare, dataString, current)
        return routed.copy(supersededTap = supersededTap).also { routing ->
            target = routing.notificationTarget
            requestId = routing.notificationRequestId
        }
    }
}

private const val MAX_REMOTE_DRAFT_CHARS = 65_536

private const val ROUTE_GENERATION_KEY = "inbound_route_generation"

private const val PENDING_LINK_KEY = "inbound_pending_link"

private const val PENDING_LINK_GENERATION_KEY = "inbound_pending_link_generation"

private const val PENDING_NOTIFICATION_KEY = "inbound_pending_notification"
private const val NOTIFICATION_GENERATION_KEY = "generation"
private const val NOTIFICATION_ACCOUNT_KEY = "account"
private const val NOTIFICATION_GROUP_KEY = "group"
private const val NOTIFICATION_MESSAGE_KEY = "message"
private const val NOTIFICATION_KIND_KEY = "kind"

internal const val NOTIFICATION_BOUND_ROUTE_QUERY = "bound"

/** Stable card identity; the mutable fill-in cannot change its signed destination. */
internal fun NotificationNavigation.applyBoundToIntent(
    intent: Intent,
    target: NotificationTarget,
    notificationKey: String,
    signature: String,
) {
    applyToIntent(intent, target, notificationKey, signature)
    intent.data =
        intent.data
            ?.buildUpon()
            ?.appendQueryParameter(NOTIFICATION_BOUND_ROUTE_QUERY, "1")
            ?.build()
}

/**
 * Real-time waits while a replied card is restored or dismissed. Production never changes them, and the goAsync
 * budget is always computed from the constants. A worker test shortens them instead of sleeping on every reply.
 */
internal object NotificationReplyDismissTiming {
    /** The pause between looks for a replied card that is not in the active set yet. */
    @Volatile
    @set:VisibleForTesting
    var retryDelayMillis: Long = REPLY_DISMISS_RETRY_DELAY_MS

    /** How long a re-posted replied card is left for the system to clear its direct-reply extension. */
    @Volatile
    @set:VisibleForTesting
    var settleMillis: Long = REPLY_DISMISS_SETTLE_MS
}

/**
 * Optional artwork must honor the text notification deadline, including blocking IPC waits. The decoding
 * worker serves only [domain].
 */
internal suspend fun decodeNotificationEmojiInterruptibly(
    bytes: ByteArray,
    domain: dev.ipf.whitenoise.android.media.MediaTrustDomain =
        dev.ipf.whitenoise.android.media.MediaTrustDomain.Unique,
): Bitmap? {
    var decoded: Bitmap? = null
    var handedOff = false
    return try {
        val result =
            runInterruptible(Dispatchers.IO) {
                decodeEmojiImage(bytes, domain)?.asAndroidBitmap().also { decoded = it }
            }
        currentCoroutineContext().ensureActive()
        handedOff = true
        result
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: OutOfMemoryError) {
        null
    } finally {
        if (!handedOff) decoded?.recycle()
    }
}

/** Scrubs live OS cards only; never reconstructs a dismissed card or changes channel settings. */
internal suspend fun redactActiveNotificationPreviews(context: Context): Boolean {
    val redactor = NotificationPreviewRedactor(context)
    return redactor.redact()
}

@SuppressLint("MissingPermission")
internal class NotificationPreviewRedactor(
    private val context: Context,
    private val pacer: NotificationPostPacer = NotificationPostPacer.shared,
    private val read: (NotificationManager) -> Array<StatusBarNotification> = { it.activeNotifications },
    private val post: (NotificationManagerCompat, String?, Int, Notification) -> Unit = { manager, tag, id, card ->
        manager.notify(tag, id, card)
    },
    private val cancel: (NotificationManagerCompat, String?, Int) -> Unit = { manager, tag, id ->
        manager.cancel(tag, id)
    },
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) {
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val compat = NotificationManagerCompat.from(context)
    private val attempts = mutableMapOf<String, Int>()
    private var succeeded = true

    /** Waits for bounded asynchronous tray visibility, including writes accepted before the toggle. */
    suspend fun redact(): Boolean {
        synchronized(UserEventNotificationGroup.mutationLock) {
            // Name-only mode keeps conversation identities; only message text leaves the tray.
            if (!nameOnly()) {
                if (!redactNotificationShortcuts(context)) succeeded = false
                if (!redactNotificationChannelNames(context)) succeeded = false
            }
        }
        val settling =
            synchronized(UserEventNotificationGroup.mutationLock) {
                NotificationGroupWriteVisibility.remainingMillis(context)
            }
        if (settling > 0) sleep(settling)
        var confirmed = false
        repeat(RECHECKS) {
            if (!confirmed) {
                val cards = runCatching { read(checkNotNull(manager)) }.getOrNull()
                if (cards != null) {
                    val privateCards = cards.filter(::isPrivateCard)
                    confirmed = privateCards.isEmpty()
                    privateCards.forEach { scrub(it) }
                }
                if (!confirmed) sleep(RECHECK_DELAY_MS)
            }
        }
        return confirmed && succeeded
    }

    private fun nameOnly(): Boolean {
        val token = NotificationPreviewPreferences.capture(context)
        return token.allowed && !token.messageText
    }

    /** In name-only mode a card prepared under the current revision already carries no message text. */
    private fun isPrivateCard(card: StatusBarNotification): Boolean =
        UserEventNotificationGroup.isChildCandidate(card) &&
            !card.notification.extras.getBoolean(NotificationPreviewPreferences.EXTRA_HIDDEN) &&
            !(nameOnly() && NotificationPreviewPreferences.canRetainPreview(context, card.notification))

    /** A fresh OS read inside both mutation gates prevents resurrecting a dismissed/replaced card. */
    private suspend fun scrub(candidate: StatusBarNotification) {
        pacer.awaitSlot()
        ConversationCardPostSynchronizer.withLock(
            candidate.tag.orEmpty(),
            candidate.id,
            ConversationCardOp.REFRESH_CONTACT_NAME,
        ) {
            NotificationGroupReconciler.mutate(context) {
                val live =
                    runCatching {
                        read(checkNotNull(manager)).firstOrNull {
                            it.tag == candidate.tag && it.id == candidate.id
                        }
                    }.getOrElse {
                        succeeded = false
                        null
                    }
                if (live != null && isPrivateCard(live)) writeHidden(live)
            }
        }
    }

    private fun writeHidden(live: StatusBarNotification) {
        val generation = live.notification.extras.getString(UserEventNotificationGroup.EXTRA_GENERATION)
        val pending = ConversationCardPostedRegistry.latestGeneration(live.tag.orEmpty(), live.id)
        if (NotificationCardGenerations.isDismissed(generation)) return
        // Wait briefly for an accepted write, then fail closed if Android never makes it visible.
        // Never overwrite a newer queued card with this older snapshot.
        if (pending != null && pending != generation) {
            val key = "${live.key}:$generation"
            val skipped = attempts.getOrDefault(key, 0)
            attempts[key] = skipped + 1
            if (skipped >= REWRITE_ATTEMPTS) cancelVisible(live)
        } else {
            writeForGeneration(live, generation)
        }
    }

    private fun writeForGeneration(
        live: StatusBarNotification,
        generation: String?,
    ) {
        val key = "${live.key}:$generation"
        val attempt = attempts.getOrDefault(key, 0)
        attempts[key] = attempt + 1
        if (attempt >= REWRITE_ATTEMPTS) {
            cancelVisible(live)
        } else {
            val hidden = notificationWithoutPreview(context, live.notification, silent = true)
            hidden.extras.putLong(
                UserEventNotificationGroup.EXTRA_LEGACY_POST_TIME,
                UserEventNotificationGroup.dismissalTime(live),
            )
            try {
                post(compat, live.tag, live.id, hidden)
                NotificationGroupWriteVisibility.childWritten(context)
            } catch (_: RuntimeException) {
                succeeded = false
                // Cancel on the next paced attempt, with another fresh generation check.
                attempts[key] = REWRITE_ATTEMPTS
            }
        }
    }

    private fun cancelVisible(live: StatusBarNotification) {
        succeeded = false
        runCatching { cancel(compat, live.tag, live.id) }.onFailure { succeeded = false }
    }

    companion object {
        private const val RECHECKS = 5
        private const val REWRITE_ATTEMPTS = 2
        private const val RECHECK_DELAY_MS = 200L
    }
}
