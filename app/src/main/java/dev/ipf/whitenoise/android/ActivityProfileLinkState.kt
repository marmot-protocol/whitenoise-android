package dev.ipf.whitenoise.android

import android.os.Bundle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.savedstate.SavedStateRegistry
import dev.ipf.whitenoise.android.core.ChatLink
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
 * Activity got back, and [linkDeliveryPending] whether that stored link still waits to settle.
 */
internal class ProfileIntentData(
    raw: String?,
    restoring: Boolean,
    linkDeliveryPending: Boolean = false,
) {
    private val isPersonalInvite = raw?.let(PersonalInviteLink::isInviteUrl) == true

    // A recreated Activity replays its stored chat link only while that delivery is still pending, so a link that
    // settled or that a newer route or in-app link superseded stays consumed. New deliveries never restore (#4186).
    private val isConsumedChatLink = restoring && !linkDeliveryPending && ChatLink.isChatLink(raw)

    // After recreation only saved pending state can represent the original personal invitation.
    val payload = raw.takeUnless { (isPersonalInvite && restoring) || isConsumedChatLink }

    /** Whether to clear the stored intent after routing, so Activity recreation cannot replay a one-shot route. */
    fun isOneShot(
        hasNotification: Boolean,
        hasShare: Boolean,
    ): Boolean = hasNotification || hasShare || isPersonalInvite || isConsumedChatLink
}
