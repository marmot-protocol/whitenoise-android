package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.ACCOUNT
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.FOURTH_MEMBER
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.INVITER
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.OTHER_ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.OTHER_MEMBER
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.OTHER_PICTURE_URL
import dev.ipf.whitenoise.android.ui.chats.PendingInviteAvatarFetchGuardTest
import dev.ipf.whitenoise.android.ui.chats.newchat.PeoplePickerStage.Companion.NONE
import dev.ipf.whitenoise.android.ui.chats.newchat.PeoplePickerStage.Companion.SEARCHED
import dev.ipf.whitenoise.android.ui.common.FollowedPeople
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * What the pickers do with Hana when the user types her plain name and no loaded chat of the account knows her. MDK
 * finds everyone whose profile it has stored, so she can be from a chat the user left that the list does not show, and
 * her picture waits for a reason to load (#6279). The chats the account does have are with someone who published no
 * picture, so every request is hers. [PendingInviteAvatarFetchGuardTest] is the gate that owns the rule.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h1000dp-mdpi")
class UnknownPeoplePicturesTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val pickers = PeoplePickerStage(composeRule)
    private val stage get() = pickers.stage
    private val fixture get() = stage.fixture
    private val checks get() = stage.checks

    /** Releases the chat, the chat list and the image loader. */
    @After
    fun tearDown() = pickers.close()

    /** The members of a left chat in the list are read later than the chat, and reading them changes nothing. */
    @Test
    fun aNameFromALeftChatRequestsNothingBeforeAndAfterItsMembersAreRead() {
        pickers.open(people = emptyList()) { left() }
        assertEquals("not read", nothing, pickers.requestsForATypedName())
        pickers.knownFrom(fixture.left(), INVITER, OTHER_MEMBER)
        assertEquals("read", nothing, pickers.requestsForATypedName())
    }

    /** The left chat is not among the loaded ones, which are a window of the whole list. */
    @Test
    fun aNameFromAChatOutsideTheLoadedListRequestsNothing() {
        pickers.open { left() }
        pickers.attach(stage.otherGroup(), listOf(FOURTH_MEMBER))
        assertEquals(nothing, pickers.requestsForATypedName())
    }

    /** Deleting the left chat on this device takes it off the list, while MDK keeps the profiles of its members. */
    @Test
    fun aNameFromADeletedChatRequestsNothing() {
        pickers.open { left() }
        stage.storeInMdk(fixture.accepted(), fixture.left())
        pickers.leaveAndDelete()
        assertEquals(nothing, pickers.requestsForATypedName())
    }

    /** MDK's profiles are shared by every account on the device, but the other account's chats are not this one's. */
    @Test
    fun aNameFromAChatOfAnotherAccountRequestsNothing() {
        pickers.open(otherAccount = true) { left() }
        listOf(fixture.left(), fixture.accepted()).forEach { theirs ->
            pickers.attach(theirs, listOf(INVITER, OTHER_MEMBER), OTHER_ACCOUNT_REF)
            assertEquals("while their list is attached", nothing, pickers.requestsForATypedName())
            pickers.attach(stage.otherGroup(), listOf(FOURTH_MEMBER))
            assertEquals("while the own list is attached", nothing, pickers.requestsForATypedName())
        }
    }

    /** Someone the user follows loads, whatever the chats know. */
    @Test
    fun aFollowedNameIsRequested() {
        pickers.open(people = emptyList()) { left() }
        pickers.followed = FollowedPeople.of(listOf(OTHER_MEMBER), ownAccountIdHex = ACCOUNT)
        assertEquals(theirPicture, pickers.requestsForATypedName())
    }

    /** Someone the user gave a nickname loads, whatever the chats know. */
    @Test
    fun aNameWithANicknameIsRequested() {
        pickers.open(people = emptyList()) { left() }
        composeRule.runOnIdle { fixture.state.setContactNickname(OTHER_MEMBER, "Hani") }
        assertEquals(theirPicture, pickers.requestsForATypedName(title = "Hani"))
    }

    /** Someone the user names by their key or looks up by their address loads, whatever the chats know. */
    @Test
    fun aLookupByKeyOrAddressIsRequested() {
        pickers.open(people = emptyList()) { left() }
        SEARCHED.forEach { name ->
            val byKey = pickers.requestsOf(name, people = emptyList()) { pickers.search(OTHER_MEMBER) }
            assertEquals("$name by key", setOf(OTHER_PICTURE_URL), byKey)
            val byAddress = pickers.requestsOf(name, people = emptyList()) { pickers.lookUpAddress() }
            assertEquals("$name by address", setOf(OTHER_PICTURE_URL), byAddress)
        }
    }

    /** The row that shows initials gets its picture in place, as soon as a joined chat with that person is loaded. */
    @Test
    fun theInitialsBecomeThePictureOnceAJoinedChatIsLoaded() {
        pickers.open(people = emptyList()) { left() }
        SEARCHED.forEach { name ->
            pickers.knownFrom(stage.otherGroup(), FOURTH_MEMBER)
            assertEquals(name, NONE, pickers.requestsOf(name, people = emptyList()) { pickers.search("Hana") })
            pickers.knownFrom(stage.otherGroup(), FOURTH_MEMBER, OTHER_MEMBER)
            checks.await(OTHER_PICTURE_URL)
        }
    }

    /** The profile behind such a row follows the same rule, also once it is the only thing on the screen. */
    @Test
    fun theProfileOpenedFromATypedNameWaitsForAJoinedChatToo() {
        pickers.open(people = emptyList()) { left() }
        SEARCHED.forEach { name ->
            pickers.knownFrom(stage.otherGroup(), FOURTH_MEMBER)
            pickers.requestsOf(name, people = emptyList()) { pickers.search("Hana") }
            openTheirProfile()
            checks.assertNone(name)
            pickers.knownFrom(stage.otherGroup(), FOURTH_MEMBER, OTHER_MEMBER)
            checks.await(OTHER_PICTURE_URL)
            composeRule.runOnIdle { fixture.state.clearPresentedProfile() }
        }
    }

    /** The profile of someone the user looked up loads. */
    @Test
    fun theProfileOfALookedUpPersonIsRequested() {
        pickers.open(people = emptyList()) { left() }
        SEARCHED.forEach { name ->
            pickers.requestsOf(name, people = emptyList()) { pickers.search(OTHER_MEMBER) }
            openTheirProfile()
            checks.await(OTHER_PICTURE_URL)
            composeRule.runOnIdle { fixture.state.clearPresentedProfile() }
        }
    }

    /** Opens Hana's profile from her row and closes the list behind it, so only the profile can still ask. */
    private fun openTheirProfile() {
        composeRule.onNode(pickers.rowOf("Hana")).performTouchInput { longClick() }
        composeRule.onNodeWithTag("person_profile.avatar").assertExists()
        composeRule.runOnIdle { pickers.list = null }
        checks.startOver()
    }

    private companion object {
        /** No picker asked for a picture. */
        val nothing = SEARCHED.associateWith { NONE }

        /** Every picker asked for Hana's picture alone. */
        val theirPicture = SEARCHED.associateWith { setOf(OTHER_PICTURE_URL) }
    }
}
