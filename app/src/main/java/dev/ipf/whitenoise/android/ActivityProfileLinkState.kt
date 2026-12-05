package dev.ipf.whitenoise.android

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.savedstate.SavedStateRegistry
import dev.ipf.whitenoise.android.core.PersonalInviteLink

/** Holds the current profile link and saves only still-pending, valid personal invitations. */
internal class ActivityProfileLinkState {
    private var link by mutableStateOf<PendingLink?>(null)
    val payload: String? get() = link?.payload
    val receivingAccount: String? get() = link?.receivingAccount

    fun attach(registry: SavedStateRegistry) {
        registry.consumeRestoredStateForKey(SAVED_STATE_KEY)?.let { saved ->
            val pending = saved.getString(PAYLOAD_KEY)?.takeIf(::isValidInvite)
            if (pending != null) link = PendingLink(pending, saved.getString(ACCOUNT_KEY))
        }
        registry.registerSavedStateProvider(SAVED_STATE_KEY) {
            Bundle().apply {
                link?.takeIf { isValidInvite(it.payload) }?.let { pendingLink ->
                    putString(PAYLOAD_KEY, pendingLink.payload)
                    putString(ACCOUNT_KEY, pendingLink.receivingAccount)
                }
            }
        }
    }

    fun replace(
        payload: String?,
        activeAccount: String?,
    ) {
        link =
            payload?.let {
                val receivingAccount = activeAccount.takeIf { PersonalInviteLink.isInviteUrl(payload) }
                PendingLink(payload, receivingAccount)
            }
    }

    fun handled(payload: String) {
        if (link?.payload == payload) link = null
    }

    private data class PendingLink(
        val payload: String,
        val receivingAccount: String?,
    )

    private companion object {
        const val SAVED_STATE_KEY = "activity_profile_link"
        const val PAYLOAD_KEY = "pending_personal_invite"
        const val ACCOUNT_KEY = "pending_personal_invite_account"

        fun isValidInvite(payload: String): Boolean = PersonalInviteLink.npub(payload) != null
    }
}

/**
 * The link an intent carries, as [MainActivity] routes it. [restoring] says the intent is the stored one a recreated
 * Activity got back, and [pendingLink] is the saved link that still waits to settle.
 */
internal class ProfileIntentData(
    raw: String?,
    restoring: Boolean,
    pendingLink: String? = null,
) {
    private val isPersonalInvite = raw?.let(PersonalInviteLink::isInviteUrl) == true
    private val hasLink = raw != null

    // Every link is one-shot. After recreation only saved pending state can represent it: the personal invitation, or
    // the pending link, never the stored or launch intent, which may hold a link that settled or that a newer route or
    // in-app link superseded and would discard a chooser restored since (#4186).
    val payload =
        when {
            restoring && isPersonalInvite -> null
            restoring -> pendingLink
            else -> raw
        }

    /** Whether to clear the stored intent after routing, so Activity recreation cannot replay a one-shot route. */
    fun isOneShot(
        hasNotification: Boolean,
        hasShare: Boolean,
    ): Boolean = hasNotification || hasShare || hasLink
}

/**
 * The intent an Activity routes on create: when it is recreated ([savedState] is non-null) with a saved [pendingLink]
 * that still waits to settle, that link as a fresh delivery, else the [stored] intent. After process death Android
 * hands back the task's launch intent, which may be an older link or notification tap that would otherwise replace
 * the newer link (#4186). A stored intent whose extras cannot be read is dropped ([readableInboundIntent]).
 */
internal fun restoredLaunchIntent(
    context: Context,
    stored: Intent?,
    pendingLink: String?,
    savedState: Bundle?,
): Intent? =
    pendingLink
        ?.takeIf { savedState != null }
        ?.let { Intent(Intent.ACTION_VIEW, Uri.parse(it), context, MainActivity::class.java) }
        ?: readableInboundIntent(stored)
