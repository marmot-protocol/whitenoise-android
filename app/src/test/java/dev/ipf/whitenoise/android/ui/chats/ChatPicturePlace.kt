package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.PollOptionResultFfi
import dev.ipf.marmotkit.PollProjectionFfi
import dev.ipf.marmotkit.PollTypeFfi
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ExpiredInviteRow
import dev.ipf.whitenoise.android.state.ExpiredInviteRowKind
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.GROUP
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.GROUP_PICTURE_URL
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.INVITER
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.PICTURE_URL
import dev.ipf.whitenoise.android.ui.chats.PictureRequestRuntime.Companion.STORED_PICTURE_REQUEST
import dev.ipf.whitenoise.android.ui.conversation.AgentOperationTimelineRow
import dev.ipf.whitenoise.android.ui.conversation.PollMessageActionOwner
import dev.ipf.whitenoise.android.ui.conversation.PollVotesSheet
import dev.ipf.whitenoise.android.ui.conversation.TopBarUnderTest
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentItemRowContext
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentItemTimelineRow
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentLabAvatar
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentOverviews
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentSelectorSlot
import dev.ipf.whitenoise.android.ui.conversation.agent.rememberAgentSelectorEntries
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMessageSenderAvatarSlot
import dev.ipf.whitenoise.android.ui.conversation.messages.MESSAGE_DETAILS_TAG
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageDetailsScreen
import dev.ipf.whitenoise.android.ui.conversation.messages.messageDetailsRecipients
import dev.ipf.whitenoise.android.ui.conversation.messages.messageDetailsSenderAvatarUrl
import dev.ipf.whitenoise.android.ui.conversation.reactions.CompleteReactionDetailsSheet
import dev.ipf.whitenoise.android.ui.conversation.share.ConversationSharedUserCard
import dev.ipf.whitenoise.android.ui.conversation.share.SharedUser
import dev.ipf.whitenoise.android.ui.group.GroupDetailsScreen
import dev.ipf.whitenoise.android.ui.group.GroupExpiredInviteRow
import dev.ipf.whitenoise.android.ui.group.GroupMemberRosterRow
import dev.ipf.whitenoise.android.ui.group.GroupPendingInvite
import dev.ipf.whitenoise.android.ui.group.GroupPendingInviteRow
import dev.ipf.whitenoise.android.ui.medialibrary.SharedMediaRow
import dev.ipf.whitenoise.android.ui.medialibrary.VoiceLibraryRow

/** One place in a chat that shows a picture, drawn by its real composable for the inviter of an open conversation. */
internal class ChatPicturePlace(
    val name: String,
    /** The picture this place requests in a joined chat. */
    val picture: String,
    /** What the place shows once it has read what it needs. */
    val shown: SemanticsMatcher,
    val draw: @Composable (ConversationController) -> Unit,
)

/** Alice's name, which a list shows once it has read who its people are. */
internal val alice = hasText("Alice")

/** The places of a group that show its own picture or one of its people. */
internal val groupPicturePlaces: List<ChatPicturePlace> =
    listOf(
        place("chat header", GROUP_PICTURE_URL) { TopBarUnderTest(it.appState, it, "Details") },
        place("chat info", GROUP_PICTURE_URL) { ChatInfo(it) },
        place("message sender") { MessageSender(it) },
        place("reaction list", shown = alice) { ReactionList(it) },
        place("message details sender", shown = hasTestTag(MESSAGE_DETAILS_TAG)) { MessageDetails(it, mine = false) },
        place("message details recipient", shown = hasTestTag(MESSAGE_DETAILS_TAG)) { MessageDetails(it, mine = true) },
        place("shared contact") { SharedContact(it) },
        place("poll votes", shown = hasTestTag("poll-voter-$INVITER")) { PollVotes(it) },
        place("shared voice message") { VoiceMessage(it) },
        place("member list") { MemberRow(it) },
        place("person waiting to join") { WaitingPerson(it) },
        place("expired invitation") { ExpiredInvitation(it) },
        place("agent operation") { AgentOperation(it) },
        place("agent activity") { AgentActivity(it) },
        place("agent overview") { AgentOverviewPage(it) },
        place("agent button") { AgentButton(it) },
    )

/** The places of a direct chat that show the other person, whose picture MDK selects and downloads for the chat. */
internal val directPicturePlaces: List<ChatPicturePlace> =
    listOf(
        place("chat header", STORED_PICTURE_REQUEST) { TopBarUnderTest(it.appState, it, "Details") },
        place("chat info", STORED_PICTURE_REQUEST) { ChatInfo(it) },
    )

private const val PLACE_TAG = "chat-picture-place"
private val MESSAGE = "55".repeat(32)

/** Names one place and marks what it draws, so a test can wait for it. */
private fun place(
    name: String,
    picture: String = PICTURE_URL,
    shown: SemanticsMatcher = hasTestTag(PLACE_TAG),
    draw: @Composable (ConversationController) -> Unit,
) = ChatPicturePlace(name, picture, shown) { page -> Box(Modifier.testTag(PLACE_TAG)) { draw(page) } }

/** The page behind the chat header. */
@Composable
@Suppress("FunctionNaming")
private fun ChatInfo(page: ConversationController) = GroupDetailsScreen(page.appState, page, onBack = {}, onLeft = {})

/** The picture beside an incoming message. */
@Composable
@Suppress("FunctionNaming")
private fun MessageSender(page: ConversationController) =
    Row {
        ConversationMessageSenderAvatarSlot(
            showSenderAvatar = true,
            sender = INVITER,
            controller = page,
            appState = page.appState,
            enabled = true,
            alignToBubbleBottom = false,
            rowOwnsSemantics = false,
            onClick = {},
        )
    }

