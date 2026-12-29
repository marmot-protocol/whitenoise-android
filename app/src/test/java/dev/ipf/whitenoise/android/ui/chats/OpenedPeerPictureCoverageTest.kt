package dev.ipf.whitenoise.android.ui.chats

import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.mainSource
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Invariant gate (#6567): an opened DM peer profile picture is reused consistently across Chats,
 * the DM conversation header, and conversation details/edit while failing closed for blocked accounts,
 * withheld invites/left chats, private contact overrides and non-missing durable assets.
 */
class OpenedPeerPictureCoverageTest {
    /** Chat rows, DM header, and details/edit all wire the shared opened-peer fallback. */
    @Test
    fun allDirectChatAvatarSurfacesReuseOpenedPeerPicture() {
        val rowBody = mainSource("ui/chats/ChatRowAvatar.kt").functionBody("ChatListItemAvatar")
        assertTrue(
            "ChatListItemAvatar must pass openedPeerPicture into GroupAvatar",
            rowBody.contains("openedPeerPicture =") && rowBody.contains("appState.openedPeerPicture("),
        )

        val topBarBody = mainSource("ui/conversation/ConversationTopBar.kt").functionBody("ConversationTopBar")
        assertTrue(
            "ConversationTopBar must pass openedHeaderPeerPicture into GroupAvatar",
            topBarBody.contains("openedPeerPicture =") && topBarBody.contains("appState.openedHeaderPeerPicture("),
        )

        val detailsBody = mainSource("ui/common/GroupAvatar.kt").functionBody("rememberConversationGroupAvatar")
        assertTrue(
            "rememberConversationGroupAvatar must fall back via withOpenedConversationPeerPicture",
            detailsBody.contains("withOpenedConversationPeerPicture("),
        )
    }

    /** Reuse applies to any missing non-blocked acquisition state, not only HELD_FOR_POLICY. */
    @Test
    fun openedPeerPictureAllowsNonBlockedMissingAcquisitionsAndFailsClosedOnGuards() {
        val source = mainSource("ui/chats/OpenedPeerPicture.kt")
        val reuseBody = source.functionBody("allowsOpenedPeerReuse")
        assertTrue(
            "allowsOpenedPeerReuse must require MISSING availability",
            reuseBody.contains("AvatarAvailabilityFfi.MISSING"),
        )
        assertTrue(
            "allowsOpenedPeerReuse must exclude HELD_FOR_BLOCKED_ACCOUNT",
            reuseBody.contains("acquisition != AvatarAcquisitionStateFfi.HELD_FOR_BLOCKED_ACCOUNT"),
        )
        assertFalse(
            "allowsOpenedPeerReuse must not restrict reuse exclusively to HELD_FOR_POLICY",
            reuseBody.contains("== AvatarAcquisitionStateFfi.HELD_FOR_POLICY"),
        )

        val eligibleBody = source.functionBody("eligiblePeer")
        assertTrue(
            "eligiblePeer must fail closed on disallowed fetch, overrides, withheld or owned pictures, and non-DMs",
            eligibleBody.contains("!allowRemoteFetch") &&
                eligibleBody.contains("hasPrivateOverride") &&
                eligibleBody.contains("group.withholdsPictures") &&
                eligibleBody.contains("!isDm") &&
                eligibleBody.contains("groupHasOwnPicture"),
        )
        assertTrue(
            "ChatListItem openedPeerPicture must use chatListAvatarFetchEligibility for unconfirmed invite joins",
            source.contains("chatListAvatarFetchEligibility(item, viewer).allowConversationRemoteFetch"),
        )

        val lookupBody = source.functionBody("openedPeerPicture")
        val chatPicturesCheck = "ChatPictures(this, viewer, surface.group.groupIdHex, surface.page).isWithheld()"
        assertTrue(
            "openedPeerPicture must recheck blocks, live ChatPictures.isWithheld(), and peek without fetching",
            lookupBody.contains("runtimeMirrors.blocks.isBlockedOrUnresolved(viewer, peer)") &&
                lookupBody.contains(chatPicturesCheck) &&
                lookupBody.contains("AvatarImageLoader.peek(url)"),
        )
    }
}
