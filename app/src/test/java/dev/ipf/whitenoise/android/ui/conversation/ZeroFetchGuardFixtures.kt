package dev.ipf.whitenoise.android.ui.conversation

import android.graphics.Bitmap
import android.graphics.Color
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.AttachmentCategoryFfi
import dev.ipf.marmotkit.AttachmentEntryFfi
import dev.ipf.marmotkit.AttachmentRoleFfi
import dev.ipf.marmotkit.AvatarAcquisitionStateFfi
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.marmotkit.AvatarAvailabilityFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.BlockedUserFfi
import dev.ipf.marmotkit.MarkdownAutolinkKindFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.core.AgentOperationPresentation
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.core.nostr.NostrEvent
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.MediaAutoDownloadNetwork
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.ACCOUNT
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.stateBAccount
import dev.ipf.whitenoise.android.ui.autolinkFixture
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentOverview
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentStatus
import dev.ipf.whitenoise.android.ui.screenshot.ShotsFixtures
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

internal object ZeroFetchGuardFixtures {
    val ACCOUNT_ID = "aa".repeat(32)
    val GROUP_ID = "11".repeat(32)
    val SENDER_HEX = "bb".repeat(32)
    val SECOND_MEMBER_HEX = "cc".repeat(32)
    const val GROUP_AVATAR_URL = "https://cdn.example.invalid/unresolved-group.png"
    const val SENDER_PICTURE_URL = "https://cdn.example.invalid/mallory-avatar.png"

