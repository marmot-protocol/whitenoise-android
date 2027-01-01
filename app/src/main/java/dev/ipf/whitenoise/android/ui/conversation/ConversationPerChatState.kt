package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Rect
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The state of `ConversationScreen` that starts over with another chat.
 *
 * The screen remembers it as one object: each separate `remember` adds code to that composable, and ART does not
 * compile a method above 10,000 code units.
 */
internal class ConversationPerChatState {
    val openAddMemberOnDetails = mutableStateOf(false)
    val openMembersOnDetails = mutableStateOf(false)
    val textSelectionMessageId = mutableStateOf<String?>(null)
    val textSelectionBubbleBounds = mutableStateOf<Rect?>(null)
    val composerFocus = FocusRequester()
    val composerFocused = mutableStateOf(false)
    val composerDismissInProgress = mutableStateOf(false)
    val composerAutoFocusConsumed = mutableStateOf(false)
    val imeTransitionBookmark = mutableStateOf<ConversationScrollBookmark?>(null)
    val suppressNextImeOpenReanchor = AtomicBoolean(false)
}
