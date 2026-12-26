package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.UserDirectorySearchResultFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.chats.ChatPictureStage
import dev.ipf.whitenoise.android.ui.chats.HeldPictureDownloads
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.INVITER
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.INVITER_NPUB
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.OTHER_MEMBER
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.OTHER_NPUB
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.OTHER_PICTURE_URL
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.PICTURE_URL
import dev.ipf.whitenoise.android.ui.common.FollowedPeople
import dev.ipf.whitenoise.android.ui.common.LocalFollowedPeople
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseEntityPickerSheet
import dev.ipf.whitenoise.android.ui.settings.rememberSettingsPeople
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals

/**
 * The app's lists of people over one chat list, with every real picture request recorded. MDK has the profiles of Alice
 * and Hana stored and finds both by name, whatever the chats say about them.
 */
internal class PeoplePickerStage(
    private val composeRule: ComposeContentTestRule,
) {
    val stage = ChatPictureStage(composeRule)
    private val checks get() = stage.checks

    /** When MDK answers a search on this device: at once, unless a test holds the answer back. */
    @Volatile var deviceAnswers = CompletableDeferred(Unit)

    /** MDK's searches: on this device, in the directory and by address. */
    val source =
        RecordingRecipientSearchSource { query ->
            deviceAnswers.await()
            profiles.filter { it.matches(query) }
        }

    /** The chat list the pickers read. */
    lateinit var chats: ChatsController
        private set

    /** Whom the user follows. */
    var followed by mutableStateOf(FollowedPeople.None)

    /** The list on the screen, by its name in [lists]. */
    var list by mutableStateOf<String?>(null)

    /** Releases the chat, the chat list and the image loader. */
    fun close() = stage.close()

    /**
     * Opens the chat list with [group], whose [people] have been read, and draws whichever [list] a test names. A list
     * belongs to no chat, so it is drawn beside the open one.
     */
    fun open(
        people: List<String> = listOf(INVITER, OTHER_MEMBER),
        otherAccount: Boolean = false,
        group: InvitedProfileFixture.() -> AppGroupRecordFfi,
    ) {
        openChat(people, otherAccount, group)
        composeRule.setContent {
            CompositionLocalProvider(
                LocalFollowedPeople provides followed,
                LocalRecipientSearchSource provides source,
            ) {
                stage.fixture.Shell(stage.chat) {
                    list?.let { name -> key(name) { lists.getValue(name)(stage.fixture.state) } }
                }
            }
        }
        checks.settle()
    }

    /** Opens the chat list with [group], whose [people] have been read, and draws nothing yet. */
    fun openChat(
        people: List<String> = listOf(INVITER, OTHER_MEMBER),
        otherAccount: Boolean = false,
        group: InvitedProfileFixture.() -> AppGroupRecordFfi,
    ) {
        val chat =
            stage.open(
                direct = false,
                image = stage.elsewhere::answer,
                otherMemberKnown = true,
                otherAccount = otherAccount,
                group = group,
            )
        attach(chat.group, people)
    }

    /** Replaces the chat list with one of [accountRef] that holds [group], whose [people] have been read. */
    fun attach(
        group: AppGroupRecordFfi,
        people: List<String>,
        accountRef: String = InvitedProfileFixture.ACCOUNT_REF,
    ) = composeRule.runOnIdle {
        chats = stage.attachChatList(group, accountRef)
        stage.knownFrom(group, *people.toTypedArray())
    }

    /** Lets the chat list hold [group] with [people] and the user. */
    fun knownFrom(
        group: AppGroupRecordFfi,
        vararg people: String,
    ) = composeRule.runOnIdle { stage.knownFrom(group, *people) }

    /** Leaves the chat and waits until MDK has deleted it. */
    fun leaveAndDelete() {
        val leave = stage.scope.launch { chats.leaveAndDeleteFromChatList(InvitedProfileFixture.GROUP) }
        checks.settleUntil("the leave is over") { leave.isCompleted }
        assertEquals("MDK deleted the group", null, stage.native.group)
    }

    /** What the closed list [name] of a joined chat asked for when its turn came after [change] ran. */
    fun waitingRequestsOf(
        name: String,
        change: () -> Unit,
    ): Set<String> {
        composeRule.runOnIdle { list = null }
        knownFrom(stage.fixture.accepted(), INVITER, OTHER_MEMBER)
        checks.startOver()
        checks.takeEverySlot()
        composeRule.runOnIdle { list = name }
        val pictures = listOf(PICTURE_URL, OTHER_PICTURE_URL)
        checks.settleUntil("both people's pictures wait") { pictures.all(AvatarImageLoader::isInFlightForTest) }
        composeRule.runOnIdle { list = null }
        checks.settle()
        change()
        checks.settle()
        checks.giveBackEverySlot()
        return checks.all() - HeldPictureDownloads.urls
    }

    /** What each of [lists] asked for once it shows [people]. */
    fun requestsOfEveryList(people: List<String> = listOf("Alice", "Hana")): Map<String, Set<String>> =
        lists.keys.associateWith { name ->
            requestsOf(name, people)
        }

    /** What the list [name] asked for once it shows [people] and [use] ran. */
    fun requestsOf(
        name: String,
        people: List<String> = listOf("Alice", "Hana"),
        use: () -> Unit = {},
    ): Set<String> {
        composeRule.runOnIdle { list = null }
        checks.startOver()
        composeRule.runOnIdle { list = name }
        checks.settleUntil("$name lists its people") { people.all(::isListed) }
        use()
        checks.settle()
        return checks.all()
    }

    /** What each list with a search asked for once the user typed the plain name of Hana, whom it calls [title]. */
    fun requestsForATypedName(title: String = "Hana"): Map<String, Set<String>> =
        SEARCHED.associateWith { name -> requestsOf(name, people = emptyList()) { search("Han", title) } }

    /**
     * Types [text] into the open list's search and waits until Hana, by her [title], is the only one it found. The
     * chats alone can name her, so MDK was asked by then too, and its answer may still be on its way.
     */
    fun search(
        text: String,
        title: String = "Hana",
    ) {
        checks.startOver()
        source.deviceQueries.clear()
        composeRule.onNode(hasSetTextAction()).performTextReplacement(text)
        // A key names its person, so it is not a name MDK looks for.
        if (text != OTHER_MEMBER) checks.settleUntil("MDK is asked for the name") { text in source.deviceQueries }
        checks.settleUntil("the search found Hana alone") { isListed(title) && !isListed("Alice") }
    }

    /** Looks up Hana's address in the open list, whose domain answers with her key. */
    fun lookUpAddress() {
        source.addressAnswers.trySend(OTHER_MEMBER)
        composeRule.onNode(hasSetTextAction()).performTextReplacement("hana@elsewhere.example")
        takeOffer("people.lookup.address")
        checks.settleUntil("the address belongs to Hana") { isListed("Hana") }
    }

    /** Taps [offer] once the open list makes it, which is after the search on this device ended. */
    fun takeOffer(offer: String) {
        checks.settleUntil("$offer is offered") { isOffered(offer) }
        composeRule.onNodeWithTag(offer).performScrollTo().performClick()
    }

    /** Whether the open list offers to look further by [offer]. */
    fun isOffered(offer: String): Boolean =
        composeRule.onAllNodes(hasTestTag(offer)).fetchSemanticsNodes().isNotEmpty()

    /** The row of [person], whose name the search field can hold as well. */
    fun rowOf(person: String): SemanticsMatcher = hasText(person) and hasSetTextAction().not()

    /** Whether the open list has a row of [person]. */
    private fun isListed(person: String): Boolean {
        val rows = composeRule.onAllNodes(rowOf(person))
        return rows.fetchSemanticsNodes().isNotEmpty()
    }

    companion object {
        val NONE = emptySet<String>()

        /** What MDK stores about the two people of the chat, and answers a search on this device with. */
        val profiles =
            listOf(
                profile(INVITER, INVITER_NPUB, "Alice", PICTURE_URL),
                profile(OTHER_MEMBER, OTHER_NPUB, "Hana", OTHER_PICTURE_URL),
            )

        /** One published profile as a search returns it. */
        private fun profile(
            person: String,
            npub: String,
            name: String,
            picture: String,
        ): UserDirectorySearchResultFfi {
            val found = searchRow(person, name).copy(npub = npub)
            return found.copy(profile = found.profile?.copy(picture = picture))
        }

        /** Whether this profile answers [query]. */
        private fun UserDirectorySearchResultFfi.matches(query: String) =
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
        private fun noSelection() = mutableStateListOf<RecipientSearch.Candidate>()
    }
}
