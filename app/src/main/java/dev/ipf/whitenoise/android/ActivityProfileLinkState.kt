package dev.ipf.whitenoise.android

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Holds the Activity's current profile or chat link until it settles. */
internal class ActivityProfileLinkState {
    var payload by mutableStateOf<String?>(null)
        private set

    fun replace(payload: String?) {
        this.payload = payload
    }

    fun handled(payload: String) {
        if (this.payload == payload) this.payload = null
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
    private val hasLink = raw != null

    // Every link is one-shot. After recreation only the saved pending link can represent it, never the stored or launch
    // intent, which may hold a link that settled or that a newer route or in-app link superseded and would discard a
    // chooser restored since (#4186).
    val payload = if (restoring) pendingLink else raw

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
