package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.foldGroupRecordForTest
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.ACCOUNT
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.INVITER
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.OTHER_MEMBER
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.OTHER_PICTURE_URL
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.PICTURE_URL
import dev.ipf.whitenoise.android.ui.chats.PendingInviteAvatarFetchGuardTest
import dev.ipf.whitenoise.android.ui.chats.newchat.PeoplePickerStage.Companion.NONE
import dev.ipf.whitenoise.android.ui.chats.newchat.PeoplePickerStage.Companion.SEARCHED
import dev.ipf.whitenoise.android.ui.chats.newchat.PeoplePickerStage.Companion.lists
import dev.ipf.whitenoise.android.ui.chats.newchat.PeoplePickerStage.Companion.profiles
import dev.ipf.whitenoise.android.ui.common.FollowedPeople
import dev.ipf.whitenoise.android.ui.conversation.messages.openSenderProfile
import dev.ipf.whitenoise.android.ui.group.AddMemberSelectionSaver
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The lists of people the app builds from the chats. A person the user knows only from chats whose pictures stay with
 * their hosts shows initials there (#6279), and anyone known in another way keeps their picture. Someone no loaded chat
 * knows is covered by [UnknownPeoplePicturesTest].
 * [PendingInviteAvatarFetchGuardTest] is the gate that owns the rule.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h1000dp-mdpi")
class PeopleKnownFromChatsPicturesTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val pickers = PeoplePickerStage(composeRule)
    private val stage get() = pickers.stage
    private val fixture get() = stage.fixture
    private val checks get() = stage.checks

    /** Releases the chat, the chat list and the image loader. */
    @After
    fun tearDown() = pickers.close()

    /** Nobody from a group the user left loads in any list. */
    @Test
    fun peopleOfALeftChatAreNotRequested() {
        pickers.open { left() }
        assertEquals(lists.keys.associateWith { NONE }, pickers.requestsOfEveryList())
    }

    /** The same for a group another member removed the user from. */
    @Test
    fun peopleOfAChatTheUserWasRemovedFromAreNotRequested() {
        pickers.open { removed() }
        assertEquals(lists.keys.associateWith { NONE }, pickers.requestsOfEveryList())
    }

    /** The same for an invitation the user has not answered. */
    @Test
    fun peopleOfAnUnansweredInvitationAreNotRequested() {
        pickers.open { invitation() }
        assertEquals(lists.keys.associateWith { NONE }, pickers.requestsOfEveryList())
    }

    /** The same for a leave that waits for the relays, and for a left chat that is only in the archive. */
    @Test
    fun peopleOfAChatBeingLeftOrArchivedAreNotRequested() {
        pickers.open { leaving() }
        assertEquals(lists.keys.associateWith { NONE }, pickers.requestsOfEveryList())

        pickers.knownFrom(fixture.declined(), INVITER, OTHER_MEMBER)
        assertEquals(NONE, pickers.requestsOf("Contact picker", people = emptyList()) { pickers.search("Hana") })
    }

    /** The lists of a joined chat ask for exactly the pictures the tests above withhold. */
    @Test
    fun peopleOfAJoinedChatAreRequested() {
        pickers.open { accepted() }
        assertEquals(lists.keys.associateWith { setOf(PICTURE_URL, OTHER_PICTURE_URL) }, pickers.requestsOfEveryList())
    }

    /** Someone who is also in a chat the user joined loads, while the others of the left chat do not. */
    @Test
    fun aPersonWhoIsAlsoInAJoinedChatIsRequested() {
        pickers.open { left() }
        pickers.knownFrom(stage.otherGroup(), OTHER_MEMBER)
        assertEquals(lists.keys.associateWith { setOf(OTHER_PICTURE_URL) }, pickers.requestsOfEveryList())
    }

    /** Someone the user follows loads. */
    @Test
    fun aFollowedPersonIsRequested() {
        pickers.open { left() }
        pickers.followed = FollowedPeople.of(listOf(OTHER_MEMBER), ownAccountIdHex = ACCOUNT)
        assertEquals(lists.keys.associateWith { setOf(OTHER_PICTURE_URL) }, pickers.requestsOfEveryList())
    }

    /** Someone the user gave a nickname loads. */
    @Test
    fun aPersonWithANicknameIsRequested() {
        pickers.open { left() }
        composeRule.runOnIdle { fixture.state.setContactNickname(OTHER_MEMBER, "Hani") }
        val asked = pickers.requestsOfEveryList(people = listOf("Alice", "Hani"))
        assertEquals(lists.keys.associateWith { setOf(OTHER_PICTURE_URL) }, asked)
    }

    /** Start group, opened from the profile of a person in a left chat, lists that person and everyone else there. */
    @Test
    fun startGroupFromAHeldProfileRequestsNobody() {
        pickers.open { left() }
        composeRule.runOnIdle { fixture.state.openSenderProfile(stage.chat, INVITER) }
        composeRule.onNodeWithTag("person_profile.groups_hub").performScrollTo().performClick()
        composeRule.onNodeWithTag("person_profile.start_group").performScrollTo().performClick()
        composeRule.onNodeWithTag("new_group.person.$OTHER_MEMBER").assertExists()
        checks.assertNone()
    }

    /** A person picked from a list keeps their initials there, on the setup page and after the screen is recreated. */
    @Test
    fun aPickedPersonStaysOnInitials() {
        pickers.openChat { left() }
        val restoration = StateRestorationTester(composeRule)
        restoration.setContent {
            fixture.Shell(conversation = null) {
                NewGroupFlow(fixture.state, { _, _ -> }, {})
            }
        }
        composeRule.onNodeWithTag("new_group.person.$OTHER_MEMBER").performClick()
        restoration.emulateSavedInstanceStateRestore()
        checks.assertNone("the list")
        composeRule.onNodeWithTag("new_group.continue").performClick()
        checks.assertNone("the setup page")
        restoration.emulateSavedInstanceStateRestore()
        checks.assertNone("the setup page once recreated")
    }

    /** The same for the picker that adds people to a group, whose selection a recreated screen restores. */
    @Test
    fun aPickedContactStaysOnInitials() {
        pickers.openChat { left() }
        val restoration = StateRestorationTester(composeRule)
        restoration.setContent {
            fixture.Shell(conversation = null) {
                val selected = rememberSaveable(saver = AddMemberSelectionSaver) { mutableStateListOf() }
                ContactPickerScreen(fixture.state, "Add", selected, {}, {})
            }
        }
        composeRule.onNode(hasText("Hana")).performClick()
        checks.assertNone("the picked person")
        restoration.emulateSavedInstanceStateRestore()
        checks.assertNone("the restored selection")
    }

    /** A picked person is not listed again, and still their picture follows their chats on the setup page. */
    @Test
    fun aPickedPersonsPictureLoadsOnceTheChatAllowsIt() {
        pickers.openChat { left() }
        val restoration = StateRestorationTester(composeRule)
        restoration.setContent {
            fixture.Shell(conversation = null) {
                NewGroupFlow(fixture.state, { _, _ -> }, {})
            }
        }
        composeRule.onNodeWithTag("new_group.person.$OTHER_MEMBER").performClick()
        composeRule.onNodeWithTag("new_group.continue").performClick()
        restoration.emulateSavedInstanceStateRestore()
        checks.assertNone("before")

        pickers.knownFrom(fixture.accepted(), INVITER, OTHER_MEMBER)
        checks.await(OTHER_PICTURE_URL)
        checks.startOver { stage.knownFrom(fixture.left(), INVITER, OTHER_MEMBER) }
        checks.assertNone("the user left again")
    }

    /** The page that reviews picked people before they are added follows their chats the same way. */
    @Test
    fun aReviewedPersonsPictureFollowsTheChat() {
        pickers.openChat { left() }
        val picked = RecipientSearch.Candidate(OTHER_MEMBER, "Hana", "")
        composeRule.setContent {
            fixture.Shell(conversation = null) {
                val person = rememberGroupReviewPerson(fixture.state, picked)
                GroupReviewPersonAvatar(picked, person, 48.dp)
            }
        }
        checks.assertNone("before")
        pickers.knownFrom(fixture.accepted(), INVITER, OTHER_MEMBER)
        checks.await(OTHER_PICTURE_URL)
    }

    /** A profile opened from a list follows what the user knows the person from, so its images wait too. */
    @Test
    fun aProfileOpenedFromAListRequestsNothing() {
        pickers.open { left() }
        composeRule.runOnIdle { pickers.list = "New message" }
        composeRule.onNodeWithTag("creation.person.$INVITER").performTouchInput { longClick() }
        composeRule.onNodeWithTag("person_profile.avatar").assertExists()
        checks.assertNone()
    }

    /**
     * Someone the user looks up in the directory loads, as every public profile found that way does. The list offers
     * the directory only once MDK's search on this device ended, which can take longer than the rest of the page.
     */
    @Test
    fun aDirectoryResultIsRequested() {
        pickers.open { left() }
        SEARCHED.forEach { name ->
            val asked =
                pickers.requestsOf(name) {
                    pickers.deviceAnswers = CompletableDeferred()
                    pickers.search("Hana")
                    checks.assertNone("$name, before the lookup")
                    assertFalse("$name offers the directory too early", pickers.isOffered(DIRECTORY))
                    pickers.deviceAnswers.complete(Unit)
                    pickers.takeOffer(DIRECTORY)
                    checks.settleUntil("the directory is asked") { pickers.source.directoryStreams.isNotEmpty() }
                    val stream = pickers.source.directoryStreams.last()
                    stream.complete(profiles.last())
                }
            pickers.source.directoryStreams.clear()
            assertEquals(name, setOf(OTHER_PICTURE_URL), asked)
        }
    }

    /** Someone the user names by their key, typed or scanned, loads. */
    @Test
    fun aPersonFoundByTheirKeyIsRequested() {
        pickers.open { left() }
        SEARCHED.forEach { name ->
            assertEquals(name, setOf(OTHER_PICTURE_URL), pickers.requestsOf(name) { pickers.search(OTHER_MEMBER) })
        }
    }

    /** Pictures of a list that is closed again wait for their turn. Leaving the chat stops those of its people. */
    @Test
    fun aListsWaitingPicturesFollowTheChat() {
        pickers.open { accepted() }
        lists.keys.forEach { name ->
            val asked = pickers.waitingRequestsOf(name) { pickers.chats.foldGroupRecordForTest(fixture.leaving()) }
            assertEquals(name, NONE, asked)
        }
    }

    /** MDK can report the leave with the chat's row alone, while its record of the group still says member. */
    @Test
    fun aListsWaitingPicturesFollowTheRowAlone() {
        pickers.open { accepted() }
        lists.keys.forEach { name ->
            val leaving = fixture.chatListRow(fixture.leaving())
            val asked = pickers.waitingRequestsOf(name) { pickers.chats.applyChatListRow(leaving) }
            assertEquals(name, NONE, asked)
        }
    }

    /** Leaving a group nobody else is in, or one that is deleted at once, takes it off the list and out of MDK. */
    @Test
    fun aListsWaitingPicturesStopWhenTheChatIsDeleted() {
        pickers.open { accepted() }
        listOf(true, false).forEach { soleMember ->
            stage.native.soleMember = soleMember
            lists.keys.forEach { name ->
                val row = if (soleMember) fixture.accepted() else fixture.left()
                stage.storeInMdk(fixture.accepted(), row)
                val asked =
                    pickers.waitingRequestsOf(name) {
                        pickers.leaveAndDelete()
                    }
                assertEquals("$name, alone $soleMember", NONE, asked)
            }
        }
    }

    private companion object {
        const val DIRECTORY = "people.lookup.directory"
    }
}
