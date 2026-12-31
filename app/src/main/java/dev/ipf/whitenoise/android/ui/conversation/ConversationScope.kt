@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ProvidedValue
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.state.ChatPictures
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationNoticeDestination
import dev.ipf.whitenoise.android.ui.common.LocalPicturePermission
import dev.ipf.whitenoise.android.ui.common.LocalTopNoticeScope
import dev.ipf.whitenoise.android.ui.common.conversationAgentMarks
import dev.ipf.whitenoise.android.ui.profile.LocalAccountWideChats

/**
 * What an open conversation gives everything drawn inside it, including the group details and modals it opens: the
 * slot its own banners render in, MDK's history-import state for [groupIdHex] of [accountRef], the agents marked in
 * that account, the permission its pictures ask before a download that had to wait, and the complete chat list while it
 * is an invitation. [extra] carries whatever else the caller provides to the same subtree.
 */
@Composable
internal fun ConversationScope(
    controller: ConversationController,
    accountRef: String,
    groupIdHex: String,
    vararg extra: ProvidedValue<*>,
    content: @Composable () -> Unit,
) {
    val appState = controller.appState
    val pictures =
        remember(controller, accountRef, groupIdHex) { ChatPictures(appState, accountRef, groupIdHex, controller) }
    // Someone who opens a conversation expects replies, so this is a moment to ask for notifications (#4278).
    LaunchedEffect(accountRef, groupIdHex) { appState.noteNotificationMoment() }
    CompositionLocalProvider(
        LocalTopNoticeScope provides ConversationNoticeDestination(accountRef, groupIdHex),
        LocalPicturePermission provides pictures,
        LocalAccountWideChats provides rememberInviteChatList(controller),
        LocalChatHistoryImport provides rememberChatHistoryImport(appState, accountRef, groupIdHex),
        *conversationAgentMarks(appState, accountRef),
        *extra,
        content = content,
    )
}
