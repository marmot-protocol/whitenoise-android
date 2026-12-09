package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppBlobEndpointFfi
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListMessageDeliveryStateFfi
import dev.ipf.marmotkit.ChatListMessagePreviewFfi
import dev.ipf.marmotkit.ChatListRowActionsFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.whitenoise.android.core.EMPTY_MARKDOWN_DOCUMENT
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * Compose skips a row only when the new projection compares equal to the one
 * already composed. `ChatsController.recompute()` rebuilds every row on every
 * engine update, so a projection that is not value-equal to its predecessor
 * recomposes the whole visible list even when nothing about the row changed.
 *
 * MDK's Markdown AST carries a `ByteArray`, and a UniFFI data class compares
 * an array by identity, so allocating a fresh empty document per projection
 * silently broke that equality. These tests pin the property rather than the
 * implementation detail: two projections of identical inputs must be equal.
 */
class ChatListProjectionEqualityTest {
    /**
     * The reason [EMPTY_MARKDOWN_DOCUMENT] is shared rather than rebuilt. A
     * Kotlin data class compares an array property by reference, so two empty
     * documents built separately are unequal. If this ever starts failing,
     * Kotlin (or the binding generator) changed the rule and the shared
     * instance is no longer load-bearing for equality.
     */
    @Test
    fun separatelyBuiltEmptyMarkdownDocumentsAreNotEqual() {
        val first = StateRecords.markdown()
        val second = StateRecords.markdown()
        assertNotEquals(first, second)
    }

    @Test
    fun repeatedProjectionOfAnUnchangedRowIsValueEqual() {
        val row = row(lastMessage = preview())
        val members = members()
        val first = project(row, members)
        val second = project(row, members)
        assertEquals(first, second)
        assertEquals(first.hashCode(), second.hashCode())
    }

    @Test
    fun repeatedProjectionWithoutALastMessageIsValueEqual() {
        val row = row(lastMessage = null)
        val members = members()
        assertEquals(project(row, members), project(row, members))
    }

    @Test
    fun repeatedProjectionOfAnUnchangedRowWithoutARosterIsValueEqual() {
        val row = row(lastMessage = preview())
        assertEquals(project(row, null), project(row, null))
    }

    /** Every native row capability survives equality-sensitive projection updates. */
    @Test
    fun projectionPreservesAllTenNativeRowCapabilities() {
        val actions =
            ChatListRowActionsFfi(
                canMarkRead = true,
                canMarkUnread = false,
                canPin = true,
                canUnpin = false,
                canMute = true,
                canUnmute = false,
                canArchive = true,
                canRestore = false,
                canStartLeave = true,
                canDeleteLocal = false,
            )
        val item =
            chatListItemFromProjection(
                row = row(lastMessage = preview()),
                actions = actions,
                group = group(),
                activeAccountIdHex = ACTIVE_ACCOUNT,
                members = members(),
            )
        assertEquals(actions, item.actions)
    }

    private fun project(
        row: ChatListRowFfi,
        members: List<AppGroupMemberRecordFfi>?,
    ) = chatListItemFromProjection(row = row, group = group(), activeAccountIdHex = ACTIVE_ACCOUNT, members = members)

    private fun members(): List<AppGroupMemberRecordFfi> =
        listOf(
            AppGroupMemberRecordFfi(memberIdHex = ACTIVE_ACCOUNT, account = null, local = true),
            AppGroupMemberRecordFfi(memberIdHex = PEER_ACCOUNT, account = null, local = false),
        )

    /** Returns an immutable preview that isolates row equality from message-content changes. */
    private fun preview() =
        StateRecords.chatListPreview(
            messageIdHex = "b".repeat(64),
            sender = PEER_ACCOUNT,
            contentTokens = EMPTY_MARKDOWN_DOCUMENT,
            timelineAt = 1_700_000_000uL,
            deliveryState = ChatListMessageDeliveryStateFfi.DELIVERED,
        )

    private fun row(lastMessage: ChatListMessagePreviewFfi?) =
        StateRecords.chatListRow(
            groupIdHex = GROUP_ID,
            groupName = "Conversation",
            lastMessage = lastMessage,
            conversationCreatedAt = 1_699_999_000uL,
            activitySortAt = 1_700_000_000uL,
            updatedAt = 1_700_000_000uL,
            conversationKind = ChatConversationKindFfi.GROUP,
        )

    private fun group() =
        StateRecords.groupRecord(
            groupIdHex = GROUP_ID,
            endpoint = "endpoint",
            profilePresent = true,
            name = "Conversation",
            nostrGroupIdHex = "nostr-$GROUP_ID",
        )

    private fun encryptedMedia() =
        StateRecords.encryptedMedia(
            defaultBlobEndpoints =
                listOf(AppBlobEndpointFfi(locatorKind = "blossom-v1", baseUrl = "https://blossom.primal.net")),
        )

    private companion object {
        val GROUP_ID = "a".repeat(64)
        val ACTIVE_ACCOUNT = "c".repeat(64)
        val PEER_ACCOUNT = "d".repeat(64)
    }
}
