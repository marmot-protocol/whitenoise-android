package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.acceptInvite
import dev.ipf.whitenoise.android.state.applyGroupState
import dev.ipf.whitenoise.android.state.defaultPseudonymOrNull
import dev.ipf.whitenoise.android.state.foldGroupRecordForTest
import dev.ipf.whitenoise.android.state.presentAccountProfileAsync
import dev.ipf.whitenoise.android.ui.InAppLinkHandler
import dev.ipf.whitenoise.android.ui.LocalInAppLinkHandler
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.ACCOUNT
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.BANNER_URL
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.INVITER
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.INVITER_NPUB
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.PICTURE_URL
import dev.ipf.whitenoise.android.ui.common.FollowedPeople
import dev.ipf.whitenoise.android.ui.common.LocalFollowedPeople
import dev.ipf.whitenoise.android.ui.conversation.ConversationInvitePreview
import dev.ipf.whitenoise.android.ui.conversation.INVITE_CONTEXT_HEADER_TAG
import dev.ipf.whitenoise.android.ui.conversation.LocalProfileOpening
import dev.ipf.whitenoise.android.ui.conversation.media.textAttachmentProfileTap
import dev.ipf.whitenoise.android.ui.conversation.messages.openMentionedProfile
import dev.ipf.whitenoise.android.ui.conversation.messages.openSenderProfile
import dev.ipf.whitenoise.android.ui.conversation.messages.sharedUserFooterAction
import dev.ipf.whitenoise.android.ui.conversation.profileOpeningLocals
import dev.ipf.whitenoise.android.ui.conversation.share.SHARED_USER_FOOTER_ACTION_TAG
import dev.ipf.whitenoise.android.ui.conversation.share.SharedUser
import dev.ipf.whitenoise.android.ui.group.GroupDetailsScreen
import dev.ipf.whitenoise.android.ui.profile.PROFILE_SHEET_CONTENT_TAG
import dev.ipf.whitenoise.android.ui.profile.personTestGroup
import dev.ipf.whitenoise.android.ui.share.chatRow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Opens a person's profile from every part of an unanswered invitation, and from inside that profile, and records the
 * image requests. [PendingInviteAvatarFetchGuardTest] is the gate that owns the rule.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class PendingInviteProfilePathsTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private var fixture: InvitedProfileFixture? = null
    private var conversation: ConversationController? = null

    /** Releases the invitation's page and the image loader. */
    @After
    fun tearDown() {
        conversation?.onCleared()
        fixture?.close()
    }

    /** Accepting while the profile is open loads both images there, and only once the Join is confirmed. */
    @Test
    fun acceptingWhileTheProfileIsOpenLoadsItsImages() {
        val confirmed = CompletableDeferred<AppGroupRecordFfi>()
        val scope = CoroutineScope(Dispatchers.Main.immediate + Job())
        try {
            openInviterProfile(InvitedProfileFixture(joined = confirmed::await))
            composeRule.runOnIdle { scope.launch { conversation().acceptInvite(notify = false) } }
            assertNoRequests()

            composeRule.runOnIdle { confirmed.complete(fixture().accepted()) }
            awaitRequests(PICTURE_URL, BANNER_URL)
        } finally {
            scope.cancel()
        }
    }

    /** Declining while the profile is open leaves both images out, although the invitation is no longer pending. */
    @Test
    fun decliningWhileTheProfileIsOpenRequestsNothing() {
        openInviterProfile()
        // The page shows the decline first, then MDK's own record of it arrives.
        composeRule.runOnIdle {
            conversation().group = conversation().group.copy(pendingConfirmation = false, archived = true)
        }
        assertNoRequests()
        composeRule.runOnIdle { conversation().applyGroupState(fixture().declined()) }
        assertNoRequests()
    }

    /** A key that is not encoded yet delays the profile, which still belongs to the invitation when it opens. */
    @Test
    fun inviteCardProfileThatOpensAfterAKeyLookupRequestsNothing() {
        showInviteCard(InvitedProfileFixture(npubKnown = false))
        composeRule.onNodeWithTag(INVITE_CONTEXT_HEADER_TAG).performClick()
        assertProfileRequestsNothing()
    }

    /** Chat info of a direct invitation opens the same person from its Profile action. */
    @Test
    fun chatInfoProfileActionRequestsNothing() {
        showChatInfo(InvitedProfileFixture())
        composeRule.onNode(hasContentDescription(string(R.string.profile)) and hasClickAction()).performClick()
        assertProfileRequestsNothing()
    }

    /** Chat info's groups in common open the same person's profile on its groups page, whose Back shows the person. */
    @Test
    fun chatInfoGroupsInCommonRequestsNothing() {
        showChatInfo(InvitedProfileFixture())
        composeRule.onNodeWithTag("chat_info.groups").performScrollTo().performClick()
        composeRule.onNodeWithTag("chat_info.groups_in_common").performScrollTo().performClick()
        composeRule.onNodeWithTag("groups_in_common.list").assertExists()
        assertNoRequests()
    }

    /** A member row of a group invitation opens that person's profile. */
    @Test
    fun invitedGroupMemberRowRequestsNothing() {
        showChatInfo(InvitedProfileFixture(directMessage = false), members = true)
        runBlocking { conversation().retryMembers() }
        composeRule
            .onNode(
                hasClickAction() and hasAnyAncestor(hasTestTag("chat_info.member.$INVITER")),
                useUnmergedTree = true,
            ).performClick()
        assertProfileRequestsNothing()
    }

    /** A message, activity or reaction that a group kept from before a new invitation opens its sender. */
    @Test
    fun messageSenderRequestsNothing() {
        showInviteCard(InvitedProfileFixture(directMessage = false))
        composeRule.runOnIdle { fixture().state.openSenderProfile(conversation(), INVITER) }
        assertProfileRequestsNothing()
    }

    /** The chat list's own Open profile action on the invitation's row opens the inviter. */
    @Test
    fun chatListRowRequestsNothing() {
        showRowOf(InvitedProfileFixture())
        openProfileFromRow()
        assertProfileRequestsNothing()
    }

    /** A recreated screen keeps the invitation, before its conversation and the chat list are back. */
    @Test
    fun recreatedProfileRequestsNothing() {
        val invited = InvitedProfileFixture().also { fixture = it }
        val page = invited.conversation().also { conversation = it }
        var recreated = false
        val restoration = StateRestorationTester(composeRule)
        restoration.setContent {
            invited.Shell(conversation = page.takeUnless { recreated }) {
                if (!recreated) ConversationInvitePreview(invited.state, page)
            }
        }
        composeRule.onNodeWithTag(INVITE_CONTEXT_HEADER_TAG).performClick()
        assertProfileRequestsNothing()
        recreated = true
        restoration.emulateSavedInstanceStateRestore()
        assertProfileRequestsNothing()
    }

    /** Following the inviter does not load their picture early, as on the invitation itself. */
    @Test
    fun followedInviterRequestsNothing() {
        showInviteCard(InvitedProfileFixture(), FollowedPeople.of(listOf(INVITER), ownAccountIdHex = ACCOUNT))
        composeRule.onNodeWithTag(INVITE_CONTEXT_HEADER_TAG).performClick()
        assertProfileRequestsNothing()
    }

    /** An image that another chat already loaded stays out too, and asking for it again needs no request. */
    @Test
    fun imageAlreadyInMemoryIsNotRequestedAgain() {
        showInviteCard(InvitedProfileFixture())
        AvatarImageLoader.putCached(PICTURE_URL, ImageBitmap(2, 2))
        composeRule.onNodeWithTag(INVITE_CONTEXT_HEADER_TAG).performClick()
        assertProfileRequestsNothing()
        composeRule.onNodeWithTag("person_profile.avatar").assertIsNotEnabled()
    }

    /** The private details editor inside the profile shows the same person's picture. */
    @Test
    fun privateDetailsEditorRequestsNothing() {
        openInviterProfile()
        composeRule.onNodeWithTag("person_profile.contact_settings").performScrollTo().performClick()
        composeRule.onNodeWithTag("person_profile.private_details").performScrollTo().performClick()
        composeRule.onNodeWithTag("private_details.form").assertExists()
        assertNoRequests()
    }

    /** Starting a group from the profile preserves the inviter's unnamed identity and never requests their picture. */
    @Test
    fun startGroupFromTheProfileRequestsNothing() {
        val invited = InvitedProfileFixture(inviterNamed = false)
        startGroupFromInviterProfile(invited)
        composeRule.runOnIdle {
            assertEquals(false, invited.foreground.initialMember?.displayNameIsRealName)
        }
        assertNoRequests()
    }

    /** Chat info opens New group with the unnamed peer, leaving the formatted invitation title behind. */
    @Test
    fun chatInfoStartGroupRequestsNothing() {
        val invited = InvitedProfileFixture(inviterNamed = false)
        showChatInfo(invited)
        composeRule.onNodeWithTag("chat_info.groups").performScrollTo().performClick()
        composeRule.onNodeWithTag("chat_info.start_group").performScrollTo().performClick()
        composeRule.onNodeWithTag("new_group.person.$INVITER").assertExists()
        composeRule.runOnIdle {
            val candidate = requireNotNull(invited.foreground.initialMember)
            assertEquals(false, candidate.displayNameIsRealName)
            assertEquals(
                invited.state.defaultPseudonymOrNull(INVITER) ?: invited.state.shortNpub(INVITER),
                candidate.displayName,
            )
        }
        assertNoRequests()
    }

    /** Chat info's Add to a group shows the person again to confirm them, and with their picture once joined. */
    @Test
    fun chatInfoAddToGroupRequestsNothing() {
        val invited = InvitedProfileFixture()
        val friends = personTestGroup("77".repeat(32), "Friends", listOf(ACCOUNT), members = listOf(ACCOUNT))
        withChatList(invited) { chats ->
            chats.setChatListVisible(false)
            chats.applyChatListRow(
                chatRow(friends.group.groupIdHex).copy(
                    title = friends.group.name,
                    groupName = friends.group.name,
                    conversationKind = ChatConversationKindFfi.GROUP,
                ),
            )
            chats.applyLocalGroupDetails(friends.group, checkNotNull(friends.memberSnapshot).members)
            showChatInfo(invited)
            composeRule.onNodeWithTag("chat_info.groups").performScrollTo().performClick()
            composeRule.onNodeWithTag("chat_info.add_to_group").performScrollTo().performClick()
            composeRule.onNode(hasText("Friends")).performClick()
            composeRule.onNodeWithTag("profile.add_groups.action").performClick()
            composeRule.onNodeWithTag("group.members.review.dialog").assertExists()
            assertNoRequests()

            composeRule.runOnIdle { conversation().applyGroupState(invited.accepted()) }
            awaitRequests(PICTURE_URL)
        }
    }

    /** A profile opened from the chat list follows that row: a decline still holds it, a joined chat releases it. */
    @Test
    fun chatListProfileLoadsOnlyOnceTheChatIsJoined() {
        val invited = InvitedProfileFixture()
        withChatList(invited) { chats ->
            chats.report(invited, invited.invitation())
            showRowOf(invited)
            openProfileFromRow()
            assertProfileRequestsNothing()

            val declinedHere = invited.accepted().copy(archived = true)
            listOf(declinedHere, invited.declined()).forEach { declined ->
                composeRule.runOnIdle { chats.report(invited, declined) }
                assertNoRequests()
            }
            composeRule.runOnIdle { chats.report(invited, invited.accepted()) }
            awaitRequests(PICTURE_URL, BANNER_URL)
        }
    }

    /** The new group page opens the same person's profile again on a long press, still as part of the invitation. */
    @Test
    fun profileOpenedFromTheNewGroupPageRequestsNothing() {
        startGroupFromInviterProfile()
        composeRule.onNodeWithTag("new_group.person.$INVITER").performTouchInput { longClick() }
        composeRule.runOnIdle { fixture().foreground.close() }
        assertProfileRequestsNothing()
    }

    /** Mentions, shared contacts, profile links and lists without a controller all open for the invitation. */
    @Test
    fun peopleNamedInMessagesRequestNothing() {
        val openings = mutableListOf<() -> Unit>()
        show(InvitedProfileFixture()) { page ->
            val root = InAppLinkHandler({ link -> page.appState.presentProfilePayload(link) }, { null })
            CompositionLocalProvider(LocalInAppLinkHandler provides root) {
                CompositionLocalProvider(*profileOpeningLocals(page)) {
                    val opening = LocalProfileOpening.current
                    val links = checkNotNull(LocalInAppLinkHandler.current)
                    val attachment = textAttachmentProfileTap(page.appState)
                    SideEffect {
                        openings.clear()
                        openings += { page.openMentionedProfile(INVITER) }
                        openings += { links.open("marmot://profile/$INVITER_NPUB") }
                        openings += { attachment(INVITER_NPUB) }
                        openings += { opening { page.appState.presentAccountProfileAsync(INVITER) } }
                    }
                    sharedUserFooterAction(SharedUser(INVITER_NPUB, name = null), page)()
                }
            }
        }
        composeRule.onNodeWithTag(SHARED_USER_FOOTER_ACTION_TAG).performClick()
        assertProfileRequestsNothing()
        openings.forEach { open ->
            composeRule.runOnIdle {
                fixture().state.clearPresentedProfile()
                open()
            }
            assertProfileRequestsNothing()
        }
    }

    /** The same person opened from outside the invitation loads both images, with the invitation still open. */
    @Test
    fun profileOpenedFromElsewhereStillLoads() {
        showInviteCard(InvitedProfileFixture())
        composeRule.runOnIdle { fixture().state.presentAccountProfileAsync(INVITER) }
        awaitRequests(PICTURE_URL, BANNER_URL)
    }

    /** A profile opened from an accepted chat loads both images. */
    @Test
    fun profileOpenedFromAnAcceptedChatStillLoads() {
        val invited = InvitedProfileFixture()
        showInviteCard(invited, group = invited.accepted())
        composeRule.runOnIdle { invited.state.openSenderProfile(conversation(), INVITER) }
        awaitRequests(PICTURE_URL, BANNER_URL)
    }

    /** Opens the inviter's profile from the invitation's card. */
    private fun openInviterProfile(invited: InvitedProfileFixture = InvitedProfileFixture()) {
        showInviteCard(invited)
        composeRule.onNodeWithTag(INVITE_CONTEXT_HEADER_TAG).performClick()
        composeRule.onNodeWithTag(PROFILE_SHEET_CONTENT_TAG).assertExists()
    }

    /** Opens the page that starts a group with the inviter, from their profile. */
    private fun startGroupFromInviterProfile(invited: InvitedProfileFixture = InvitedProfileFixture()) {
        openInviterProfile(invited)
        composeRule.onNodeWithTag("person_profile.groups_hub").performScrollTo().performClick()
        composeRule.onNodeWithTag("person_profile.start_group").performScrollTo().performClick()
        composeRule.onNodeWithTag(PROFILE_SHEET_CONTENT_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag("new_group.person.$INVITER").assertExists()
    }

    /** Shows the invitation's row in the chat list, without its page. */
    private fun showRowOf(invited: InvitedProfileFixture) {
        fixture = invited
        composeRule.setContent {
            invited.Shell(conversation = null) {
                ChatRow(invited.row(), invited.state, onClick = {}, onOpenProfile = invited.state::presentProfile)
            }
        }
    }

    /** Lets the chat list hold [group] of [invited] with its record and its members. */
    private fun ChatsController.report(
        invited: InvitedProfileFixture,
        group: AppGroupRecordFfi,
    ) {
        applyChatListRow(invited.chatListRow(group))
        foldGroupRecordForTest(group)
        applyLocalGroupDetails(group, checkNotNull(invited.row(group).memberSnapshot).members)
        recompute(scheduleBackgroundEnrichment = false)
    }

    /** Runs [check] with a chat list of the invited account attached to the app. */
    private fun withChatList(
        invited: InvitedProfileFixture,
        check: (ChatsController) -> Unit,
    ) {
        val chats = ChatsController(invited.state, ACCOUNT_REF, memberSnapshotLoader = { _, _ -> emptyList() })
        invited.state.attachChatsController(chats)
        try {
            check(chats)
        } finally {
            invited.state.attachChatsController(null)
            chats.onCleared()
        }
    }

    /** Shows the page of [invited]'s invitation, or of [group], to someone who follows [followed]. */
    private fun showInviteCard(
        invited: InvitedProfileFixture,
        followed: FollowedPeople = FollowedPeople.None,
        group: AppGroupRecordFfi = invited.invitation(),
    ) = show(invited, group) { page ->
        CompositionLocalProvider(LocalFollowedPeople provides followed) {
            ConversationInvitePreview(invited.state, page)
        }
    }

    /** Shows Chat info of [invited]'s invitation, on its Members page when [members]. */
    private fun showChatInfo(
        invited: InvitedProfileFixture,
        members: Boolean = false,
    ) = show(invited) { page ->
        GroupDetailsScreen(
            invited.state,
            page,
            onBack = {},
            onLeft = {},
            onStartGroupWithPeerMeasured = { member, origin -> invited.foreground.openFrom(page, member, origin) },
            autoOpenMembers = members,
        )
    }

    /** Draws [content] for the conversation of [group] under the shell's profile layer. */
    private fun show(
        invited: InvitedProfileFixture,
        group: AppGroupRecordFfi = invited.invitation(),
        content: @Composable (ConversationController) -> Unit,
    ) {
        val page = invited.conversation(group)
        fixture = invited
        conversation = page
        composeRule.setContent { invited.Shell(page) { content(page) } }
        settle()
        assertEquals("the invitation itself", emptyList<String>(), invited.requests.toList())
    }

    /** Runs the row's Open profile action, which a screen reader and the avatar tap share. */
    private fun openProfileFromRow() {
        val label = string(R.string.chat_list_search_open_profile)
        val row =
            composeRule.onNode(
                SemanticsMatcher("has $label") { node ->
                    node.config
                        .getOrNull(SemanticsActions.CustomActions)
                        .orEmpty()
                        .any { it.label == label }
                },
            )
        val action = row.fetchSemanticsNode().config[SemanticsActions.CustomActions].first { it.label == label }
        composeRule.runOnIdle { action.action() }
    }

    /** Waits for the profile, which can follow a key lookup, and checks that it asked for no image. */
    private fun assertProfileRequestsNothing() {
        composeRule.waitUntil(timeoutMillis = 3_000L) {
            composeRule.onAllNodes(hasTestTag(PROFILE_SHEET_CONTENT_TAG)).fetchSemanticsNodes().size == 1
        }
        assertNoRequests()
    }

    /** Checks that nothing drawn so far asked for an image. */
    private fun assertNoRequests() {
        settle()
        assertEquals(emptyList<String>(), fixture().requests.toList())
    }

    /** Waits until exactly [urls] were asked for, letting the main looper deliver each finished load. */
    private fun awaitRequests(vararg urls: String) {
        repeat(20) { if (fixture().requests.toSet() != urls.toSet()) settle() }
        assertEquals(urls.toSet(), fixture().requests.toSet())
    }

    /** Waits until every request that the screen can lead to was made or turned down. */
    private fun settle() = composeRule.awaitPictureWork(fixture().workers)

    /** The invitation under test. */
    private fun fixture() = checkNotNull(fixture)

    /** The open page of the invitation under test. */
    private fun conversation() = checkNotNull(conversation)

    /** The English text of a string resource. */
    private fun string(id: Int) = context.getString(id)
}
