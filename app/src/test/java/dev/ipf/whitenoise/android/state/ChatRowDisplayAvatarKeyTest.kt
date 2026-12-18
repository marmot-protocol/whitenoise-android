package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AvatarAcquisitionStateFfi
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.marmotkit.AvatarAvailabilityFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ConversationPresentationFfi
import dev.ipf.marmotkit.PresentationResolutionFfi
import dev.ipf.marmotkit.PresentationSourceFfi
import dev.ipf.marmotkit.PresentationTextFfi
import dev.ipf.marmotkit.SelectedAvatarFfi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which chat rows keep a display copy on disk, and under which write rule. */
class ChatRowDisplayAvatarKeyTest {
    /** A direct chat showing the peer's picture keeps a copy too, written only once its pixels are known still. */
    @Test
    fun aDirectChatKeepsAStillOnlyCopyOfThePeersPicture() {
        val item = item(ChatConversationKindFfi.DIRECT, PresentationSourceFfi.PEER_PROFILE)

        val key = checkNotNull(item.displayAvatarKey(ACCOUNT, ASSET))

        assertTrue(key.stillOnly)
        assertEquals(GROUP.lowercase(), key.groupIdHex)
        assertEquals("the same entry a group picture of this asset would use", key.copy(stillOnly = false), plainKey())
    }

    /** A group's own picture keeps its copy whether or not it animates, as before. */
    @Test
    fun aGroupsOwnPictureKeepsAnUnrestrictedCopy() {
        val item = item(ChatConversationKindFfi.GROUP, PresentationSourceFfi.GROUP)

        assertFalse(checkNotNull(item.displayAvatarKey(ACCOUNT, ASSET)).stillOnly)
    }

    private fun item(
        kind: ChatConversationKindFfi,
        source: PresentationSourceFfi,
    ): ChatListItem =
        chatListItemFromProjection(
            notificationChatListRow().copy(groupIdHex = GROUP, conversationKind = kind),
            ConversationPresentationFfi(
                title = PresentationTextFfi.Literal("Chat"),
                avatar = SelectedAvatarFfi.RemoteImage("https://example.invalid/picture.png", "picture"),
                titleSource = source,
                avatarSource = source,
                peerId = if (kind == ChatConversationKindFfi.DIRECT) PEER else null,
                resolution = PresentationResolutionFfi.CACHED,
            ),
            ASSET,
        )

    private fun plainKey() = checkNotNull(durableDisplayAvatarKey(ACCOUNT, GROUP, ASSET))

    private companion object {
        const val ACCOUNT = "owner"
        val GROUP = "D1".repeat(16)
        val PEER = "aa".repeat(32)
        val ASSET =
            AvatarAssetFfi(
                "picture-target",
                "stored-picture",
                AvatarAvailabilityFfi.READY,
                AvatarAcquisitionStateFfi.IDLE,
                1uL,
                1_024uL,
            )
    }
}
