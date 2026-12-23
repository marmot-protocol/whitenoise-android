package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/** Chat list search contacts a typed address's domain only after a tap on the row that names it (#6093). */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class ChatListAddressLookupTest {
    @get:Rule val composeRule = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val domains = RecordingDomains()
    private val app =
        WhiteNoiseAppState(
            context,
            DraftStore(UiOtherFixtures.NoDrafts),
            { reference -> ALICE_HEX.takeIf { reference == ALICE_NPUB } },
            emptyList(),
            "first",
            npubPresentationReader = { ALICE_NPUB },
            profileRefreshRequest = {},
        )
    private var query by mutableStateOf("")
    private var browsingAttachments by mutableStateOf(false)
    private lateinit var lookup: ChatListIdentifierLookup

    /** Typing and a long pause contact nobody; the tap sends the exact address and opens the person found. */
    @Test fun typingAnAddressSendsNothingUntilTheTap() {
        show()
        ADDRESS.indices.forEach { end -> type(ADDRESS.take(end + 1)) }
        composeRule.mainClock.advanceTimeBy(LONG_PAUSE_MILLIS)
        composeRule.waitForIdle()
        assertEquals(emptyList<String>(), domains.asked)
        composeRule.onNodeWithTag(CHAT_LIST_ADDRESS_LOOKUP_TAG).assertTextEquals("Look up on example.com")

        tapLookup()
        assertEquals(listOf(ADDRESS), domains.asked)
        answer(ALICE_HEX)
        awaitAlice()
    }

    /** A bare domain waits for the same tap, then asks for its root address. */
    @Test fun bareDomainSendsNothingUntilTheTap() {
        show()
        type("Example.com.")
        composeRule.mainClock.advanceTimeBy(LONG_PAUSE_MILLIS)
        composeRule.waitForIdle()
        assertEquals(emptyList<String>(), domains.asked)
        composeRule.onNodeWithTag(CHAT_LIST_ADDRESS_LOOKUP_TAG).assertTextEquals("Look up on example.com")
        tapLookup()
        assertEquals(listOf("_@example.com"), domains.asked)
    }

    /** A failure stays on screen without repeating itself, and Retry asks the domain again. */
    @Test fun failedLookupCanBeRetried() {
        show()
        type(ADDRESS)
        tapLookup()
        answer(null)
        composeRule
            .onNodeWithText(context.getString(R.string.chat_list_search_nip05_not_found, ADDRESS))
            .assertExists()
        assertEquals("a failure must not retry by itself", 1, domains.asked.size)

        composeRule.onNodeWithText(context.getString(R.string.retry)).performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(ADDRESS, ADDRESS), domains.asked)
        answer(ALICE_HEX)
        awaitAlice()
    }

    /** A second tap while the first request runs sends nothing more. */
    @Test fun repeatedTapsWhileLookingUpSendOneRequest() {
        show()
        type(ADDRESS)
        composeRule.runOnIdle {
            lookup.lookUp()
            lookup.lookUp()
        }
        composeRule.waitForIdle()
        assertEquals(listOf(ADDRESS), domains.asked)
    }

    /** Permission for one address never covers another, even at the same domain. */
    @Test fun editedTextNeedsItsOwnTapAndDropsTheLateAnswer() =
        assertTapDoesNotOutlive(
            change = { query = "bob@example.com" },
            restore = { query = ADDRESS },
        )

    /** Closing search forgets the tap, so the same address waits again on return. */
    @Test fun leavingSearchDropsTheLateAnswerAndTheTap() =
        assertTapDoesNotOutlive(
            change = {
                val open = GlobalSearchState(isOpen = true, query = query)
                query = GlobalSearchTransitions.closeSearch(open).query
            },
            restore = { query = ADDRESS },
        )

    /** A lookup one account asked for never answers in another. */
    @Test fun switchingAccountDropsTheLateAnswerAndTheTap() =
        assertTapDoesNotOutlive(
            change = { app.switchMediaSessionForTest("second") },
            restore = { app.switchMediaSessionForTest("first") },
        )

    /** Sign-out cancels the lookup and offers no new one while it runs. */
    @Test fun signingOutDropsTheLateAnswerAndOffersNoLookup() {
        assertTapDoesNotOutlive(
            change = { app.signOutInProgress = true },
            restore = { app.signOutInProgress = false },
            whileChanged = { composeRule.onNodeWithTag(CHAT_LIST_ADDRESS_LOOKUP_TAG).assertDoesNotExist() },
        )
    }

    /** A pasted key is decoded on the device, so it needs neither a tap nor a request. */
    @Test fun publicKeyResolvesWithoutATapOrARequest() {
        show()
        type(ALICE_NPUB)
        awaitAlice()
        assertEquals(emptyList<String>(), domains.asked)
    }

    /** A file name under Files & media is never taken for a domain. */
    @Test fun attachmentSearchNeverOffersToContactAFileName() {
        browsingAttachments = true
        show()
        type("notes.zip")
        composeRule.onNodeWithTag(CHAT_LIST_ADDRESS_LOOKUP_TAG).assertDoesNotExist()
        assertEquals(emptyList<String>(), domains.asked)
    }

    /** Holds a tapped lookup past cancellation, applies [change], and proves neither answer nor tap survives. */
    private fun assertTapDoesNotOutlive(
        change: () -> Unit,
        restore: () -> Unit,
        whileChanged: () -> Unit = {},
    ) {
        show()
        type(ADDRESS)
        tapLookup()
        composeRule.runOnIdle(change)
        composeRule.waitForIdle()
        whileChanged()
        answer(ALICE_HEX)
        assertTrue("${lookup.resolution}", lookup.resolution !is IdentifierResolution.Resolved)
        composeRule.onNodeWithTag("global.person.$ALICE_NPUB").assertDoesNotExist()

        composeRule.runOnIdle(restore)
        composeRule.waitForIdle()
        assertEquals(IdentifierResolution.LookupOffered("example.com"), lookup.resolution)
        assertEquals(listOf(ADDRESS), domains.asked)
    }

    /** Hosts the production lookup and result row around the search text. */
    private fun show() {
        composeRule.setUiOtherContent {
            lookup = rememberChatListIdentifierResolution(query, app, browsingAttachments, domains::resolve)
            Column {
                ChatListIdentifierResult(
                    lookup = lookup,
                    appState = app,
                    accountRef = null,
                    existingDirectChat = { null },
                    onOpenChat = {},
                    onOpenProfile = {},
                )
            }
        }
    }

    /** Replaces the search text and lets its effects start. */
    private fun type(text: String) {
        composeRule.runOnIdle { query = text }
        composeRule.waitForIdle()
    }

    /** Taps the row that names the domain. */
    private fun tapLookup() {
        composeRule.onNodeWithTag(CHAT_LIST_ADDRESS_LOOKUP_TAG).performClick()
        composeRule.waitForIdle()
    }

    /** Releases the newest request and lets its result reach the screen. */
    private fun answer(hex: String?) {
        composeRule.runOnIdle { domains.answers.last().complete(hex) }
        composeRule.waitForIdle()
    }

    /** Encoding the key hops to a background thread and back, so its return to the main looper is awaited. */
    private fun awaitAlice() {
        composeRule.waitUntil(TIMEOUT_MILLIS) {
            ShadowLooper.idleMainLooper()
            lookup.resolution == IdentifierResolution.Resolved(ALICE_NPUB, ALICE_HEX)
        }
        composeRule.onNodeWithTag("global.person.$ALICE_NPUB").assertExists()
    }

    /** Records every address sent out. Like a blocking request, it returns its answer even after cancellation. */
    private class RecordingDomains {
        val asked = mutableListOf<String>()
        val answers = mutableListOf<CompletableDeferred<String?>>()

        /** Stands in for the network request and stays open until the test answers it. */
        suspend fun resolve(address: String): String? {
            asked += address
            val answer = CompletableDeferred<String?>().also(answers::add)
            return withContext(NonCancellable) { answer.await() }
        }
    }

    private companion object {
        const val ADDRESS = "alice@example.com"
        const val LONG_PAUSE_MILLIS = 10_000L
        const val TIMEOUT_MILLIS = 5_000L
        val ALICE_HEX = "a".repeat(64)
        val ALICE_NPUB = "npub1" + "q".repeat(58)
    }
}
