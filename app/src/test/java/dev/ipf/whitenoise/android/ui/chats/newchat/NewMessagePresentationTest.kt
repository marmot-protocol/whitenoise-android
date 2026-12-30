package dev.ipf.whitenoise.android.ui.chats.newchat

import android.content.Context
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.ui.common.FOLLOWED_PERSON_BADGE_TEST_TAG
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Real Material pointer/semantic behavior over the production presentation and already-merged recipient data. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w360dp-h1600dp-mdpi")
class NewMessagePresentationTest {
    @get:Rule val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val calls = mutableListOf<String>()
    private val person = RecipientSearch.Candidate("b".repeat(64), "Ada", "npub1ada", isFollowing = true)

    /** Agent discovery has its own action below Invite, and busy creation blocks it. */
    @Test fun agentDiscoveryIsBelowInviteAndUsesItsOwnCallback() {
        show()
        val inviteLabel = context.getString(R.string.new_message_invite_friend)
        val invite = composeRule.onNodeWithText(inviteLabel).fetchSemanticsNode()
        val agent = composeRule.onNodeWithTag("new_message.agentSettings").fetchSemanticsNode()
        org.junit.Assert.assertTrue(agent.boundsInRoot.top >= invite.boundsInRoot.bottom)
        composeRule.onNodeWithTag("new_message.agentSettings").performClick()
        assertEquals(listOf("agent"), calls)
    }

    @Test fun chatCreationDisablesEmptyQueryShortcuts() {
        show(creating = person.accountIdHex)
        composeRule.onNodeWithTag("new_message.agentSettings").assertIsNotEnabled()
        composeRule.onNodeWithText(context.getString(R.string.new_group)).assertIsNotEnabled()
        composeRule.onNodeWithText(context.getString(R.string.new_message_connect_qr)).assertIsNotEnabled()
    }

    /** The agent row becomes available again when its owner finishes invitation sharing. */
    @Test fun invitationSharingDisablesAgentDiscoveryUntilCompletion() {
        val sharing = mutableStateOf(true)
        show(inviteSharing = { sharing.value })
        composeRule.onNodeWithTag("new_message.agentSettings").assertIsNotEnabled()
        assertEquals(emptyList<String>(), calls)
        composeRule.runOnIdle { sharing.value = false }
        composeRule.onNodeWithTag("new_message.agentSettings").assertIsEnabled().performClick()
        assertEquals(listOf("agent"), calls)
    }

    /** Empty-query shortcuts invoke their distinct existing owners. */
    @Test fun emptyQueryOffersQuickActions() {
        show()
        composeRule.onNodeWithText(context.getString(R.string.new_group)).performClick()
        composeRule.onNodeWithText(context.getString(R.string.new_message_connect_qr)).performClick()
        composeRule.onNodeWithText(context.getString(R.string.new_message_invite_friend)).performClick()
        composeRule.onNodeWithText(context.getString(R.string.show_my_qr_code)).assertDoesNotExist()
        composeRule.onNodeWithText("New message").assertExists()
        assertEquals(listOf("group", "scan", "invite"), calls)
    }

