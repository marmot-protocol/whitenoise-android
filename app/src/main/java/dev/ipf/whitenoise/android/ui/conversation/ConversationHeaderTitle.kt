package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.conversationHeaderTitle
import dev.ipf.whitenoise.android.core.selectedChatPresentationTitle
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.chatMemberNameCached
import dev.ipf.whitenoise.android.state.pendingTitle
import dev.ipf.whitenoise.android.state.windowTitleReplaced

/**
 * The title the header shows now. MDK prepares it inside the live window, and the app's own projection stands in
 * until the first replacement arrives or when the seam has no window. A DM peer's private nickname is
 * Android-owned and outranks both, per [conversationHeaderTitle] (#2766). A name the user just saved comes first
 * until MDK confirms it. A window title it replaced stays hidden behind the projection after that (#5937).
 */
internal fun conversationLiveHeaderTitle(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    copy: GroupTitleCopy,
): String =
    controller.pendingTitle(copy)
        ?: conversationHeaderTitle(
            dmPeerAccountIdHex = controller.dmNicknamePeerAccount,
            contactNickname = appState::contactNickname,
            preparedTitle =
                selectedChatPresentationTitle(controller.window.header?.selected, copy)
                    .takeUnless { controller.windowTitleReplaced },
            projectedTitle = { headerProjectedTitle(appState, controller, copy) },
        )

/**
 * The app's own title projection for the header. A cold or cross-account notification open can render
 * before the window title, where the projection would say "Unknown" for a direct message. The title stays
 * blank until the first roster load settles, and while the known peer has neither a cached name nor a
 * cached npub; a settled roster without a peer still reads "Unknown" (#5791).
 */
private fun headerProjectedTitle(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    copy: GroupTitleCopy,
): String {
    val loading = controller.memberRosterLoadTracker.awaitingFirstOutcome
    val title = controller.title(if (loading) copy.copy(unknownTitle = "") else copy)
    val peer = controller.dmNicknamePeerAccount ?: return title
    val unresolved = appState.profiles.chatMemberNameCached(peer) == null && appState.npubForDisplay(peer).isEmpty()
    return if (unresolved) "" else title
}
