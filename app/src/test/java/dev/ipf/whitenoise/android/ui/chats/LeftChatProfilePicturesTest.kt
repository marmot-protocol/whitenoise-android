package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AvatarAcquisitionStateFfi
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.marmotkit.AvatarAvailabilityFfi
import dev.ipf.marmotkit.ConversationPresentationFfi
import dev.ipf.marmotkit.PresentationResolutionFfi
import dev.ipf.marmotkit.PresentationSourceFfi
import dev.ipf.marmotkit.PresentationTextFfi
import dev.ipf.marmotkit.SelectedAvatarFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.LookedUpPictures
import dev.ipf.whitenoise.android.state.acceptInvite
import dev.ipf.whitenoise.android.state.applyGroupState
import dev.ipf.whitenoise.android.state.foldGroupRecordForTest
import dev.ipf.whitenoise.android.state.loadedChats
import dev.ipf.whitenoise.android.state.preWarmNotificationAvatars
import dev.ipf.whitenoise.android.state.presentAccountProfileAsync
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.BANNER_URL
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.INVITER
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.PICTURE_URL
import dev.ipf.whitenoise.android.ui.common.LocalPicturePermission
import dev.ipf.whitenoise.android.ui.conversation.messages.openSenderProfile
import dev.ipf.whitenoise.android.ui.profile.PROFILE_SHEET_CONTENT_TAG
import dev.ipf.whitenoise.android.ui.profile.PersonProfileOwner
import dev.ipf.whitenoise.android.ui.profile.ProfileAvatar
import dev.ipf.whitenoise.android.ui.profile.rememberProfileAvatar
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The profile of a person opened from a chat the user left or was removed from asks for neither their picture nor their
 * banner (#6279), and follows that chat while it is open. [PendingInviteAvatarFetchGuardTest] is the gate that owns the
 * rule.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class LeftChatProfilePicturesTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val native = PictureRequestRuntime()
    private val scope = CoroutineScope(Dispatchers.Main.immediate + Job())
    private val invited: InvitedProfileFixture =
        InvitedProfileFixture(joined = { joinedAgain() }, native = native)
    private val checks = PictureRequestChecks(composeRule, invited, native)
    private var conversation: ConversationController? = null

    /** Releases the open chat and the image loader. */
    @After
    fun tearDown() {
        scope.cancel()
        conversation?.onCleared()
        invited.close()
    }

    /** Opened from a message in a left chat, the profile asks for nothing. */
    @Test
    fun profileOpenedFromALeftChatRequestsNothing() {
        openFromChat(invited.left())
        assertHeld()
    }

    /** A declined invitation is a left chat, so its people stay held too. */
    @Test
    fun profileOpenedFromADeclinedInvitationRequestsNothing() {
        openFromChat(invited.declined())
        assertHeld()
    }

    /** Leaving while the profile is open stops the requests of the profile as well. */
    @Test
    fun leavingWhileTheProfileIsOpenStopsRequests() {
        val chat = openFromChat(invited.accepted())
        checks.await(PICTURE_URL, BANNER_URL)

        checks.startOver { chat.applyGroupState(invited.left()) }
        assertHeld()
    }

    /** With the profile open, a new invitation keeps it held and joining again loads both images there. */
    @Test
    fun joiningAgainLoadsTheOpenProfile() {
        val chat = openFromChat(invited.left())
        assertHeld()
        composeRule.runOnIdle { chat.applyGroupState(invited.reinvited()) }
        assertHeld()

        composeRule.runOnIdle { scope.launch { chat.acceptInvite(notify = false) } }
        checks.await(PICTURE_URL, BANNER_URL)
    }

    /** A separate lookup is not owned by an ended chat, even if its row still carries a native hold. */
    @Test
    fun lookedUpProfileIgnoresLeftDmSelection() =
        withChatList { chats ->
            chats.reportHeld(invited.left())
            val row = invited.state.loadedChats(ACCOUNT_REF).single()
            assertEquals("ended", row.selectedAvatarAsset?.target)
            composeRule.setContent { invited.Shell(conversation = null) {} }
            composeRule.runOnIdle { invited.state.presentAccountProfileAsync(INVITER) }
            awaitProfile()
            checks.await(PICTURE_URL, BANNER_URL)
        }

    /** The first usable selection wins even when an older chat with the same person comes first. */
    @Test
    fun activeSelectionAfterLeftDmStillOffersTap() =
        withChatList { chats ->
            chats.reportHeld(invited.left())
            chats.reportHeld(invited.accepted().copy(groupIdHex = "66".repeat(32), archived = true), "current")
            val rows = invited.state.loadedChats(ACCOUNT_REF)
            assertEquals(listOf("ended", "current"), rows.map { it.selectedAvatarAsset?.target })
            val owner = PersonProfileOwner { true }
            var picture: ProfileAvatar? = null
            composeRule.setContent {
                CompositionLocalProvider(LocalPicturePermission provides LookedUpPictures) {
                    picture = rememberProfileAvatar(invited.state, owner, INVITER, PICTURE_URL)
                }
            }
            composeRule.runOnIdle {
                assertNull(picture?.url)
                assertNotNull(picture?.load)
            }
        }

    /** A DM reported while Chats is hidden still owns the picture of a separately opened profile. */
    @Test
    fun hiddenDirectRowOwnsTheLookedUpPicture() =
        withChatList { chats ->
            chats.setChatListVisible(false)
            chats.reportHeld(invited.accepted(), "hidden")
            assertEquals(0, invited.state.loadedChats(ACCOUNT_REF).size)
            var picture: ProfileAvatar? = null
            composeRule.setContent {
                CompositionLocalProvider(LocalPicturePermission provides LookedUpPictures) {
                    picture = rememberProfileAvatar(invited.state, PersonProfileOwner { true }, INVITER, PICTURE_URL)
                }
            }
            composeRule.runOnIdle {
                assertNull(picture?.url)
                assertNotNull(picture?.load)
            }
            checks.await(PictureRequestRuntime.STORED_PICTURE_REQUEST)
        }

    /** Replace a URL-only DM with a held selection before the download slot opens. */
    @Test
    fun hiddenSelectionVetoesQueuedNotificationPicture() {
        composeRule.setContent {} // awaitPictureWork waits for a Compose root before checking the loaders.
        val stage = ChatPictureStage(composeRule)
        try {
            val chat = stage.open(image = stage.elsewhere::answer) { accepted() }
            val chats = stage.attachChatList(chat.group)
            val group = chat.group
            val key = chats.chatRowKey(group.groupIdHex)
            chats.setChatListVisible(false)
            stage.checks.takeEverySlot()
            chats.preWarmNotificationAvatars(stage.fixture.row(group))
            stage.checks.settleUntil("the DM picture was queued") {
                AvatarImageLoader.isPreWarmQueuedForTest(PICTURE_URL)
            }
            chats.selectedPresentationsByGroup += key to inviterHeader().header.selected
            val held = inviterPicture(stored = false).copy(acquisition = AvatarAcquisitionStateFfi.HELD_FOR_POLICY)
            chats.selectedAvatarAssetsByGroup += key to held
            chats.applyChatListRow(stage.fixture.chatListRow(group).copy(updatedAt = 1234uL))
            assertEquals(held, chats.chatItemForGroup(group.groupIdHex)?.selectedAvatarAsset)
            stage.checks.giveBackEverySlot()
            assertEquals(emptySet<String>(), stage.checks.all() - HeldPictureDownloads.urls)
        } finally {
            stage.close()
        }
    }

    private fun ChatsController.reportHeld(
        group: AppGroupRecordFfi,
        target: String = "ended",
    ) {
        val held = AvatarAcquisitionStateFfi.HELD_FOR_POLICY
        val asset = AvatarAssetFfi(target, null, AvatarAvailabilityFfi.MISSING, held, 1uL, 0uL)
        val presentation =
            ConversationPresentationFfi(
                title = PresentationTextFfi.Literal("Alice"),
                avatar = SelectedAvatarFfi.RemoteImage(PICTURE_URL, "picture"),
                titleSource = PresentationSourceFfi.PEER_PROFILE,
                avatarSource = PresentationSourceFfi.PEER_PROFILE,
                peerId = INVITER,
                resolution = PresentationResolutionFfi.CACHED,
            )
        selectedAvatarAssetsByGroup += group.groupIdHex to asset
        selectedPresentationsByGroup += group.groupIdHex to presentation
        report(group)
    }

    /** The row of a left chat opens the profile held, and the profile then follows that row. */
    @Test
    fun profileOpenedFromALeftChatsRowFollowsTheRow() =
        withChatList { chats ->
            chats.reportHeld(invited.declined())
            openFromRow(chats)
            assertHeld()

            composeRule.runOnIdle { chats.report(invited.reinvited()) }
            assertHeld()
            composeRule.runOnIdle {
                chats.selectedAvatarAssetsByGroup = emptyMap()
                chats.report(joinedAgain())
            }
            checks.await(PICTURE_URL, BANNER_URL)
        }

    /** Leaving from the chat list stops a profile that a joined chat's row opened. */
    @Test
    fun leavingFromTheChatListStopsTheOpenProfile() =
        withChatList { chats ->
            chats.report(invited.accepted())
            openFromRow(chats)
            checks.await(PICTURE_URL, BANNER_URL)

            checks.startOver { chats.report(invited.left()) }
            assertHeld()
        }

    /** A recreated screen keeps a left chat's profile held before the chat and the chat list are back. */
    @Test
    fun recreatedProfileOfALeftChatStaysHeld() {
        recreateProfileOf(invited.left())
        assertHeld()
    }

    /**
     * The same moment for a joined chat: nobody can say yet that the user is still in it, and then MDK's rows do. The
     * banner is still drawn from before, so only the picture has to load again.
     */
    @Test
    fun recreatedProfileOfAJoinedChatLoadsOnceTheChatListIsBack() =
        withChatList { chats ->
            recreateProfileOf(invited.accepted())
            assertHeld()
            composeRule.runOnIdle { chats.report(invited.accepted()) }
            checks.await(PICTURE_URL)
        }

    /** The same person opened from outside the chat loads both images, with the left chat still open. */
    @Test
    fun profileOpenedFromElsewhereStillLoads() {
        show(invited.left())
        composeRule.runOnIdle { invited.state.presentAccountProfileAsync(INVITER) }
        awaitProfile()
        checks.await(PICTURE_URL, BANNER_URL)
    }

    /** Another member removes the user while the profile is open, invites them again, and they join. */
    @Test
    fun aRemovalHoldsTheOpenProfileUntilTheUserIsBack() {
        val chat = openFromChat(invited.accepted())
        checks.await(PICTURE_URL, BANNER_URL)
        checks.startOver { chat.applyGroupState(invited.removed()) }
        assertHeld()
        composeRule.runOnIdle { chat.applyGroupState(invited.reinvited()) }
        assertHeld()

        composeRule.runOnIdle { scope.launch { chat.acceptInvite(notify = false) } }
        checks.await(PICTURE_URL, BANNER_URL)
    }

    /** Opened from a message in a chat the user was removed from, the profile asks for nothing. */
    @Test
    fun profileOpenedFromAChatTheUserWasRemovedFromRequestsNothing() {
        openFromChat(invited.removed())
        assertHeld()
    }

    /** No address remembers what a left chat was refused, so a joined chat's profile loads both images at once. */
    @Test
    fun whatALeftChatWasRefusedLoadsFromAJoinedOne() {
        val left = invited.conversation(invited.left()).also { conversation = it }
        val joined = invited.conversation(invited.accepted().copy(groupIdHex = "88".repeat(32)))
        var open by mutableStateOf(left)
        composeRule.setContent { invited.Shell(open) {} }
        composeRule.runOnIdle { invited.state.openSenderProfile(left, INVITER) }
        assertHeld()

        composeRule.runOnIdle {
            invited.state.clearPresentedProfile()
            open = joined
            invited.state.openSenderProfile(joined, INVITER)
        }
        awaitProfile()
        checks.await(PICTURE_URL, BANNER_URL)
        joined.onCleared()
    }

    /** The chat after the user joined it a second time. */
    private fun joinedAgain(): AppGroupRecordFfi = invited.reinvited().copy(pendingConfirmation = false)

    /** Opens the inviter's profile from a message in the chat of [group]. */
    private fun openFromChat(group: AppGroupRecordFfi): ConversationController {
        val chat = show(group)
        composeRule.runOnIdle { invited.state.openSenderProfile(chat, INVITER) }
        awaitProfile()
        return chat
    }

    /** Opens the inviter's profile through the row of the only chat in [chats], as a tap and a screen reader do. */
    private fun openFromRow(chats: ChatsController) {
        composeRule.setContent {
            invited.Shell(conversation = null) {
                val row = (chats.items + chats.archivedItems).single()
                ChatRow(row, invited.state, onClick = {}, onOpenProfile = invited.state::presentProfile)
            }
        }
        val label =
            ApplicationProvider
                .getApplicationContext<Context>()
                .getString(R.string.chat_list_search_open_profile)
        val action =
            composeRule
                .onNode(SemanticsMatcher("has $label") { row -> row.config.customActions().any { it.label == label } })
                .fetchSemanticsNode()
                .config
                .customActions()
                .first { it.label == label }
        composeRule.runOnIdle { action.action() }
        awaitProfile()
    }

    /** Opens the profile from the chat of [group] and restores it without that chat or a chat list. */
    private fun recreateProfileOf(group: AppGroupRecordFfi) {
        val chat = invited.conversation(group).also { conversation = it }
        var recreated = false
        val restoration = StateRestorationTester(composeRule)
        restoration.setContent { invited.Shell(conversation = chat.takeUnless { recreated }) {} }
        composeRule.runOnIdle { invited.state.openSenderProfile(chat, INVITER) }
        awaitProfile()
        checks.settle()
        recreated = true
        restoration.emulateSavedInstanceStateRestore()
        checks.startOver()
        awaitProfile()
    }

    /** Shows the conversation of [group] under the shell's profile layer. */
    private fun show(group: AppGroupRecordFfi): ConversationController {
        val chat = invited.conversation(group).also { conversation = it }
        composeRule.setContent { invited.Shell(chat) {} }
        return chat
    }

    /** Lets the chat list hear of [group] and its members as MDK reports them. */
    private fun ChatsController.report(group: AppGroupRecordFfi) {
        applyChatListRow(invited.chatListRow(group))
        foldGroupRecordForTest(group)
        applyLocalGroupDetails(group, checkNotNull(invited.row(group).memberSnapshot).members)
        recompute(scheduleBackgroundEnrichment = false)
    }

    /** Runs [check] with a chat list of the account attached to the app. */
    private fun withChatList(check: (ChatsController) -> Unit) {
        val chats = ChatsController(invited.state, ACCOUNT_REF, memberSnapshotLoader = { _, _ -> emptyList() })
        invited.state.attachChatsController(chats)
        try {
            check(chats)
        } finally {
            invited.state.attachChatsController(null)
            chats.onCleared()
        }
    }

    /** Waits for the profile, which can follow a key lookup. */
    private fun awaitProfile() {
        composeRule.waitUntil(timeoutMillis = 3_000L) {
            composeRule.onAllNodes(hasTestTag(PROFILE_SHEET_CONTENT_TAG)).fetchSemanticsNodes().size == 1
        }
    }

    /** Checks that the open profile asks for neither image. */
    private fun assertHeld() {
        awaitProfile()
        checks.assertNone()
    }

    /** The extra actions a screen reader offers on a node. */
    private fun SemanticsConfiguration.customActions() = getOrNull(SemanticsActions.CustomActions).orEmpty()
}