/** The sheet that lists who reacted to a message. */
@Composable
@Suppress("FunctionNaming")
private fun ReactionList(page: ConversationController) =
    CompleteReactionDetailsSheet(ZeroFetchGuardFixtures.timelineMessage(INVITER), page, page.appState, null, {})

/** The details of a message the inviter sent, or of one the user sent to them when [mine]. */
@Composable
@Suppress("FunctionNaming")
private fun MessageDetails(
    page: ConversationController,
    mine: Boolean,
) = MessageDetailsScreen(
    record = ZeroFetchGuardFixtures.timelineMessage(INVITER).record,
    status = MessageStatus.Received,
    mine = mine,
    senderDisplayName = "Alice",
    senderNpub = "npub1alice",
    senderAvatarUrl = messageDetailsSenderAvatarUrl(page, page.appState, INVITER).takeUnless { mine },
    reactions = emptyList(),
    recipients = messageDetailsRecipients(page, page.appState, mine),
    attachmentLabels = emptyList(),
    onDismissRequest = {},
    onCopy = {},
    mentionDisplayName = null,
)

/** A message that shares the inviter as a contact. */
@Composable
@Suppress("FunctionNaming")
private fun SharedContact(page: ConversationController) =
    ConversationSharedUserCard(
        user = SharedUser(npub = INVITER, name = "Alice"),
        messageSenderPubkeyHex = INVITER,
        controller = page,
        appState = page.appState,
        showViewAction = true,
    )

/** The sheet behind View votes, with one vote from the inviter. */
@Composable
@Suppress("FunctionNaming")
internal fun PollVotes(page: ConversationController) =
    PollVotesSheet(
        poll =
            PollProjectionFfi(
                question = "Lunch?",
                options = listOf(PollOptionResultFfi(PictureRequestRuntime.POLL_OPTION, "Soup", 1uL)),
                pollType = PollTypeFfi.SINGLE_CHOICE,
                participants = 1uL,
                localSelection = emptyList(),
                creator = INVITER,
                endsAt = null,
                open = true,
            ),
        owner = PollMessageActionOwner(ACCOUNT_REF, GROUP, MESSAGE),
        controller = page,
        appState = page.appState,
        onDismissRequest = {},
    )

/** A voice message from the inviter, as shared content lists it. */
@Composable
@Suppress("FunctionNaming")
internal fun VoiceMessage(page: ConversationController) =
    VoiceLibraryRow(
        row =
            SharedMediaRow(
                messageIdHex = MESSAGE,
                attachmentIndex = 0,
                reference =
                    MediaDownloadIntegrationFixture
                        .reference(0)
                        .copy(mediaType = "audio/ogg", fileName = "note.ogg"),
                mine = false,
                recordedAt = 1uL,
                sender = INVITER,
            ),
        controller = page,
        appState = page.appState,
        onJumpToMessage = {},
    )

/** The inviter's row in the member list. */
@Composable
@Suppress("FunctionNaming")
private fun MemberRow(page: ConversationController) =
    GroupMemberRosterRow(
        appState = page.appState,
        controller = page,
        member = AppGroupMemberRecordFfi(memberIdHex = INVITER, account = null, local = false),
        index = 0,
        count = 1,
        isSelfRow = false,
        mutationPending = false,
        nativeGroup = "roster",
        suppressChrome = { false },
    )

/** A person the reader invited to this group during an earlier membership, who has not joined yet. */
@Composable
@Suppress("FunctionNaming")
internal fun WaitingPerson(page: ConversationController) =
    GroupPendingInviteRow(
        appState = page.appState,
        invite = GroupPendingInvite(INVITER, queued = true),
        controller = page,
        onCopy = {},
        onCancel = {},
    )

/** A person whose invitation to this group ran out. */
@Composable
@Suppress("FunctionNaming")
private fun ExpiredInvitation(page: ConversationController) =
    GroupExpiredInviteRow(
        appState = page.appState,
        controller = page,
        row = ExpiredInviteRow(INVITER, INVITER, ExpiredInviteRowKind.OFF_ROSTER),
        notices = null,
        onDismissExpired = {},
    )

/** An older agent operation in the transcript. */
@Composable
@Suppress("FunctionNaming")
private fun AgentOperation(page: ConversationController) =
    AgentOperationTimelineRow(
        ZeroFetchGuardFixtures.timelineMessage(INVITER),
        ZeroFetchGuardFixtures.sampleOperation(),
        page,
        page.appState,
    )

/** An agent's activity row in the transcript. */
@Composable
@Suppress("FunctionNaming")
private fun AgentActivity(page: ConversationController) =
    AgentItemTimelineRow(
        agentItem = ZeroFetchGuardFixtures.sampleAgentItem(INVITER),
        controller = page,
        appState = page.appState,
        context = AgentItemRowContext(showSenderName = true, readOnly = true, showSenderAvatar = true),
    )

/** The overview of the chat's agents. */
@Composable
@Suppress("FunctionNaming")
private fun AgentOverviewPage(page: ConversationController) =
    AgentOverviews(
        overviews = listOf(ZeroFetchGuardFixtures.sampleAgentOverview()),
        appState = page.appState,
        controller = page,
        readOnly = true,
        onOpenActivity = {},
        selectedAgentHex = INVITER,
    )

/** The agent on the composer's button. */
@Composable
@Suppress("FunctionNaming")
private fun AgentButton(page: ConversationController) {
    val agents = listOf(AgentSelectorSlot(INVITER, agent = null, loading = true))
    val (entries, _) = rememberAgentSelectorEntries(page.appState, page, agents)
    AgentLabAvatar(entries.single(), size = 24.dp)
}