    @Test
    @Config(qualifiers = "en-w360dp-h380dp-mdpi")
    fun typedResultsFitInAShortViewportAndClearingRestoresShortcuts() {
        val query = TextFieldState("Ada")
        show(query = query, fontScale = 2f)
        composeRule.onNodeWithTag("creation.person.${person.accountIdHex}").assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.new_group)).assertDoesNotExist()
        composeRule.onNodeWithTag("new_message.agentSettings").assertDoesNotExist()
        composeRule.runOnIdle { query.clearText() }
        composeRule.onNodeWithText(context.getString(R.string.new_group)).assertIsDisplayed()
    }

    /** A finished search that found nobody still offers to invite a friend. */
    @Test fun noResultsStillOffersContextualInvitation() {
        show(
            people = emptyList(),
            query = TextFieldState("No such person"),
            lookup = RecipientLookupFeedback(finished = RecipientSearchReach.Everywhere),
        )
        composeRule.onNodeWithText(context.getString(R.string.no_matches)).assertExists()
        composeRule.onNodeWithText(context.getString(R.string.new_message_invite_friend)).performClick()
        assertEquals(listOf("invite"), calls)
    }

    /** Material long-press opens the profile and does not also activate the chat tap callback. */
    @Test fun nativeLongPressAndTapAreIndependent() {
        show()
        composeRule.onNodeWithTag("creation.person.${person.accountIdHex}").performTouchInput { longClick() }
        assertEquals(listOf("profile"), calls)
        composeRule.onNodeWithTag("creation.person.${person.accountIdHex}").performClick()
        assertEquals(listOf("profile", "person"), calls)
    }

    /** Followed status is announced independently of grouping and is not a selection state. */
    @Test fun followedNativeRowPreservesRelationshipSemantics() {
        show()
        composeRule.onNodeWithTag("creation.person.${person.accountIdHex}").assert(
            SemanticsMatcher.expectValue(
                SemanticsProperties.StateDescription,
                context.getString(R.string.user_search_you_follow),
            ),
        )
        composeRule.onNodeWithTag(FOLLOWED_PERSON_BADGE_TEST_TAG, useUnmergedTree = true).assertExists()
    }

    /** A current create prevents new navigation or a second person activation. */
    @Test fun creatingDisablesActionsAndPeople() {
        show(creating = person.accountIdHex, query = TextFieldState("Ada"))
        composeRule.onNodeWithText(context.getString(R.string.new_group)).assertDoesNotExist()
        composeRule.onNodeWithTag("creation.person.${person.accountIdHex}").assertIsNotEnabled()
        composeRule.onNodeWithContentDescription(context.getString(R.string.clear)).assertIsNotEnabled()
    }

    /** Partial directory results never remove local matches; retry asks the directory again. */
    @Test fun partialSearchRetainsPeopleAndOffersRetry() {
        show(lookup = RecipientLookupFeedback(directoryIncomplete = true), query = TextFieldState("Ada"))
        composeRule.onNodeWithTag("creation.person.${person.accountIdHex}").assertExists()
        composeRule.onNodeWithTag("people.retry").performClick()
        assertEquals(listOf("directory"), calls)
    }

    /** Each action names who receives the query and starts only that lookup. */
    @Test fun offersNameTheirServiceAndRunSeparately() {
        show(
            people = emptyList(),
            query = TextFieldState("ada@example.com"),
            lookup =
                RecipientLookupFeedback(
                    offersDirectory = true,
                    offeredDomain = "example.com",
                    finished = RecipientSearchReach.Device,
                ),
        )
        composeRule.onNodeWithText(context.getString(R.string.user_search_device_empty)).assertExists()
        composeRule.onNodeWithText(context.getString(R.string.new_message_invite_friend)).assertExists()
        composeRule.onNodeWithText("Look up on example.com").performClick()
        composeRule.onNodeWithText("Search public directory (Vertex)").performClick()
        assertEquals(listOf("address", "directory"), calls)
    }

    /** A running lookup is not a completed empty search and never exposes a premature invitation. */
    @Test fun runningLookupDoesNotClaimNoMatches() {
        show(
            people = emptyList(),
            query = TextFieldState("Ada"),
            lookup = RecipientLookupFeedback(progress = RecipientLookupProgress.Directory),
        )
        composeRule.onNodeWithText(context.getString(R.string.no_matches)).assertDoesNotExist()
        composeRule.onNodeWithText(context.getString(R.string.new_message_invite_friend)).assertDoesNotExist()
        composeRule.onNodeWithText("Searching Vertex…").assertExists()
        composeRule.onNodeWithTag("people.lookup_cancel").performClick()
        assertEquals(listOf("cancel"), calls)
    }

    /** Known people stay tappable while an address's domain is asked. */
    @Test fun addressLookupKeepsPersonActionable() {
        show(
            query = TextFieldState("ada@example.com"),
            lookup = RecipientLookupFeedback(progress = RecipientLookupProgress.Address("example.com")),
        )
        composeRule.onNodeWithTag("creation.person.${person.accountIdHex}").performClick()
        composeRule.onNodeWithText("Asking example.com…").assertExists()
        assertEquals(listOf("person"), calls)
    }

    /** A directory failure names the service, even when the query is also an address. */
    @Test fun directoryFailureKeepsRowAndRetry() {
        show(query = TextFieldState("ada@example.com"), lookup = RecipientLookupFeedback(directoryFailed = true))
        composeRule.onNodeWithTag("creation.person.${person.accountIdHex}").assertExists()
        composeRule.onNodeWithText(context.getString(R.string.user_search_directory_failed, "Vertex")).assertExists()
        composeRule.onNodeWithTag("people.retry").performClick()
        assertEquals(listOf("directory"), calls)
    }

    /** A failed address lookup retries the address only and leaves the directory a separate choice. */
    @Test fun addressLookupFailureKeepsRowAndRetry() {
        show(
            query = TextFieldState("ada@example.com"),
            lookup = RecipientLookupFeedback(offersDirectory = true, addressFailed = true),
        )
        composeRule.onNodeWithTag("creation.person.${person.accountIdHex}").assertExists()
        composeRule.onNodeWithText(context.getString(R.string.user_search_address_unverified)).assertExists()
        composeRule.onNodeWithTag("people.lookup.directory").assertExists()
        composeRule.onNodeWithTag("people.retry_address").performClick()
        assertEquals(listOf("address"), calls)
    }

    /** A failed on-device search has its own retry and still allows the wider search. */
    @Test fun deviceFailureOffersItsOwnRetry() {
        show(
            people = emptyList(),
            query = TextFieldState("Ada"),
            lookup = RecipientLookupFeedback(offersDirectory = true, deviceFailed = true),
        )
        composeRule.onNodeWithText(context.getString(R.string.user_search_device_failed)).assertExists()
        composeRule.onNodeWithTag("people.retry_device").performClick()
        assertEquals(listOf("device"), calls)
    }

    /** Native canonical creation recovery shows Open chat and keeps the original diagnostics copy/retry callbacks. */
    @Test fun createdRecoveryKeepsRetryAndCopy() {
        val error =
            StartChatErrorUiState(
                "npub",
                "hex",
                AppText.Plain("Projection unavailable"),
                diagnosticReport = "Safe diagnostic",
                retryGroupIdHex = "canonical",
            )
        composeRule.setContent {
            WhiteNoiseTheme { Surface { StartChatErrorCard(error, { calls += "retryChat" }, {}, { calls += it }) } }
        }
        composeRule.onNodeWithText(context.getString(R.string.new_message_chat_created)).assertExists()
        composeRule.onNodeWithText(context.getString(R.string.new_message_open_chat)).performClick()
        composeRule.onNodeWithText(context.getString(R.string.copy)).performClick()
        assertEquals(listOf("retryChat", "Safe diagnostic"), calls)
    }

    @Test fun nameSearchShowsFollowedAndDiscoveredPeopleInOneList() {
        val discovered = person.copy(accountIdHex = "c".repeat(64), isFollowing = false, searchRadius = 1u)
        show(
            people = listOf(NewMessagePerson(person, null, null), NewMessagePerson(discovered, null, null)),
            query = TextFieldState("Ada"),
        )
        composeRule.onNodeWithText(context.getString(R.string.new_message_people)).assertExists()
        composeRule.onNodeWithText("Following").assertDoesNotExist()
        composeRule.onNodeWithText("Network results").assertDoesNotExist()
        composeRule.onNodeWithTag("creation.person.${person.accountIdHex}").assertExists()
        composeRule.onNodeWithTag("creation.person.${discovered.accountIdHex}").assertExists()
    }

    /** Narrow large text keeps a recovery action reachable by scrolling, with a native minimum touch target. */
    @Test
    @Config(qualifiers = "en-w280dp-h480dp-mdpi")
    fun largeTextRetryRemainsReachable() {
        composeRule.setUiOtherContent(fontScale = 2f) {
            NewMessageContent(
                queryState = TextFieldState("Ada"),
                people = emptyList(),
                lookup = RecipientLookupFeedback(directoryFailed = true),
                connectQrEnabled = true,
                creatingHex = null,
                error = null,
                actions =
                    NewMessageActions(
                        back = {},
                        newGroup = {},
                        scanQr = {},
                        invite = {},
                        lookup = recipientLookupActions(searchDirectory = { calls += "directory" }),
                        retryChat = {},
                        pasteRejected = {},
                        person = { _, _ -> },
                        profile = { _, _ -> },
                        copyError = {},
                    ),
                isValidNpub = { true },
            )
        }
        val retry = composeRule.onNodeWithTag("people.retry").performScrollTo()
        val bounds = retry.fetchSemanticsNode().boundsInRoot
        org.junit.Assert.assertTrue(bounds.height >= 48f)
        retry.performClick()
        assertEquals(listOf("directory"), calls)
    }

    /** Display fixtures supply no search engine or mutation success; callback tests use the production composables. */
    private fun show(
        lookup: RecipientLookupFeedback = RecipientLookupFeedback(),
        people: List<NewMessagePerson> = listOf(NewMessagePerson(person, "npub1ada", null)),
        creating: String? = null,
        query: TextFieldState = TextFieldState(),
        fontScale: Float = 1f,
        inviteSharing: () -> Boolean = { false },
    ) {
        composeRule.setUiOtherContent(fontScale = fontScale) {
            NewMessageContent(
                query,
                people,
                lookup,
                true,
                creating,
                null,
                NewMessageActions(
                    {},
                    { calls += "group" },
                    { calls += "scan" },
                    { calls += "invite" },
                    recipientLookupActions(
                        searchDirectory = { calls += "directory" },
                        lookUpAddress = { calls += "address" },
                        cancel = { calls += "cancel" },
                        retryDevice = { calls += "device" },
                    ),
                    { calls += "retryChat" },
                    {},
                    { _, _ -> calls += "person" },
                    { _, _ -> calls += "profile" },
                    {},
                    agentSettings = { calls += "agent" },
                ),
                isValidNpub = { true },
                inviteShareInProgress = inviteSharing(),
            )
        }
    }
}
