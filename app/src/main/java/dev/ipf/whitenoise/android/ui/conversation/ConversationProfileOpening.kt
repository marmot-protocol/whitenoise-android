package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ProvidedValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.openingProfile
import dev.ipf.whitenoise.android.ui.InAppLinkHandler
import dev.ipf.whitenoise.android.ui.LocalInAppLinkHandler

/**
 * Opens a profile as part of the conversation being drawn, for content without a controller of its own, such as the
 * reaction list and a text attachment. Outside a conversation it only runs the opening.
 */
internal val LocalProfileOpening = staticCompositionLocalOf<(() -> Unit) -> Unit> { { open -> open() } }

/** Ties the profiles that [controller]'s messages open to its invitation, including profile links in their text. */
@Composable
internal fun profileOpeningLocals(controller: ConversationController): Array<ProvidedValue<*>> {
    val links = LocalInAppLinkHandler.current
    return remember(controller, links) {
        val opening: (() -> Unit) -> Unit = controller::openingProfile
        val conversationLinks =
            links?.let { root -> InAppLinkHandler({ link -> opening { root.open(link) } }, root.chatTitle) }
        arrayOf(LocalProfileOpening provides opening, LocalInAppLinkHandler provides conversationLinks)
    }
}
