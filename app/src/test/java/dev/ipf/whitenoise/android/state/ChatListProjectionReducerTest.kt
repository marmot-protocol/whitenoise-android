package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.ChatListAvatarFfi
import dev.ipf.marmotkit.ChatListMessagePreviewFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure output-contract tests for [chatListItemFromProjection] and chat-list preview Markdown helpers. */
class ChatListProjectionReducerTest {
    @Test
    fun synthesizesLatestRecordFromLastMessagePreview() {
        val item =
            chatListItemFromProjection(
                row("g1", "Marmot Lab", preview = preview("m-99", "peer-pubkey", "the latest line", 9uL, 42uL)),
            )
        val latest = requireNotNull(item.latest) { "a row with a lastMessage must synthesize a latest record" }
        assertEquals("m-99", latest.messageIdHex)
        assertEquals("received", latest.direction)
        assertEquals("g1", latest.groupIdHex)
        assertEquals("peer-pubkey", latest.sender)
        assertEquals("the latest line", latest.plaintext)
        assertEquals(9uL, latest.kind)
        assertEquals(42uL, latest.recordedAt)
        assertEquals(42uL, latest.receivedAt)
    }

    @Test
    fun synthesizedLatestCarriesEmptyContentTokensNotTheRowPreviewTokens() {
        val item =
            chatListItemFromProjection(row("g1", "Marmot Lab", preview = preview(plaintext = "**bold** preview")))
        val latest = requireNotNull(item.latest)
        assertTrue("synthesized latest must have empty contentTokens", latest.contentTokens.blocks.isEmpty())
        assertEquals(emptyList<Any>(), latest.tags)
    }

    @Test
    fun latestIsNullWhenTheRowHasNoLastMessage() {
        val item = chatListItemFromProjection(row("fresh", "New DM", preview = null, updatedAt = 7uL))
        assertNull("a row with no lastMessage must not synthesize a latest record", item.latest)
    }

    @Test
    fun rowGroupNameOverridesBaseGroupNameWhenPresent() {
        val item =
            chatListItemFromProjection(
                row("g1", "ignored title", groupName = "Renamed In Row"),
                group = group("Stale Base Name"),
            )
        assertEquals("Renamed In Row", item.group.name)
    }

    @Test
    fun blankRowGroupNameFallsBackToBaseGroupName() {
        val item =
            chatListItemFromProjection(
                row("g1", "ignored title", groupName = ""),
                group = group("Stable Base Name"),
            )
        assertEquals("Stable Base Name", item.group.name)
    }

    @Test
    fun archivedAndPendingConfirmationProjectFromTheRowOntoTheDisplayGroup() {
        val item =
            chatListItemFromProjection(
                row("g1", "Invite", "Invite", archived = true, pendingConfirmation = true),
                group = group("Invite", archived = false, pendingConfirmation = false),
            )
        assertTrue(item.group.archived)
        assertTrue(item.group.pendingConfirmation)
    }

    @Test
    fun conflictingInviteSnapshotsRequireCanonicalConfirmation() {
        listOf(true, false).forEach { rowPending ->
            val item =
                chatListItemFromProjection(
                    row("g1", "Chat", pendingConfirmation = rowPending),
                    group = group("Chat", pendingConfirmation = !rowPending),
                )
            assertTrue(item.inviteConfirmationUnresolved)
        }
        val unresolved = chatListItemFromProjection(row("g1", "Invite", pendingConfirmation = true))
        assertTrue(unresolved.inviteConfirmationUnresolved)
        assertFalse(chatListItemFromProjection(row("g1", "Chat"), group = group("Chat")).inviteConfirmationUnresolved)
    }

    @Test
    fun avatarProjectionOverridesAStaleGroupRecord() {
        val item =
            chatListItemFromProjection(
                row("g1", "Image group", avatarUrl = null, imageHashHex = "ab".repeat(32)),
                group =
                    group("Image group").copy(
                        avatarUrl = "https://example.com/stale.jpg",
                        avatarDim = "100x100",
                        avatarThumbhash = "stale",
                        imageHashHex = null,
                    ),
            )
        assertNull(item.group.avatarUrl)
        assertNull(item.group.avatarDim)
        assertNull(item.group.avatarThumbhash)
        assertEquals("ab".repeat(32), item.group.imageHashHex)
    }

