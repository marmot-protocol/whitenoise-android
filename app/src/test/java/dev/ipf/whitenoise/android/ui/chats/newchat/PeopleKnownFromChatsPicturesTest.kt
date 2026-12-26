package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.UserDirectorySearchResultFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.foldGroupRecordForTest
import dev.ipf.whitenoise.android.ui.chats.ChatPictureStage
import dev.ipf.whitenoise.android.ui.chats.HeldPictureDownloads
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.ACCOUNT
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.INVITER
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.OTHER_MEMBER
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.OTHER_PICTURE_URL
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.PICTURE_URL
import dev.ipf.whitenoise.android.ui.chats.PendingInviteAvatarFetchGuardTest
import dev.ipf.whitenoise.android.ui.common.FollowedPeople
import dev.ipf.whitenoise.android.ui.common.LocalFollowedPeople
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseEntityPickerSheet
import dev.ipf.whitenoise.android.ui.conversation.messages.openSenderProfile
import dev.ipf.whitenoise.android.ui.group.AddMemberSelectionSaver
import dev.ipf.whitenoise.android.ui.settings.rememberSettingsPeople
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The lists of people the app builds from the chats. A person the user knows only from chats whose pictures stay with
 * their hosts shows initials there (#6279), and anyone known in another way keeps their picture.
 * [PendingInviteAvatarFetchGuardTest] is the gate that owns the rule.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h1000dp-mdpi")
class PeopleKnownFromChatsPicturesTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val stage = ChatPictureStage(composeRule)
    private val elsewhere = HeldPictureDownloads(stage.scope)
    private val fixture get() = stage.fixture
    private val checks get() = stage.checks
    private val source = RecordingRecipientSearchSource { query -> profiles.filter { it.matches(query) } }
    private lateinit var chats: ChatsController
    private var followed by mutableStateOf(FollowedPeople.None)
    private var list by mutableStateOf<String?>(null)

    /** Lets held downloads end, then releases the chat, the chat list and the image loader. */
    @After
    fun tearDown() {
        elsewhere.release()
        stage.close()
    }

    /** Nobody from a group the user left loads in any list. */
    @Test
    fun peopleOfALeftChatAreNotRequested() {
        open { left() }
        assertEquals(lists.keys.associateWith { NONE }, requestsOfEveryList())
    }

    /** The same for a group another member removed the user from. */
    @Test
    fun peopleOfAChatTheUserWasRemovedFromAreNotRequested() {
        open { removed() }
        assertEquals(lists.keys.associateWith { NONE }, requestsOfEveryList())
    }

    /** The same for an invitation the user has not answered. */
    @Test
    fun peopleOfAnUnansweredInvitationAreNotRequested() {
        open { invitation() }
        assertEquals(lists.keys.associateWith { NONE }, requestsOfEveryList())
    }

    /** The same for a leave that waits for the relays, and for a left chat that is only in the archive. */
    @Test
    fun peopleOfAChatBeingLeftOrArchivedAreNotRequested() {
        open { leaving() }
        assertEquals(lists.keys.associateWith { NONE }, requestsOfEveryList())

        knownFrom(fixture.declined(), INVITER, OTHER_MEMBER)
        assertEquals(NONE, requestsOf("Contact picker") { search("Hana") })
    }

    /** The lists of a joined chat ask for exactly the pictures the tests above withhold. */
    @Test
    fun peopleOfAJoinedChatAreRequested() {
        open { accepted() }
        assertEquals(lists.keys.associateWith { setOf(PICTURE_URL, OTHER_PICTURE_URL) }, requestsOfEveryList())
    }

    /** Someone who is also in a chat the user joined loads, while the others of the left chat do not. */
    @Test
    fun aPersonWhoIsAlsoInAJoinedChatIsRequested() {
        open { left() }
        knownFrom(stage.otherGroup(), OTHER_MEMBER)
        assertEquals(lists.keys.associateWith { setOf(OTHER_PICTURE_URL) }, requestsOfEveryList())
    }

    /** Someone the user follows loads. */
    @Test
    fun aFollowedPersonIsRequested() {
        open { left() }
        followed = FollowedPeople.of(listOf(OTHER_MEMBER), ownAccountIdHex = ACCOUNT)
        assertEquals(lists.keys.associateWith { setOf(OTHER_PICTURE_URL) }, requestsOfEveryList())
    }

    /** Someone the user gave a nickname loads. */
    @Test
    fun aPersonWithANicknameIsRequested() {
        open { left() }
        composeRule.runOnIdle { fixture.state.setContactNickname(OTHER_MEMBER, "Hani") }
        assertEquals(lists.keys.associateWith { setOf(OTHER_PICTURE_URL) }, requestsOfEveryList())
    }

    /** Start group, opened from the profile of a person in a left chat, lists that person and everyone else there. */
    @Test
    fun startGroupFromAHeldProfileRequestsNobody() {
        open { left() }
        composeRule.runOnIdle { fixture.state.openSenderProfile(stage.chat, INVITER) }
        composeRule.onNodeWithTag("person_profile.groups_hub").performScrollTo().performClick()
        composeRule.onNodeWithTag("person_profile.start_group").performScrollTo().performClick()
        composeRule.onNodeWithTag("new_group.person.$OTHER_MEMBER").assertExists()
        checks.assertNone()
    }

    /** A person picked from a list keeps their initials there, on the setup page and after the screen is recreated. */
    @Test
    fun aPickedPersonStaysOnInitials() {
        openChat { left() }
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
        openChat { left() }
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

    /** A profile opened from a list belongs to the chat the person is known from, so its images wait too. */
    @Test
    fun aProfileOpenedFromAListRequestsNothing() {
        open { left() }
        composeRule.runOnIdle { list = "New message" }
        composeRule.onNodeWithTag("creation.person.$INVITER").performTouchInput { longClick() }
        composeRule.onNodeWithTag("person_profile.avatar").assertExists()
        checks.assertNone()
    }

    /** Searching this device finds the same person by their stored profile, which is no reason to load the picture. */
    @Test
    fun aSearchOnThisDeviceRequestsNothing() {
        open { left() }
        SEARCHED.forEach { name -> assertEquals(name, NONE, requestsOf(name) { search("Hana") }) }
    }

    /** Someone the user looks up in the directory loads, as every public profile found that way does. */
    @Test
    fun aDirectoryResultIsRequested() {
        open { left() }
        SEARCHED.forEach { name ->
            val asked =
                requestsOf(name) {
                    search("Hana")
                    composeRule.onNodeWithTag("people.lookup.directory").performScrollTo().performClick()
                    checks.settleUntil("the directory is asked") { source.directoryStreams.isNotEmpty() }
                    source.directoryStreams.last().complete(profiles.last())
                }
            source.directoryStreams.clear()
            assertEquals(name, setOf(OTHER_PICTURE_URL), asked)
        }
    }

    /** Someone the user names by their key, typed or scanned, loads. */
    @Test
    fun aPersonFoundByTheirKeyIsRequested() {
        open { left() }
        SEARCHED.forEach { name ->
            assertEquals(name, setOf(OTHER_PICTURE_URL), requestsOf(name) { search(OTHER_MEMBER) })
        }
    }

    /** Pictures of a list that is closed again wait for their turn. Leaving the chat stops those of its people. */
    @Test
    fun aListsWaitingPicturesFollowTheChat() {
        open { accepted() }
        lists.keys.forEach { name ->
            assertEquals(name, NONE, waitingRequestsOf(name) { chats.foldGroupRecordForTest(fixture.leaving()) })
        }
    }

    /** MDK can report the leave with the chat's row alone, while its record of the group still says member. */
    @Test
    fun aListsWaitingPicturesFollowTheRowAlone() {
        open { accepted() }
        lists.keys.forEach { name ->
            val asked = waitingRequestsOf(name) { chats.applyChatListRow(fixture.chatListRow(fixture.leaving())) }
            assertEquals(name, NONE, asked)
        }
    }

    /** Leaving a group nobody else is in, or one that is deleted at once, takes it off the list and out of MDK. */
    @Test
    fun aListsWaitingPicturesStopWhenTheChatIsDeleted() {
        open { accepted() }
        listOf(true, false).forEach { soleMember ->
            stage.native.soleMember = soleMember
            lists.keys.forEach { name ->
                val row = if (soleMember) fixture.accepted() else fixture.left()
                stage.storeInMdk(fixture.accepted(), row)
                val asked =
                    waitingRequestsOf(name) {
                        val leave = stage.scope.launch { chats.leaveAndDeleteFromChatList(InvitedProfileFixture.GROUP) }
                        checks.settleUntil("the leave is over") { leave.isCompleted }
                        assertEquals("MDK deleted the group", null, stage.native.group)
                    }
                assertEquals("$name, alone $soleMember", NONE, asked)
            }
        }
    }

    /** What the closed list [name] of a joined chat asked for when its turn came after [change] ran. */
    private fun waitingRequestsOf(
        name: String,
        change: () -> Unit,
    ): Set<String> {
        composeRule.runOnIdle { list = null }
        knownFrom(fixture.accepted(), INVITER, OTHER_MEMBER)
        checks.settle()
        checks.startOver()
        checks.takeEverySlot(elsewhere)
        composeRule.runOnIdle { list = name }
        val pictures = listOf(PICTURE_URL, OTHER_PICTURE_URL)
        checks.settleUntil("both people's pictures wait") { pictures.all(AvatarImageLoader::isInFlightForTest) }
        composeRule.runOnIdle { list = null }
        checks.settle()
        change()
        elsewhere.release()
        checks.settleUntil("both downloads had their turn") { pictures.none(AvatarImageLoader::isInFlightForTest) }
        checks.settle()
        return checks.all() - HeldPictureDownloads.urls
    }

    /** What each of [lists] asked for. */
    private fun requestsOfEveryList(): Map<String, Set<String>> = lists.keys.associateWith { requestsOf(it) }

    /** What the list [name] asked for once it shows its people and [use] ran. */
    private fun requestsOf(
        name: String,
        use: () -> Unit = {},
    ): Set<String> {
        composeRule.runOnIdle { list = null }
        checks.settle()
        checks.startOver()
        composeRule.runOnIdle { list = name }
        checks.settle()
        use()
        checks.settle()
        return checks.all()
    }

    /** Types [text] into the open list's search and waits for its answer. */
    private fun search(text: String) {
        checks.startOver()
        composeRule.onNode(hasSetTextAction()).performTextReplacement(text)
        checks.settle()
        checks.settleUntil("the search found Hana") {
            composeRule.onAllNodes(hasText("Hana")).fetchSemanticsNodes().isNotEmpty()
        }
    }

    /**
     * Opens the chat list with [group], whose people the account knows, and draws whichever [list] a test names. A list
     * belongs to no chat, so it is drawn beside the open one.
     */
    private fun open(group: InvitedProfileFixture.() -> AppGroupRecordFfi) {
        openChat(group)
        composeRule.setContent {
            fixture.Shell(stage.chat) {
                CompositionLocalProvider(
                    LocalFollowedPeople provides followed,
                    LocalRecipientSearchSource provides source,
                ) {
                    list?.let { name -> key(name) { lists.getValue(name)(fixture.state) } }
                }
            }
        }
        checks.settle()
    }

    /** Opens the chat list with [group] and draws nothing yet. */
    private fun openChat(group: InvitedProfileFixture.() -> AppGroupRecordFfi) {
        val chat = stage.open(direct = false, image = elsewhere::answer, otherMemberKnown = true, group = group)
        chats = stage.attachChatList(chat.group)
        knownFrom(chat.group, INVITER, OTHER_MEMBER)
    }

    /** Lets the chat list hold [group] with [people] and the user. */
    private fun knownFrom(
        group: AppGroupRecordFfi,
        vararg people: String,
    ) = composeRule.runOnIdle { stage.knownFrom(group, *people) }

    private companion object {
        val NONE = emptySet<String>()

        /** What MDK stores about the two people of the chat, and answers a search on this device with. */
        val profiles = listOf(profile(INVITER, "Alice", PICTURE_URL), profile(OTHER_MEMBER, "Hana", OTHER_PICTURE_URL))

        /** One published profile as a search returns it. */
        fun profile(
            person: String,
            name: String,
            picture: String,
        ): UserDirectorySearchResultFfi {
            val found = searchRow(person, name)
            return found.copy(profile = found.profile?.copy(picture = picture))
        }

        /** Whether this profile answers [query]. */
        fun UserDirectorySearchResultFfi.matches(query: String) =
            profile
                ?.displayName
                .orEmpty()
                .contains(query, ignoreCase = true)

        /** The lists with a search of their own. */
        val SEARCHED = listOf("New message", "New group", "Contact picker")

        /** Every screen that lists the people from the user's chats. */
        val lists: Map<String, @Composable (WhiteNoiseAppState) -> Unit> =
            mapOf(
                "New message" to { NewMessageScreen(it, {}, {}, { _, _ -> }) },
                "New group" to { NewGroupRecipientPickerScreen(it, remember { noSelection() }, {}, {}) },
                "Contact picker" to { ContactPickerScreen(it, "Add", remember { noSelection() }, {}, {}) },
                "Settings" to { state ->
                    WhiteNoiseEntityPickerSheet(
                        title = "People",
                        items = rememberSettingsPeople(state),
                        selectedIds = emptySet(),
                        multiple = true,
                        onDismiss = {},
                        onSelect = {},
                    )
                },
            )

        /** An empty selection for a picker. */
        fun noSelection() = mutableStateListOf<RecipientSearch.Candidate>()
    }
}
