package dev.ipf.whitenoise.android.ui.conversation.nostr

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import dev.ipf.whitenoise.android.ui.WebLinkConfirmation

/** A `nostr:` event reference waiting for the reader to confirm handing it to another app. */
@Stable
internal class NostrEventExternalOpen {
    var pending by mutableStateOf<String?>(null)
        private set

    fun request(authoredReference: String) {
        pending = nostrEventUri(authoredReference)
    }

    fun clear() {
        pending = null
    }
}

/**
 * The reference came from a message, and the app that handles `nostr:` may contact relays the sender chose, so the
 * reader sees the exact URI and confirms before it leaves White Noise. Shows the confirmation while one is pending.
 */
@Composable
internal fun rememberNostrEventExternalOpen(): NostrEventExternalOpen {
    val state = remember { NostrEventExternalOpen() }
    val context = LocalContext.current
    state.pending?.let { uri ->
        WebLinkConfirmation(
            url = uri,
            onDismiss = state::clear,
            onConfirm = {
                state.clear()
                openNostrEvent(context, uri)
            },
            showWholeDestination = true,
        )
    }
    return state
}

/** Normalizes a parser-authored reference for copy and external-open actions. */
internal fun nostrEventUri(authoredReference: String): String =
    if (authoredReference.startsWith("nostr:", ignoreCase = true)) authoredReference else "nostr:$authoredReference"

/** Sends an event reference to an installed browsable Nostr handler without failing the in-app reader. */
private fun openNostrEvent(
    context: Context,
    eventUri: String,
) {
    runCatching {
        context.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(eventUri))
                .addCategory(Intent.CATEGORY_BROWSABLE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
}
