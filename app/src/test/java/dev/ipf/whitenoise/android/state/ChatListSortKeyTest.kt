package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppBlobEndpointFfi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * Covers [chatListItemSortKey]'s tie-break derivation directly plus the one
 * ordering property that depends on it inside [sortChatListItems]: the key
 * must track what the UI *shows* as the row title — projected title for named
 * groups, peer account for unnamed ones — and never the raw group hex, or the
 * sort drifts away from the rendered list.
 */
class ChatListSortKeyTest {
    @Test
    fun namedGroupKeysOnProjectedTitleOverRawGroupName() {
        val item = item("aaaa", "Raw Fallback Name", "Projected Title")
        assertEquals("projected title", chatListItemSortKey(item))
    }

    @Test
    fun namedGroupWithoutProjectionFallsBackToLowercasedRawName() {
        val item = item(groupId = "aaaa", groupName = "MiXeD Case Name")
        assertEquals("mixed case name", chatListItemSortKey(item))
    }

    @Test
    fun blankProjectedTitleFallsBackToRawGroupName() {
        val item = item("aaaa", "Real Name", "   ")
        assertEquals("real name", chatListItemSortKey(item))
    }

    @Test
    fun unnamedGroupKeysOnLowercasedPeerAccount() {
        val item = item("aaaa", "", otherMemberAccount = "PEER-Account-Hex")
        assertEquals("peer-account-hex", chatListItemSortKey(item))
    }

    @Test
    fun unnamedGroupWithoutPeerKeysOnMemberCountSentinel() {
        val item = item(groupId = "aaaa", groupName = "", memberCount = 5)
        assertEquals("~5", chatListItemSortKey(item))
    }

    @Test
    fun whitespaceOnlyGroupNameRoutesThroughTheUnnamedPath() {
        // Mirrors the display-title gating: a whitespace-only name is not a
        // named group, so the key must come from the peer account, not the
        // blank name (which would collapse every such group onto one key).
        val item = item("aaaa", "   ", otherMemberAccount = "peer")
        assertEquals("peer", chatListItemSortKey(item))
    }

    @Test
    fun theSortKeyAndSanitizedTitleAreComputedOncePerRow() {
        // The comparator asks its last key for both operands of every tied
        // comparison, so an unmemoized key costs O(n log n) sanitizations per
        // rebuild. Identity is the deterministic way to assert the value is
        // computed once: a recomputing getter would return a fresh String.
        val item = item(groupId = "aaaa", groupName = "MiXeD Case Name")
        assertSame(item.sanitizedNamedTitle, item.sanitizedNamedTitle)
        assertSame(item.sortTitleKey, item.sortTitleKey)
        assertSame(item.sortTitleKey, chatListItemSortKey(item))
    }

    @Test
    fun theFoldedGroupIdIsComputedOncePerRow() {
        val item = item(groupId = "AAAA", groupName = "Name")
        assertSame(item.foldedId, item.foldedId)
        assertEquals("aaaa", item.foldedId)
    }

    @Test
    fun hostileNamedTitleIsSanitizedInTheSortKey() {
        // #980: the sort key must track the *sanitized* title the row renders,
        // so a bidi-override-laden name sorts by its visible form.
        val item = item("aaaa", "\u202EEvil\u202C Group")
        assertEquals("evil group", chatListItemSortKey(item))
    }

    @Test
    fun zeroWidthOnlyGroupNameRoutesThroughTheUnnamedPath() {
        // A name that sanitization strips entirely renders via the unnamed
        // projection, so the key must come from the peer account too.
        val item = item("aaaa", "\u200B\u200E\uFEFF", otherMemberAccount = "peer")
        assertEquals("peer", chatListItemSortKey(item))
    }

    @Test
    fun zeroWidthOnlyProjectedTitleFallsBackToSanitizedRawName() {
        // A stale projected title that sanitizes away must not demote the row
        // to the unnamed path when the raw group name is still displayable —
        // chatListItemDisplayTitle recovers from the raw name, and the sort
        // key must track what the row renders.
        val item = item("aaaa", "Real Name", "\u200B\u200E\uFEFF")
        assertEquals("real name", chatListItemSortKey(item))
    }

    @Test
    fun groupHexNeverLeaksIntoTheSortKey() {
        val named = item(groupId = "feedface", groupName = "Named")
        val unnamedWithPeer = item(groupId = "feedface", groupName = "", otherMemberAccount = "peer")
        val unnamedNoPeer = item(groupId = "feedface", groupName = "", memberCount = 3)
        listOf(named, unnamedWithPeer, unnamedNoPeer).forEach { item ->
            assertFalse("sort key must not contain the group hex", chatListItemSortKey(item).contains("feedface"))
        }
    }

