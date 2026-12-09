package dev.ipf.whitenoise.android.state

import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.marmotkit.AppBlobEndpointFfi
import dev.ipf.marmotkit.MessageTagFfi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatListSortingTest {
    /** Verifies pins lead in manual order, then invites, then recency. */
    @Test
    fun pinnedChatsRideAboveRecencyInEngineManualOrder() {
        val pinnedSecond = item("pinned-second", latestAt = 9_000uL, pinned = true, pinnedPosition = 1u)
        val pinnedFirst = item("pinned-first", latestAt = 100uL, pinned = true, pinnedPosition = 0u)
        val recent = item("recent", latestAt = 50_000uL)
        val invited = item("invited", latestAt = 10uL, pending = true)
        val sorted = sortChatListItems(listOf(recent, pinnedSecond, pinnedFirst, invited))
        // The pinned block leads in the engine's manual order regardless of
        // recency, pending invites head the unpinned rows, the rest keep the
        // recency chain.
        assertEquals(listOf("pinned-first", "pinned-second", "invited", "recent"), sorted.map { it.id })
    }

    /** Verifies every input order of pins, several invites and ordinary rows keeps the pinned prefix intact. */
    @Test
    fun incomingInvitesNeverSplitThePinnedSectionInAnyInputOrder() {
        val rows =
            listOf(
                item("pin0", latestAt = 1uL, pinned = true, pinnedPosition = 0u),
                item("pin1", latestAt = 2uL, pinned = true, pinnedPosition = 1u),
                item("invite-new", latestAt = 90uL, pending = true),
                item("invite-old", latestAt = 80uL, pending = true),
                item("ordinary", latestAt = 99uL),
            )
        permutations(rows).forEach { input ->
            assertEquals(
                "input ${input.map { it.id }}",
                listOf("pin0", "pin1", "invite-new", "invite-old", "ordinary"),
                sortChatListItems(input).map { it.id },
            )
        }
    }

    /** Verifies a pinned invite follows its saved pin position instead of jumping ahead of earlier pins. */
    @Test
    fun aPinnedInviteKeepsItsSavedPinPosition() {
        val sorted =
            sortChatListItems(
                listOf(
                    item("pinned-invite", latestAt = 90uL, pending = true, pinned = true, pinnedPosition = 1u),
                    item("pin0", latestAt = 1uL, pinned = true, pinnedPosition = 0u),
                    item("invite", latestAt = 5uL, pending = true),
                ),
            )
        assertEquals(listOf("pin0", "pinned-invite", "invite"), sorted.map { it.id })
    }

    /** Verifies invites still lead an unpinned list and all-pinned lists keep manual order. */
    @Test
    fun invitesLeadWithoutPinsAndAllPinnedListsKeepManualOrder() {
        val withoutPins =
            sortChatListItems(listOf(item("ordinary", latestAt = 99uL), item("invite", latestAt = 1uL, pending = true)))
        val allPinned =
            sortChatListItems(
                listOf(
                    item("pin1", latestAt = 99uL, pinned = true, pinnedPosition = 1u),
                    item("pin0", latestAt = 1uL, pinned = true, pinnedPosition = 0u),
                ),
            )
        assertEquals(listOf("invite", "ordinary"), withoutPins.map { it.id })
        assertEquals(listOf("pin0", "pin1"), allPinned.map { it.id })
    }

    /** Every ordering of [items], so a sort can be checked against all input orders. */
    private fun <T> permutations(items: List<T>): List<List<T>> =
        if (items.size <= 1) {
            listOf(items)
        } else {
            items.flatMapIndexed { index, head ->
                permutations(items.filterIndexed { other, _ -> other != index }).map { listOf(head) + it }
            }
        }

    @Test
    fun chatsWithoutMessagesSortAfterChatsWithMessages() {
        val withLatest = item("with-latest", latestAt = 25uL)
        val withoutLatest = item("without-latest", latestAt = null)
        val sorted = sortChatListItems(listOf(withoutLatest, withLatest))
        assertEquals(listOf("with-latest", "without-latest"), sorted.map { it.id })
    }

    @Test
    fun chatsWithoutMessagesCanSortBesideUnsignedLongMessageTimes() {
        val sorted =
            sortChatListItems(
                listOf(
                    item("no-message", latestAt = null),
                    item("newer", latestAt = ULong.MAX_VALUE),
                    item("older", latestAt = 1uL),
                ),
            )
        assertEquals(listOf("newer", "older", "no-message"), sorted.map { it.id })
    }

    @Test
    fun aNewerDraftRaisesAChatAboveOneWithAMoreRecentMessage() {
        val draftedIn = item("drafted-in", latestAt = 10uL)
        val recentMessage = item("recent-message", latestAt = 50uL)
        val sorted =
            sortChatListItems(listOf(recentMessage, draftedIn)) { item ->
                if (item.id == "drafted-in") 90uL else null
            }
        assertEquals(listOf("drafted-in", "recent-message"), sorted.map { it.id })
    }

    /** Verifies only the chat receiving a newer authoritative edit timestamp is promoted. */
    @Test
    fun authoritativeDraftEditMovesOnlyTheEditedChat() {
        val persistence =
            object : DraftPersistence {
                /** Supplies no persisted drafts to the ordering fixture. */
                override fun read(): Map<String, String> = emptyMap()

                /** Keeps persistence outside a test concerned only with in-memory ordering. */
                override fun write(
                    key: String,
                    value: String?,
                ) = Unit
            }
        val drafts = DraftStore(persistence) { 20L }
        val edited = item("edited", latestAt = 10uL)
        val other = item("other", latestAt = 50uL)
        drafts.set("account", edited.id, TextFieldValue("draft"))
        assertEquals(
            listOf("other", "edited"),
            sortChatListItems(listOf(edited, other)) { drafts.draftedAtSecondsFor("account", it.id) }.map { it.id },
        )
        drafts.applyAuthoritativeTimestamp("account", edited.id, draftedAtMs = 90_000)
        assertEquals(
            listOf("edited", "other"),
            sortChatListItems(listOf(edited, other)) { drafts.draftedAtSecondsFor("account", it.id) }.map { it.id },
        )
    }

    @Test
    fun aStaleDraftDoesNotOutrankAFresherMessage() {
        // The draft is older than the chat's own last message, so it must not
        // change the order — an incoming message stays ahead of an old draft.
        val chatWithOldDraft = item("old-draft", latestAt = 80uL)
        val freshMessage = item("fresh", latestAt = 60uL)
        val sorted =
            sortChatListItems(listOf(chatWithOldDraft, freshMessage)) { item ->
                if (item.id == "old-draft") 20uL else null
            }
        assertEquals(listOf("old-draft", "fresh"), sorted.map { it.id })
    }

    @Test
    fun aDraftInAMessagelessChatRaisesItAboveOlderConversations() {
        val draftedNewChat = item("new-drafted", latestAt = null)
        val olderChat = item("older", latestAt = 40uL)
        val sorted =
            sortChatListItems(listOf(olderChat, draftedNewChat)) { item ->
                if (item.id == "new-drafted") 99uL else null
            }
        assertEquals(listOf("new-drafted", "older"), sorted.map { it.id })
    }

    @Test
    fun noActivityTieFallsBackToStableTitleInsteadOfMaterializationSequence() {
        val alpha =
            item("alpha", latestAt = null, activitySequence = 1uL).copy(group = group("alpha").copy(name = "Alpha"))
        val zulu = item("zulu", latestAt = null, activitySequence = 2uL).copy(group = group("zulu").copy(name = "Zulu"))
        val sorted = sortChatListItems(listOf(zulu, alpha))
        assertEquals(listOf("alpha", "zulu"), sorted.map { it.id })
    }

    @Test
    fun sameSecondDraftTieFallsBackToTitleInsteadOfMessageActivitySequence() {
        val alpha =
            item("alpha", latestAt = 10uL, activitySequence = 1uL).copy(group = group("alpha").copy(name = "Alpha"))
        val zulu = item("zulu", latestAt = 20uL, activitySequence = 2uL).copy(group = group("zulu").copy(name = "Zulu"))
        val sorted = sortChatListItems(listOf(zulu, alpha)) { 90uL }
        assertEquals(listOf("alpha", "zulu"), sorted.map { it.id })
    }

    @Test
    fun draftAndMessageRecencyTieFallsBackToTitleInsteadOfMessageActivitySequence() {
        val alpha =
            item("alpha", latestAt = 10uL, activitySequence = 1uL).copy(group = group("alpha").copy(name = "Alpha"))
        val zulu = item("zulu", latestAt = 90uL, activitySequence = 2uL).copy(group = group("zulu").copy(name = "Zulu"))
        val sorted = sortChatListItems(listOf(zulu, alpha)) { item -> if (item.id == "alpha") 90uL else null }
        assertEquals(listOf("alpha", "zulu"), sorted.map { it.id })
    }

    @Test
    fun pendingInvitesSortBeforeExistingChats() {
        val sorted =
            sortChatListItems(
                listOf(item("active-chat", latestAt = 50uL), item("pending-invite", latestAt = null, pending = true)),
            )
        assertEquals(listOf("pending-invite", "active-chat"), sorted.map { it.id })
    }

    @Test
    fun unnamedGroupsSortByPeerAccountNotGroupHex() {
        // Two unnamed groups, identical latestAt → tie-break falls through to
        // the title key. The raw group hex must NOT be the key: a peer
        // account is always preferred when present so the sort tracks the
        // display title rather than the cosmetic group id ordering.
        val zeebra =
            ChatListItem(
                group = group("ffff-comes-first-by-hex"),
                latest = message(groupId = "ffff-comes-first-by-hex", recordedAt = 100uL),
                otherMemberAccount = "zeebra-account",
                memberCount = 2,
                memberSnapshot = null,
            )
        val alpha =
            ChatListItem(
                group = group("0000-comes-last-by-hex"),
                latest = message(groupId = "0000-comes-last-by-hex", recordedAt = 100uL),
                otherMemberAccount = "alpha-account",
                memberCount = 2,
                memberSnapshot = null,
            )
        val sorted = sortChatListItems(listOf(zeebra, alpha))
        assertEquals(listOf("0000-comes-last-by-hex", "ffff-comes-first-by-hex"), sorted.map { it.id })
    }

    @Test
    fun projectedChatListRowCarriesTitlePreviewTimestampAndUnreadState() {
        val item = chatListItemFromProjection(row("group-a", "Marmot Lab", "projected latest", 20uL, 3uL))
        assertEquals("Marmot Lab", item.projectedTitle)
        assertEquals("projected latest", item.projectedPreviewText(empty = "empty"))
        assertEquals(20uL, item.latestAt)
        assertEquals(3uL, item.unreadCount)
        assertTrue(item.hasUnread)
    }

    @Test
    fun freshlyCreatedChatWithNoMessagesSortsAboveOlderMessagedChats() {
        // A just-created DM/group has a projection (with `updatedAt` ≈ now) but
        // no last message yet. Its `latestAt` must fall back to `updatedAt` so
        // it sorts to the TOP of the chat list, matching the "most recent
        // activity" ordering, rather than collapsing to 0uL and landing at the
        // bottom (issue #321).
        val olderMessaged =
            chatListItemFromProjection(row("older-with-message", "Old Chat", "an old message", 100uL, 0uL))
        val freshlyCreated = chatListItemFromProjection(noMessageRow("fresh-no-message", "New DM", 200uL))
        assertEquals(200uL, freshlyCreated.latestAt)
        val sorted = sortChatListItems(listOf(olderMessaged, freshlyCreated))
        assertEquals(listOf("fresh-no-message", "older-with-message"), sorted.map { it.id })
    }

    @Test
    fun lastMessageTimestampStillWinsOverProjectionUpdatedAt() {
        // The `updatedAt` fallback must NOT override an existing chat's
        // last-message ordering: a chat with a message keeps sorting on the
        // message's timeline timestamp even when its projection `updatedAt`
        // (bumped by e.g. a read-state or avatar change) is more recent.
        val item = chatListItemFromProjection(row("messaged", "Messaged", "hello", 50uL, 0uL).copy(updatedAt = 9999uL))
        assertEquals(50uL, item.latestAt)
    }

    @Test
    fun allExpiredChatSortsByLastReadNotThePruneBumpedUpdatedAt() {
        // A disappearing-messages chat whose messages have all expired has no
        // last message, and the prune rebuilds its projection row with
        // `updatedAt` ≈ now. It must sort by its retained last-read timeline
        // position — where its last visible message sat — rather than jumping
        // to the top on the prune-bumped `updatedAt` (issue #849).
        val activeChat = chatListItemFromProjection(row("active", "Active", "recent", 100uL, 0uL))
        val allExpired = chatListItemFromProjection(noMessageRow("all-expired", "Expired", 999uL, 10uL))
        // latestAt keys on the read position (10), not the prune-bumped 999.
        assertEquals(10uL, allExpired.latestAt)
        val sorted = sortChatListItems(listOf(allExpired, activeChat))
        assertEquals(listOf("active", "all-expired"), sorted.map { it.id })
    }

    @Test
    fun durableActivityTimestampOutranksAFresherMessagePreview() {
        val pinnedByActivity = chatListItemFromProjection(row("durable", "Durable", "old message", 100uL, 0uL, 300uL))
        val fresherMessage = chatListItemFromProjection(row("fresher", "Fresher", "new message", 200uL, 0uL))
        assertEquals(100uL, pinnedByActivity.previewTimestamp)
        assertEquals(300uL, pinnedByActivity.latestAt)
        val sorted = sortChatListItems(listOf(fresherMessage, pinnedByActivity))
        assertEquals(listOf("durable", "fresher"), sorted.map { it.id })
    }

    @Test
    fun emptyHistoryChatSortsByConversationCreationOverProjectionRebuild() {
        val messaged =
            chatListItemFromProjection(
                row(groupId = "messaged", title = "Messaged", preview = "hi", latestAt = 200uL, unreadCount = 0uL),
            )
        val emptyHistory =
            chatListItemFromProjection(
                noMessageRow(groupId = "empty", title = "Empty", updatedAt = 50uL, conversationCreatedAt = 250uL),
            )
        assertEquals(250uL, emptyHistory.latestAt)
        val sorted = sortChatListItems(listOf(messaged, emptyHistory))
        assertEquals(listOf("empty", "messaged"), sorted.map { it.id })
    }

    @Test
    fun rollbackOptimisticChatListPreviewRestoresPreviousRowWhenTempMessageStillOwnsPreview() {
        val previous = row(groupId = "chat", title = "Chat", preview = "real latest", latestAt = 10uL, unreadCount = 0uL)
        val optimistic =
            previous.copy(
                lastMessage = preview(messageId = "temp-1", plaintext = "failed draft", latestAt = 20uL),
                updatedAt = 20uL,
            )
        assertEquals(
            previous,
            rollbackOptimisticChatListPreview(
                current = optimistic,
                previous = previous,
                optimisticMessageIdHex = "temp-1",
            ),
        )
    }

    @Test
    fun rollbackOptimisticChatListPreviewKeepsCurrentRowWhenAuthoritativePreviewArrived() {
        val previous = row(groupId = "chat", title = "Chat", preview = "real latest", latestAt = 10uL, unreadCount = 0uL)
        val authoritative =
            previous.copy(
                lastMessage = preview(messageId = "real-2", plaintext = "new real latest", latestAt = 30uL),
                updatedAt = 30uL,
            )
        assertEquals(
            authoritative,
            rollbackOptimisticChatListPreview(
                current = authoritative,
                previous = previous,
                optimisticMessageIdHex = "temp-1",
            ),
        )
    }

    private fun item(
        id: String,
        latestAt: ULong?,
        pending: Boolean = false,
        pinned: Boolean = false,
        pinnedPosition: UInt? = null,
        activitySequence: ULong = 0uL,
    ): ChatListItem =
        ChatListItem(
            group = group(id, pending = pending),
            latest = latestAt?.let { message(groupId = id, recordedAt = it) },
            otherMemberAccount = null,
            memberCount = 0,
            memberSnapshot = null,
            projection =
                if (pinned) {
                    row(id, id, "", latestAt ?: 0uL, 0uL).copy(pinned = true, pinnedPosition = pinnedPosition)
                } else {
                    null
                },
            activitySequence = activitySequence,
        )

    /** Constructs a sortable row while keeping preview and action capabilities deterministic. */
    private fun row(
        groupId: String,
        title: String,
        preview: String,
        latestAt: ULong,
        unreadCount: ULong,
        activitySortAt: ULong = 0uL,
    ) = StateRecords.chatListRow(
        groupIdHex = groupId,
        title = title,
        lastMessage =
            StateRecords.chatListPreview(
                messageIdHex = "message-$groupId",
                senderDisplayName = "Sender",
                plaintext = preview,
                timelineAt = latestAt,
            ),
        unreadCount = unreadCount,
        hasUnread = unreadCount > 0uL,
        firstUnreadMessageIdHex = "message-$groupId",
        activitySortAt = activitySortAt,
        updatedAt = latestAt,
    )

    /** Builds a chat-list message preview with the given id, text and timeline timestamp. */
    private fun preview(
        messageId: String,
        plaintext: String,
        latestAt: ULong,
    ) = StateRecords.chatListPreview(
        messageIdHex = messageId,
        senderDisplayName = "Sender",
        plaintext = plaintext,
        timelineAt = latestAt,
    )

    private fun noMessageRow(
        groupId: String,
        title: String,
        updatedAt: ULong,
        lastReadTimelineAt: ULong? = null,
        conversationCreatedAt: ULong = 0uL,
    ) = StateRecords.chatListRow(
        groupIdHex = groupId,
        title = title,
        lastReadTimelineAt = lastReadTimelineAt,
        conversationCreatedAt = conversationCreatedAt,
        updatedAt = updatedAt,
    )

    private fun group(
        id: String,
        pending: Boolean = false,
    ) = StateRecords.groupRecord(
        groupIdHex = id,
        endpoint = "endpoint-$id",
        nostrGroupIdHex = "nostr-$id",
        pendingConfirmation = pending,
    )

    private fun encryptedMedia() =
        StateRecords.encryptedMedia(
            defaultBlobEndpoints = listOf(AppBlobEndpointFfi(locatorKind = "blossom-v1", baseUrl = "https://blossom.primal.net")),
        )

    /** Builds a received message in the given group recorded at the given time. */
    private fun message(
        groupId: String,
        recordedAt: ULong,
        plaintext: String = "hello",
        tags: List<MessageTagFfi> = emptyList(),
    ) = StateRecords.messageRecord(
        messageIdHex = "message-$groupId",
        groupIdHex = groupId,
        plaintext = plaintext,
        tags = tags,
        recordedAt = recordedAt,
        receivedAt = recordedAt,
    )
}