    @Test
    fun terminalSelfMembershipInEitherSnapshotVoidsAStalePendingInvite() {
        val pairs =
            listOf(
                SelfMembershipFfi.REMOVED to SelfMembershipFfi.MEMBER,
                SelfMembershipFfi.MEMBER to SelfMembershipFfi.REMOVED,
                SelfMembershipFfi.LEFT to SelfMembershipFfi.MEMBER,
                SelfMembershipFfi.MEMBER to SelfMembershipFfi.LEFT,
            )
        pairs.forEach { (rowMembership, groupMembership) ->
            val item =
                chatListItemFromProjection(
                    row =
                        row("removed-before-open", "Stale invite", pendingConfirmation = true).copy(
                            selfMembership = rowMembership,
                        ),
                    group =
                        group("Stale invite", "removed-before-open", pendingConfirmation = true).copy(
                            selfMembership = groupMembership,
                        ),
                )
            assertFalse(item.group.pendingConfirmation)
            assertEquals(rowMembership.takeIf { it.isNonMember() } ?: groupMembership, item.group.selfMembership)
            val seed = conversationMembershipSeed(item.group, initialMemberSnapshot = null, activeAccountIdHex = "self")
            assertTrue(seed.membersVerified)
            assertFalse(seed.seededSelfMember)
        }
    }

    @Test
    fun postOpenTerminalUpdatesVoidTheInviteAndCannotBeOverwrittenByStaleSnapshots() {
        listOf(SelfMembershipFfi.REMOVED, SelfMembershipFfi.LEFT).forEach { terminalMembership ->
            val staleInvite = group("Stale invite", pendingConfirmation = true)
            val afterTerminal =
                reconcileMembership(
                    staleInvite.copy(selfMembership = terminalMembership, pendingConfirmation = true),
                    staleInvite,
                )
            assertEquals(terminalMembership, afterTerminal.selfMembership)
            assertFalse(afterTerminal.pendingConfirmation)
            val afterStale =
                reconcileMembership(
                    afterTerminal.copy(selfMembership = SelfMembershipFfi.MEMBER, pendingConfirmation = true),
                    afterTerminal,
                )
            assertEquals(terminalMembership, afterStale.selfMembership)
            assertFalse(afterStale.pendingConfirmation)
        }
    }

    @Test
    fun distinctWelcomeGenerationCanSurfaceAGenuineReinviteAfterRemoval() {
        val removed =
            group("Removed").copy(selfMembership = SelfMembershipFfi.REMOVED, viaWelcomeMessageIdHex = "old-welcome")
        val sameReplay =
            reconcileMembership(
                removed.copy(selfMembership = SelfMembershipFfi.MEMBER, pendingConfirmation = true),
                removed,
            )
        val distinct =
            reconcileMembership(
                removed.copy(
                    selfMembership = SelfMembershipFfi.MEMBER,
                    pendingConfirmation = true,
                    viaWelcomeMessageIdHex = "new-welcome",
                ),
                removed,
            )
        assertEquals(SelfMembershipFfi.REMOVED, sameReplay.selfMembership)
        assertFalse(sameReplay.pendingConfirmation)
        assertEquals(SelfMembershipFfi.MEMBER, distinct.selfMembership)
        assertTrue(distinct.pendingConfirmation)
    }

    @Test
    fun nullOrBlankTerminalWelcomeKeepsANonblankReplayFailClosed() {
        listOf(null, "").forEach { unknownPriorWelcome ->
            val terminal =
                group("Removed").copy(
                    selfMembership = SelfMembershipFfi.REMOVED,
                    viaWelcomeMessageIdHex = unknownPriorWelcome,
                )
            val replay =
                reconcileMembership(
                    terminal.copy(
                        selfMembership = SelfMembershipFfi.MEMBER,
                        pendingConfirmation = true,
                        viaWelcomeMessageIdHex = "unproven-welcome",
                    ),
                    terminal,
                )
            assertEquals(SelfMembershipFfi.REMOVED, replay.selfMembership)
            assertFalse(replay.pendingConfirmation)
        }
    }