    @Test
    fun equalTimestampsTieBreakCaseInsensitivelyByTitle() {
        val beta = item(groupId = "0000-first-by-hex", groupName = "beta", latestAt = 100uL)
        val alpha = item(groupId = "ffff-last-by-hex", groupName = "Alpha", latestAt = 100uL)
        val sorted = sortChatListItems(listOf(beta, alpha))
        assertEquals(listOf("ffff-last-by-hex", "0000-first-by-hex"), sorted.map { it.id })
    }

    @Test
    fun allPrunedUnreadChatUsesDurableActivityTimestamp() {
        val item = item("pruned-unread", "Pruned", projectedActivitySortAt = 120uL, projectedUpdatedAt = 900uL)
        assertEquals(120uL, item.latestAt)
    }

    @Test
    fun emptyConversationFallsBackToItsCreationTimestamp() {
        val item =
            item(
                groupId = "fresh-empty",
                groupName = "Fresh",
                projectedActivitySortAt = 0uL,
                projectedConversationCreatedAt = 250uL,
                projectedUpdatedAt = 900uL,
            )
        assertEquals(250uL, item.latestAt)
    }

    @Test
    fun projectionRebuildTimeIsTheFinalProjectedFallback() {
        val item = item("legacy-row", "Legacy", projectedActivitySortAt = 0uL, projectedUpdatedAt = 900uL)
        assertEquals(900uL, item.latestAt)
    }

    // ---- helpers ------------------------------------------------------------

    private fun item(
        groupId: String,
        groupName: String,
        projectedTitle: String? = null,
        projectedActivitySortAt: ULong? = null,
        projectedConversationCreatedAt: ULong = 0uL,
        projectedUpdatedAt: ULong = 0uL,
        otherMemberAccount: String? = null,
        memberCount: Int = 0,
        latestAt: ULong? = null,
    ): ChatListItem =
        ChatListItem(
            group = group(groupId, groupName),
            latest = latestAt?.let { message(groupId, it) },
            otherMemberAccount = otherMemberAccount,
            memberCount = memberCount,
            memberSnapshot = null,
            projection =
                if (projectedTitle != null || projectedActivitySortAt != null) {
                    row(
                        groupId = groupId,
                        groupName = groupName,
                        title = projectedTitle.orEmpty(),
                        activitySortAt = projectedActivitySortAt ?: 0uL,
                        conversationCreatedAt = projectedConversationCreatedAt,
                        updatedAt = projectedUpdatedAt,
                    )
                } else {
                    null
                },
        )

    private fun row(
        groupId: String,
        groupName: String,
        title: String,
        activitySortAt: ULong = 0uL,
        conversationCreatedAt: ULong = 0uL,
        updatedAt: ULong = 0uL,
    ) = StateRecords.chatListRow(
        groupIdHex = groupId,
        title = title,
        groupName = groupName,
        conversationCreatedAt = conversationCreatedAt,
        activitySortAt = activitySortAt,
        updatedAt = updatedAt,
    )

    private fun group(
        id: String,
        name: String,
    ) = StateRecords.groupRecord(groupIdHex = id, endpoint = "endpoint-$id", name = name, nostrGroupIdHex = "nostr-$id")

    /** A received "hello" message in [groupId] recorded at [recordedAt]. */
    private fun message(
        groupId: String,
        recordedAt: ULong,
    ) = dev.ipf.marmotkit.AppMessageRecordFfi(
        invalidated = false,
        messageIdHex = "message-$groupId",
        direction = "received",
        groupIdHex = groupId,
        sender = "sender",
        plaintext = "hello",
        contentTokens =
            dev.ipf.marmotkit.MarkdownDocumentFfi(
                truncated = false,
                blocks = emptyList(),
                blankLinesBefore = ByteArray(0),
            ),
        kind = 9uL,
        tags = emptyList(),
        sourceEpoch = null,
        retentionSeconds = null,
        retentionExpiresAt = null,
        recordedAt = recordedAt,
        receivedAt = recordedAt,
        sticker = null,
    )

    private fun encryptedMedia() =
        StateRecords.encryptedMedia(
            defaultBlobEndpoints = listOf(AppBlobEndpointFfi(locatorKind = "blossom-v1", baseUrl = "https://blossom.primal.net")),
        )
}