    val TINY_PNG: ByteArray =
        ByteArrayOutputStream()
            .also { out ->
                Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).apply {
                    eraseColor(Color.BLUE)
                    compress(Bitmap.CompressFormat.PNG, 100, out)
                }
            }.toByteArray()

    val TINY_JPEG: ByteArray =
        ByteArrayOutputStream()
            .also { out ->
                Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).apply {
                    eraseColor(Color.RED)
                    compress(Bitmap.CompressFormat.JPEG, 80, out)
                }
            }.toByteArray()

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun newFixture(): MediaDownloadIntegrationFixture =
        MediaDownloadIntegrationFixture(
            accounts = listOf(stateBAccount(ACCOUNT, ACCOUNT_ID).copy(running = true)),
            accountIdHexResolver = { candidate ->
                when (candidate) {
                    ACCOUNT, ACCOUNT_ID -> ACCOUNT_ID
                    SENDER_HEX, SECOND_MEMBER_HEX -> candidate
                    else -> null
                }
            },
            profileReader = { accountIdHex ->
                if (accountIdHex.equals(SENDER_HEX, ignoreCase = true)) {
                    UserProfileMetadataFfi(
                        name = "mallory",
                        displayName = "Mallory",
                        about = null,
                        picture = SENDER_PICTURE_URL,
                        nip05 = null,
                        lud16 = null,
                    )
                } else {
                    null
                }
            },
            profileDisplayNameReader = { accountIdHex ->
                if (accountIdHex.equals(SENDER_HEX, ignoreCase = true)) "Mallory" else null
            },
            profileRefreshRequest = {},
        )

    fun installBlockedSender(
        state: WhiteNoiseAppState,
        pubkey: String = SENDER_HEX,
        revision: ULong = 1uL,
    ) {
        state.runtimeMirrors.blocks.install(
            BlockListSnapshotFfi(revision, listOf(BlockedUserFfi(pubkey, isPrivate = false, createdAtMs = 1L))),
            accountRef = state.activeAccountRef ?: ACCOUNT,
        )
    }

    fun group(
        pending: Boolean,
        name: String = "Test Group",
        avatarUrl: String? = null,
    ): AppGroupRecordFfi =
        ShotsFixtures
            .group(
                groupIdHex = GROUP_ID,
                name = name,
                admins = emptyList(),
                nostrGroupIdHex = "22".repeat(32),
            ).copy(
                avatarUrl = avatarUrl,
                pendingConfirmation = pending,
            )

    fun membersSnapshot(vararg peers: String): GroupMemberSnapshot =
        GroupMemberSnapshot(
            members =
                buildList {
                    add(AppGroupMemberRecordFfi(memberIdHex = ACCOUNT_ID, account = ACCOUNT, local = true))
                    peers.forEach { add(AppGroupMemberRecordFfi(memberIdHex = it, account = null, local = false)) }
                },
        )

    fun timelineMessage(sender: String): TimelineMessage =
        TimelineMessage(
            id = "msg:msg-1",
            record =
                AppMessageRecordFfi(
                    invalidated = false,
                    messageIdHex = "msg-1",
                    direction = "received",
                    groupIdHex = GROUP_ID,
                    sender = sender,
                    plaintext = "hello",
                    contentTokens =
                        MarkdownDocumentFfi(truncated = false, blocks = emptyList(), blankLinesBefore = ByteArray(0)),
                    kind = 9uL,
                    tags = emptyList(),
                    sourceEpoch = 1uL,
                    retentionSeconds = null,
                    retentionExpiresAt = null,
                    recordedAt = 1uL,
                    receivedAt = 1uL,
                    sticker = null,
                ),
            status = MessageStatus.Received,
        )

    fun sampleOperation(): AgentOperationPresentation =
        AgentOperationPresentation(
            eventType = "tool_call",
            name = "read_file",
            text = "read_file",
            preview = "preview",
            argumentsJson = "{}",
            status = "completed",
            ok = true,
            durationMs = 10L,
        )

    fun sampleAgentItem(agentPubkey: String = SENDER_HEX): AgentItem =
        AgentItem(
            rowId = "agent-row-1",
            agentPubkeyHex = agentPubkey,
            version = 1,
            state = AgentItemState.Done,
            title = "Task",
            text = "Done",
            itemId = "agent-row-1",
            session = "s1",
            turn = null,
            body = AgentItemBody.Task("Inspect", "subagent"),
        )

    /** An agent overview for one running session of [SENDER_HEX]. */
    fun sampleAgentOverview(): AgentOverview {
        val sessionBody = AgentItemBody.Session(settings = emptyList(), title = "Session")
        return AgentOverview(
            session =
                AgentItem(
                    rowId = "session-1",
                    agentPubkeyHex = SENDER_HEX,
                    version = 1,
                    state = AgentItemState.Running,
                    title = "Session",
                    text = "",
                    itemId = "session-1",
                    session = "s1",
                    turn = null,
                    body = sessionBody,
                ),
            body = sessionBody,
            status = AgentStatus.Idle,
        )
    }

    fun sampleReactionEntry(sender: String = SENDER_HEX): AttachmentEntryFfi =
        AttachmentEntryFfi(
            messageIdHex = "react-1",
            sourceMessageIdHex = "react-src-1",
            sender = sender,
            timelineAt = 1uL,
            receivedAt = 1uL,
            sourceEpoch = 1uL,
            category = AttachmentCategoryFfi.IMAGE,
            role = AttachmentRoleFfi.SHARED,
            attachment = MediaAttachmentOutcomeFfi.Accepted(0u, reference(0)),
        )

    fun sampleNostrEvent(): NostrEvent =
        NostrEvent(
            id = "e".repeat(64),
            pubkey = SENDER_HEX,
            createdAt = 1_700_000_000L,
            kind = 1,
            tags = emptyList(),
            content = "Public note",
            sig = "0".repeat(128),
        )

    fun jpegAutolinkDocument(url: String): MarkdownDocumentFfi =
        MarkdownDocumentFfi(
            listOf(
                MarkdownBlockFfi.Paragraph(
                    listOf(
                        autolinkFixture(
                            url,
                            MarkdownAutolinkKindFfi.URI,
                            MarkdownLinkDestinationKindFfi.WEB,
                        ),
                    ),
                ),
            ),
            false,
            byteArrayOf(0),
        )

    fun setWifiNetwork(state: WhiteNoiseAppState) {
        state.network.hasActiveNetworkSnapshot = true
        state.network.activeNetworkTypesSnapshot = setOf(MediaAutoDownloadNetwork.WiFi)
        state.network.validatedInternetNetworks.update(1L, available = true)
    }

    /** The sender's profile avatar as MarmotKit reports it before any copy is stored: missing and idle. */
    fun missingDurableAvatar(): AvatarAssetFfi =
        AvatarAssetFfi(
            target = "profile:$SENDER_HEX",
            reference = null,
            availability = AvatarAvailabilityFfi.MISSING,
            acquisition = AvatarAcquisitionStateFfi.IDLE,
            contentRevision = 1uL,
            byteCount = 0uL,
        )

    /** Title copy with short English placeholders for zero-fetch guard rows. */
    fun testTitleCopy(): GroupTitleCopy =
        GroupTitleCopy(
            inviteFromFormat = "Invite from %1\$s",
            peopleCount = { count -> "$count people" },
            unknownTitle = "Chat",
        )
}
