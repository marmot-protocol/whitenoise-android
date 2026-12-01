package dev.ipf.whitenoise.android.notifications

import android.app.Notification
import android.content.Intent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import dev.ipf.whitenoise.android.core.PersonalInviteLink
import dev.ipf.whitenoise.android.share.ShareRequest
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
     * and it survives process death, when Android may hand back an older launch intent instead (#4186). A personal
     * invitation is saved separately by [dev.ipf.whitenoise.android.ActivityProfileLinkState].
     */
    val pendingLink: String?
        get() =
            savedState.get<String>(PENDING_LINK_KEY)?.takeIf {
                savedState.get<Long>(PENDING_LINK_GENERATION_KEY) == routeGeneration
            }

    /** Records a newer route that bypasses [route] (a sign-in alert, a profile chooser or an update tap) or a link. */
    override fun supersede() {
        routeGeneration += 1
        savedState[ROUTE_GENERATION_KEY] = routeGeneration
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
            savedState[PENDING_LINK_KEY] = dataString.takeUnless(PersonalInviteLink::isInviteUrl)
            savedState[PENDING_LINK_GENERATION_KEY] = routeGeneration
        }
        return routeInboundIntent(parsedTarget, parsedShare, dataString, current).also { routing ->
            target = routing.notificationTarget
            requestId = routing.notificationRequestId
        }
    }
}

private const val MAX_REMOTE_DRAFT_CHARS = 65_536

private const val ROUTE_GENERATION_KEY = "inbound_route_generation"

private const val PENDING_LINK_KEY = "inbound_pending_link"

private const val PENDING_LINK_GENERATION_KEY = "inbound_pending_link_generation"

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
