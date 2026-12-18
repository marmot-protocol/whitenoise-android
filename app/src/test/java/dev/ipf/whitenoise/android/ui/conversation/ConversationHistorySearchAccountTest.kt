package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.mutableStateOf
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.core.ConversationSearchMatch
import dev.ipf.whitenoise.android.core.MessageSearchConstraints
import dev.ipf.whitenoise.android.search.GlobalSearchContentKind
import dev.ipf.whitenoise.android.search.GlobalSearchEpochBounds
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.MessageHidePreferences
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchTestFixtures.StoreReader
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchTestFixtures.record
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchTestFixtures.searchAttachment
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The full-history scan reads the conversation's bound account, not whichever account is active (#2873). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationHistorySearchAccountTest {
    private val group = conversationTimelineTestGroup()

    /** A notification-pinned conversation scans its own account while another account is still active. */
    @Test
    fun scanUsesTheConversationAccountNotTheActiveOne() =
        runTest {
            val appState = testAppState()
            val readAccounts = mutableListOf<String>()

            val result =
                searchConversationHistoryMatches(
                    appState = appState,
                    accountRef = PINNED_ACCOUNT,
                    groupIdHex = group.groupIdHex,
                    query = "needle",
                ) { account, _ ->
                    readAccounts += account
                    TimelinePageFfi(messages = emptyList(), hasMoreBefore = false, hasMoreAfter = false)
                }

            assertEquals(ConversationTimelineTestIds.ACCOUNT_REF, appState.activeAccountRef)
            assertEquals(listOf(PINNED_ACCOUNT, PINNED_ACCOUNT), readAccounts)
            assertEquals(emptyList<Any>(), result)
        }

    /** Without a bound account the scan fails instead of falling back to the active account. */
    @Test
    fun scanWithoutABoundAccountFailsRatherThanUsingTheActiveOne() =
        runTest {
            val readAccounts = mutableListOf<String>()

            val result =
                searchConversationHistoryMatches(
                    appState = testAppState(),
                    accountRef = null,
                    groupIdHex = group.groupIdHex,
                    query = "needle",
                ) { account, _ ->
                    readAccounts += account
                    TimelinePageFfi(messages = emptyList(), hasMoreBefore = false, hasMoreAfter = false)
                }

            assertNull(result)
            assertEquals(emptyList<String>(), readAccounts)
        }

    /** Filter-only history scans advance paired cursors and intersect all constraints, excluding expiry. */
    @Test
    fun filterOnlyScanUsesPairedPagesAndIntersectsSenderDateAndContent() =
        runTest {
            val eligible = timelineRecord("eligible", 30uL, "see https://example.com")
            val expired = eligible.copy(messageIdHex = "expired", retentionExpiresAt = 1uL)
            val wrongSender = eligible.copy(messageIdHex = "other", sender = "other")
            val old = timelineRecord("old", 10uL, "https://example.com")
            val seen = mutableListOf<Pair<ULong?, String?>>()
            val result =
                searchConversationHistoryMatches(
                    appState = testAppState(),
                    accountRef = PINNED_ACCOUNT,
                    groupIdHex = group.groupIdHex,
                    query = "",
                    constraints =
                        MessageSearchConstraints(
                            senderIds = setOf(eligible.sender.lowercase()),
                            dateBounds = GlobalSearchEpochBounds(20_000, 40_000),
                            contentKinds = setOf(GlobalSearchContentKind.LINKS),
                        ),
                ) { account, query ->
                    assertEquals(PINNED_ACCOUNT, account)
                    assertNull(query.search)
                    seen += query.before to query.beforeMessageId
                    if (query.before == null) {
                        TimelinePageFfi(listOf(eligible, expired, wrongSender), true, false)
                    } else {
                        TimelinePageFfi(listOf(old), false, false)
                    }
                }
            assertEquals(listOf(ConversationSearchMatch("eligible", 30uL)), result)
            assertEquals(listOf<Pair<ULong?, String?>>(null to null, 30uL to "eligible"), seen)
        }

    /** A contradictory sender restriction yields no match instead of silently broadening the request. */
    @Test
    fun impossibleFilterDoesNotFallBackToUnfilteredHistory() =
        runTest {
            val row = timelineRecord("row", 30uL, "needle")
            val result =
                searchConversationHistoryMatches(
                    appState = testAppState(),
                    accountRef = PINNED_ACCOUNT,
                    groupIdHex = group.groupIdHex,
                    query = "needle",
                    constraints = MessageSearchConstraints(senderIds = setOf("absent")),
                ) { _, _ -> TimelinePageFfi(listOf(row), false, false) }
            assertEquals(emptyList<ConversationSearchMatch>(), result)
        }

    /** Conversation history keeps matches beyond the separate home preview-text scan limit. */
    @Test
    fun fullHistoryNeedleMatchesBeyondTheHomePreviewTextLimit() =
        runTest {
            val row = timelineRecord("long", 30uL, "a".repeat(5_000) + " needle")
            val result =
                searchConversationHistoryMatches(
                    appState = testAppState(),
                    accountRef = PINNED_ACCOUNT,
                    groupIdHex = group.groupIdHex,
                    query = "needle",
                ) { _, _ -> TimelinePageFfi(listOf(row), false, false) }
            assertEquals(listOf(ConversationSearchMatch("long", 30uL)), result)
        }

    /** A successor group ID does not change the scoped cursor, even for messages in the same second. */
    @Test
    fun singleChatSearchAdvancesPastTheBoundaryFromASuccessorGroup() =
        runTest {
            val requested = "f".repeat(64)
            val successor = "0".repeat(64)
            val cursors = mutableListOf<String?>()
            val result =
                searchConversationHistoryMatches(testAppState(), PINNED_ACCOUNT, requested, "needle") { _, query ->
                    assertEquals(requested, query.groupIdHex)
                    if (query.search == null) {
                        TimelinePageFfi(emptyList(), false, false)
                    } else {
                        cursors += query.beforeMessageId
                        val ids = if (query.beforeMessageId == null) listOf("b", "c") else listOf("a")
                        val rows = ids.map { record(successor, it, at = 30uL, text = "needle") }
                        TimelinePageFfi(rows, query.beforeMessageId == null, false)
                    }
                }
            assertEquals(listOf(null, "b"), cursors)
            assertEquals(listOf("a", "b", "c"), result?.map { it.messageIdHex })
        }

    /** A later native page finds filename-only messages and respects local hides and the bound account. */
    @Test
    fun olderFilenamesUseTheBoundChatAndRespectLocalHides() =
        runTest {
            val appState = testAppState()
            val groupId = group.groupIdHex
            val hidden = "ab".repeat(32)
            val hideKey = requireNotNull(MessageHidePreferences.preferenceKey(PINNED_ACCOUNT, groupId))
            appState.hiddenMessageIdsByAccountGroup.getOrPut(hideKey) { mutableStateOf(setOf(hidden)) }
            val noise =
                List(130) { index ->
                    record(groupId, "noise-$index", at = 100uL + index.toULong(), text = "")
                        .copy(media = listOf(searchAttachment("unrelated.pdf", "application/pdf")))
                }
            val files =
                listOf(
                    record(groupId, "caption", at = 9uL, text = "read the report"),
                    record(groupId, "name", at = 8uL, text = ""),
                    record(groupId, hidden, at = 7uL, text = ""),
                    record(groupId, "deleted", at = 6uL, text = "", deleted = true),
                    record(groupId, "expired", at = 5uL, text = "", expiresAt = 6uL),
                    record(groupId, "invalidated", at = 4uL, text = "", invalidation = "LosingBranch"),
                    record("other", "other", at = 3uL, text = ""),
                ).map { it.copy(media = listOf(searchAttachment("Report.pdf", "application/pdf"))) }
            val store = StoreReader(noise + files)
            val matches =
                searchConversationHistoryMatches(appState, PINNED_ACCOUNT, groupId, "rEpoRt") { account, query ->
                    assertEquals(PINNED_ACCOUNT, account)
                    assertEquals(groupId, query.groupIdHex)
                    store.page(query)
                }
            assertTrue(store.filenameCandidateQueries.any { it.before != null })
            assertEquals(listOf("name", "caption"), matches?.map { it.messageIdHex })
        }

    /** Builds an app state whose active account differs from the pinned conversation account. */
    private fun testAppState() =
        conversationTimelineTestAppState(
            ScriptedConversationLiveSubscriptions(timelineScripts = emptyList(), group = group).subscriptions,
        )

    private companion object {
        const val PINNED_ACCOUNT = "notification-target"
    }

    /** By me in one chat sends the sender to MDK and steps only through the account's own messages, oldest first. */
    @Test
    fun byMeHistorySearchSendsTheSenderNativelyAndKeepsOnlyOwnMessages() =
        runTest {
            val self = "ab".repeat(32)
            val queries = mutableListOf<TimelineMessageQueryFfi>()
            val stamps = listOf("mine-old" to 10uL, "mine-new" to 30uL)
            val own = stamps.map { (id, at) -> record("g", id, at = at, sender = self) }
            val other = record("g", "theirs", at = 20uL, sender = "cd".repeat(32))
            val matches =
                searchConversationHistoryMatches(
                    appState = testAppState(),
                    accountRef = "account",
                    groupIdHex = "g",
                    query = "",
                    constraints = MessageSearchConstraints(senderIds = setOf(self)),
                    readPage = { _, query ->
                        queries += query
                        TimelinePageFfi(own + other, hasMoreBefore = false, hasMoreAfter = false)
                    },
                )

            assertEquals(self, queries.single().sender)
            assertEquals(listOf("mine-old", "mine-new"), matches?.map { it.messageIdHex })
            val status = conversationSearchScanStatus("", matches, scanFailed = false, filtersActive = true)
            assertTrue(status.allowsSearchSteps(2))
        }

    /** A malformed saved sender key is not sent to MDK; the host check still applies it, so the scan completes. */
    @Test
    fun malformedSenderIsFilteredOnTheHostInsteadOfInMdk() =
        runTest {
            val queries = mutableListOf<TimelineMessageQueryFfi>()
            val matches =
                searchConversationHistoryMatches(
                    appState = testAppState(),
                    accountRef = "account",
                    groupIdHex = "g",
                    query = "",
                    constraints = MessageSearchConstraints(senderIds = setOf("not-an-account")),
                    readPage = { _, query ->
                        queries += query
                        val rows = listOf(record("g", "m", at = 1uL, sender = "ab".repeat(32)))
                        TimelinePageFfi(rows, hasMoreBefore = false, hasMoreAfter = false)
                    },
                )

            assertNull(queries.single().sender)
            assertEquals(emptyList<Any>(), matches)
        }
}