    @Test
    fun memberSnapshotDrivesOtherMemberAccountAndCount() {
        val members = listOf(member("me-acc", local = true), member("peer-acc", local = false))
        val item =
            chatListItemFromProjection(
                row("g1", "00deadbeef".repeat(6)),
                group = group(""),
                activeAccountIdHex = "me-acc",
                members = members,
            )
        assertEquals(2, item.memberCount)
        assertEquals("peer-acc", item.otherMemberAccount)
        assertEquals(members, item.memberSnapshot?.members)
    }

    @Test
    fun nullMembersSnapshotLeavesAccountNullAndCountZero() {
        val item =
            chatListItemFromProjection(
                row("g1", "Some Group"),
                group = group("Some Group"),
                activeAccountIdHex = "me-acc",
                members = null,
            )
        assertNull(item.otherMemberAccount)
        assertEquals(0, item.memberCount)
        assertNull(item.memberSnapshot)
    }

    @Test
    fun removedFlagFlipsRemovedFromGroupEvenWhileTheRosterStillContainsSelf() {
        val item =
            chatListItemFromProjection(
                row("g1", "Marmot Lab", unreadCount = 7uL, hasUnread = true),
                group = group("Marmot Lab"),
                activeAccountIdHex = "me-acc",
                members = listOf(member("me-acc", local = true), member("peer-acc", local = false)),
                removed = true,
            )
        assertTrue(item.removedFromGroup("me-acc"))
        assertEquals(0uL, item.effectiveUnreadCount("me-acc"))
    }

    @Test
    fun reconciledGroupMembershipSuppressesUnreadWithAStaleRowAndRoster() {
        val item =
            chatListItemFromProjection(
                row("g1", "Marmot Lab", unreadCount = 7uL, hasUnread = true),
                group = group("Marmot Lab").copy(selfMembership = SelfMembershipFfi.REMOVED),
                activeAccountIdHex = "me-acc",
                members = listOf(member("me-acc", local = true), member("peer-acc", local = false)),
            )
        assertEquals(SelfMembershipFfi.REMOVED, item.group.selfMembership)
        assertTrue(item.removedFromGroup("me-acc"))
        assertEquals(0uL, item.effectiveUnreadCount("me-acc"))
    }

    @Test
    fun withoutRemovedFlagAStaleSelfIncludingRosterStaysActive() {
        val item =
            chatListItemFromProjection(
                row("g1", "Marmot Lab"),
                group = group("Marmot Lab"),
                activeAccountIdHex = "me-acc",
                members = listOf(member("me-acc", local = true), member("peer-acc", local = false)),
                removed = false,
            )
        assertEquals(false, item.removedFromGroup("me-acc"))
    }

    @Test
    fun retainsTheSourceRowAsProjectionAndPassesPreviewTokensThrough() {
        val sourceRow = row("g1", "Marmot Lab")
        val tokens = plainTextMarkdown("hi")
        val item = chatListItemFromProjection(sourceRow, previewTokens = tokens)
        assertEquals(sourceRow, item.projection)
        assertSame(tokens, item.previewTokens)
    }

    @Test
    fun previewTokensDefaultToNullWhenNotSupplied() {
        assertNull(chatListItemFromProjection(row("g1", "Marmot Lab")).previewTokens)
    }

    @Test
    fun projectedMarkdownTokensOwnTheFirstEligibleBodyProjection() {
        val tokens = plainTextMarkdown("rendered")
        val sourceRow = row("g1", "Marmot Lab", preview = preview(plaintext = "**rendered**", contentTokens = tokens))
        assertSame(tokens, chatListItemFromProjection(sourceRow).previewTokens)
    }

    @Test
    fun projectedMarkdownTokensDoNotOverrideAFallbackPreviewKind() {
        val tokens = plainTextMarkdown("wrong body")
        val preview = preview(plaintext = "edit wrapper", kind = 1009uL, contentTokens = tokens)
        assertNull(chatListItemFromProjection(row("g1", "Marmot Lab", preview = preview)).previewTokens)
    }

    @Test
    fun projectedMarkdownWinsOverAStaleExactTextCacheEntry() {
        val projected = plainTextMarkdown("current")
        val cached = plainTextMarkdown("stale")
        val sourceRow = row("g1", "Marmot Lab", preview = preview(plaintext = "same source", contentTokens = projected))
        assertSame(projected, chatRowPreviewTokens(sourceRow, mapOf("same source" to cached)))
        assertNull(chatRowPreviewMarkdownFallbackSource(sourceRow))
    }

    @Test
    fun emptyProjectedMarkdownUsesTheExactTextParserFallback() {
        val cached = plainTextMarkdown("fallback")
        val sourceRow = row("g1", "Marmot Lab", preview = preview(plaintext = "source"))
        assertSame(cached, chatRowPreviewTokens(sourceRow, mapOf("source" to cached)))
        assertEquals("source", chatRowPreviewMarkdownFallbackSource(sourceRow))
    }

    @Test
    fun emptyGroupFallbackKeepsGroupIdAndRowFlagsWhenNoBaseGroupSupplied() {
        val item = chatListItemFromProjection(row("ghost-group", "Ghost", "Ghost", true, true))
        assertEquals("ghost-group", item.id)
        assertEquals("ghost-group", item.group.groupIdHex)
        assertEquals("Ghost", item.group.name)
        assertTrue(item.group.archived)
        assertTrue(item.group.pendingConfirmation)
    }

    @Test
    fun previewMarkdownSourceReturnsPlaintextForALiveMessage() {
        val source = chatRowPreviewMarkdownSource(row("g1", "x", preview = preview(plaintext = "**styled** body")))
        assertEquals("**styled** body", source)
    }

    @Test
    fun previewMarkdownSourceIsNullWhenThereIsNoLastMessage() {
        assertNull(chatRowPreviewMarkdownSource(row("g1", "x", preview = null, updatedAt = 1uL)))
    }

    @Test
    fun previewMarkdownSourceIsNullForADeletedLastMessage() {
        assertNull(
            chatRowPreviewMarkdownSource(row("g1", "x", preview = preview(plaintext = "was here", deleted = true))),
        )
    }

    @Test
    fun previewMarkdownSourceIsNullForABlankPlaintext() {
        assertNull(chatRowPreviewMarkdownSource(row("g1", "x", preview = preview(plaintext = "   "))))
    }

    private fun reconcileMembership(
        update: AppGroupRecordFfi,
        previous: AppGroupRecordFfi,
    ) = reconcileTerminalSelfMembership(update = update, previous = previous)

    private fun preview(
        messageId: String = "m-1",
        sender: String = "peer",
        plaintext: String = "hello",
        kind: ULong = 9uL,
        timelineAt: ULong = 1uL,
        deleted: Boolean = false,
        contentTokens: MarkdownDocumentFfi = stateBMarkdown(),
    ) = StateRecords.chatListPreview(
        messageIdHex = messageId,
        sender = sender,
        plaintext = plaintext,
        contentTokens = contentTokens,
        kind = kind,
        timelineAt = timelineAt,
        deleted = deleted,
    )

    private fun row(
        groupId: String,
        rawTitle: String,
        groupName: String = "",
        archived: Boolean = false,
        pendingConfirmation: Boolean = false,
        preview: ChatListMessagePreviewFfi? = preview(),
        updatedAt: ULong = 1uL,
        unreadCount: ULong = 0uL,
        hasUnread: Boolean = false,
        avatarUrl: String? = null,
        imageHashHex: String? = null,
    ) = StateRecords.chatListRow(
        groupIdHex = groupId,
        archived = archived,
        pendingConfirmation = pendingConfirmation,
        title = rawTitle,
        groupName = groupName,
        avatarUrl = avatarUrl,
        avatar =
            imageHashHex?.let {
                ChatListAvatarFfi(
                    imageHashHex = it,
                    imageKeyHex = "redacted-test-key",
                    imageNonceHex = "redacted-test-nonce",
                    imageUploadKeyHex = "redacted-test-upload-key",
                    mediaType = "image/jpeg",
                )
            },
        lastMessage = preview,
        unreadCount = unreadCount,
        hasUnread = hasUnread,
        updatedAt = updatedAt,
    )

    private fun group(
        name: String,
        groupId: String = "g1",
        archived: Boolean = false,
        pendingConfirmation: Boolean = false,
    ) = StateRecords.groupRecord(
        groupIdHex = groupId,
        endpoint = "endpoint-$groupId",
        name = name,
        nostrGroupIdHex = "nostr-$groupId",
        archived = archived,
        pendingConfirmation = pendingConfirmation,
    )

    private fun member(
        accountIdHex: String,
        local: Boolean,
    ) = StateRecords.groupMember(accountIdHex, account = accountIdHex.takeIf { local }, local = local)
}
