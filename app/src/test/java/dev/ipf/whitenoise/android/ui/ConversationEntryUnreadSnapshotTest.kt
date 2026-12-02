package dev.ipf.whitenoise.android.ui

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createComposeRule
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.ui.conversation.ConversationEntryUnreadSnapshot
import dev.ipf.whitenoise.android.ui.conversation.ConversationNotificationReadThroughEffect
import dev.ipf.whitenoise.android.ui.conversation.conversationReadAnchorCandidateIndex
import dev.ipf.whitenoise.android.ui.conversation.firstUnreadAfterReadAnchor
import dev.ipf.whitenoise.android.ui.conversation.hasSentMessageAfterUnreadBoundary
import dev.ipf.whitenoise.android.ui.conversation.loadConversationTimelineToNewest
import dev.ipf.whitenoise.android.ui.conversation.rememberConversationEntryUnreadSnapshot
import dev.ipf.whitenoise.android.ui.conversation.resolveConversationEntryUnreadMessageId
import dev.ipf.whitenoise.android.ui.conversation.shouldCommitConversationInitialAnchor
import dev.ipf.whitenoise.android.ui.conversation.shouldShowConversationEntryUnreadDivider
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationEntryUnreadSnapshotTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun entryDividerRemainsVisibleAfterLiveUnreadCountReachesZero() {
        assertEquals(
            true,
            shouldShowConversationEntryUnreadDivider(
                entryUnreadCount = 20,
                dividerRetired = false,
                messageId = "first-unread",
                firstUnreadMessageId = "first-unread",
            ),
        )
    }

    @Test
    fun retiredEntryDividerDoesNotReappearForNewMessages() {
        assertEquals(
            false,
            shouldShowConversationEntryUnreadDivider(
                entryUnreadCount = 20,
                dividerRetired = true,
                messageId = "first-unread",
                firstUnreadMessageId = "first-unread",
            ),
        )
    }

    /** Quiet failure followed by a prepended page cannot move the entry unread divider. */
    @Test
    fun olderRecoveryKeepsTheFrozenEntryUnreadMarker() {
        val timeline = mutableStateOf(listOf(received("read"), received("unread")))
        val snapshot = arrayOfNulls<ConversationEntryUnreadSnapshot>(1)
        composeRule.setContent {
            snapshot[0] =
                rememberConversationEntryUnreadSnapshot(
                    controllerIdentity = this,
                    projectionUnread = 1,
                    projectionFirstUnreadMessageId = "unread",
                    timeline = timeline.value,
                    readAnchorMessageId = "read",
                )
        }
        composeRule.waitForIdle()
        val before = snapshot[0]
        composeRule.runOnUiThread {
            timeline.value = listOf(received("older"), received("read"), received("unread"))
        }
        composeRule.waitForIdle()
        assertEquals(ConversationEntryUnreadSnapshot(1, "unread", readAnchorMessageId = "read"), snapshot[0])
        assertEquals(before, snapshot[0])
    }

    /** A row folded before the user read on keeps an old first-unread id; the line follows the anchor. */
    @Test
    fun staleFirstUnreadAtOrBeforeReadAnchorMovesToFirstMessageAfterAnchor() {
        val snapshot = arrayOfNulls<ConversationEntryUnreadSnapshot>(1)
        composeRule.setContent {
            snapshot[0] =
                rememberConversationEntryUnreadSnapshot(
                    controllerIdentity = this,
                    projectionUnread = 2,
                    projectionFirstUnreadMessageId = "old-unread",
                    timeline = listOf(received("old-unread"), received("read"), received("new-1"), received("new-2")),
                    readAnchorMessageId = "read",
                )
        }
        composeRule.waitForIdle()
        assertEquals(ConversationEntryUnreadSnapshot(2, "new-1", readAnchorMessageId = "read"), snapshot[0])
    }

    /** The rendered line moves too once paging loads the anchor behind a stale first-unread id. */
    @Test
    fun staleFirstUnreadMovesWhenPagingLoadsReadAnchor() {
        val timeline = mutableStateOf(listOf(received("new-1"), received("new-2")))
        val snapshot = arrayOfNulls<ConversationEntryUnreadSnapshot>(1)
        composeRule.setContent {
            snapshot[0] =
                rememberConversationEntryUnreadSnapshot(
                    controllerIdentity = this,
                    projectionUnread = 1,
                    projectionFirstUnreadMessageId = "old-unread",
                    timeline = timeline.value,
                    readAnchorMessageId = "read",
                )
        }
        composeRule.waitForIdle()
        assertEquals(ConversationEntryUnreadSnapshot(1, "old-unread", readAnchorMessageId = "read"), snapshot[0])

        // The anchor arrives a page before the stale id; only loading both can prove it stale.
        composeRule.runOnUiThread { timeline.value = listOf(received("read")) + timeline.value }
        composeRule.waitForIdle()
        assertEquals(ConversationEntryUnreadSnapshot(1, "old-unread", readAnchorMessageId = "read"), snapshot[0])

        composeRule.runOnUiThread {
            timeline.value = listOf(received("old-unread"), received("read-earlier")) + timeline.value
        }
        composeRule.waitForIdle()
        assertEquals(ConversationEntryUnreadSnapshot(1, "new-1", readAnchorMessageId = "read"), snapshot[0])

        // The line stays put when the window later drops the anchor again.
        composeRule.runOnUiThread { timeline.value = listOf(received("new-1"), received("new-2")) }
        composeRule.waitForIdle()
        assertEquals(ConversationEntryUnreadSnapshot(1, "new-1", readAnchorMessageId = "read"), snapshot[0])
    }

    /** Without a projected id, a later anchor page cannot push the count-based line onto live arrivals. */
    @Test
    fun countBasedLineIgnoresMessagesArrivingBeforeAnchorPagesIn() {
        val timeline = mutableStateOf(listOf(received("new-1"), received("new-2")))
        val snapshot = arrayOfNulls<ConversationEntryUnreadSnapshot>(1)
        composeRule.setContent {
            snapshot[0] =
                rememberConversationEntryUnreadSnapshot(
                    controllerIdentity = this,
                    projectionUnread = 2,
                    projectionFirstUnreadMessageId = null,
                    timeline = timeline.value,
                    readAnchorMessageId = "read",
                )
        }
        composeRule.waitForIdle()
        val entry = snapshot[0]
        assertEquals(ConversationEntryUnreadSnapshot(2, "new-1", readAnchorMessageId = "read"), entry)

        composeRule.runOnUiThread { timeline.value = timeline.value + received("live") }
        composeRule.waitForIdle()
        composeRule.runOnUiThread { timeline.value = listOf(received("read")) + timeline.value }
        composeRule.waitForIdle()
        assertEquals(entry, snapshot[0])
    }

    @Test
    fun staleFirstUnreadBeforeLoadedAnchorMovesToNextReceivedMessage() {
        val timeline = listOf(received("old-unread"), received("read"), received("new-1"), received("new-2"))
        assertEquals("new-1", firstUnreadAfterReadAnchor("old-unread", "read", timeline))
        assertEquals(null, firstUnreadAfterReadAnchor("old-unread", "read", timeline.take(2) + sent("reply")))
    }

    /** A projected first-unread after the anchor is still trusted as-is. */
    @Test
    fun firstUnreadAfterReadAnchorIsKept() {
        val snapshot = arrayOfNulls<ConversationEntryUnreadSnapshot>(1)
        composeRule.setContent {
            snapshot[0] =
                rememberConversationEntryUnreadSnapshot(
                    controllerIdentity = this,
                    projectionUnread = 2,
                    projectionFirstUnreadMessageId = "new-1",
                    timeline = listOf(received("read"), received("new-1"), received("new-2"), received("new-3")),
                    readAnchorMessageId = "read",
                )
        }
        composeRule.waitForIdle()
        assertEquals(ConversationEntryUnreadSnapshot(2, "new-1", readAnchorMessageId = "read"), snapshot[0])
    }

    @Test
    fun controllerSwitchRecomputesUnreadSnapshotWhenBothTimelinesAreNonEmpty() {
        val controllerIdentity = mutableStateOf<Any>(Any())
        val timeline = mutableStateOf(listOf(received("a1"), received("a2")))
        val readAnchor = mutableStateOf<String?>("a2")
        val snapshot = arrayOfNulls<ConversationEntryUnreadSnapshot>(1)

        composeRule.setContent {
            snapshot[0] =
                rememberConversationEntryUnreadSnapshot(
                    controllerIdentity = controllerIdentity.value,
                    projectionUnread = 2,
                    projectionFirstUnreadMessageId = null,
                    timeline = timeline.value,
                    readAnchorMessageId = readAnchor.value,
                )
        }
        composeRule.waitForIdle()
        assertEquals(ConversationEntryUnreadSnapshot(0, null, readAnchorMessageId = "a2"), snapshot[0])

        composeRule.runOnUiThread {
            controllerIdentity.value = Any()
            timeline.value = listOf(received("b1"), received("b2"))
            readAnchor.value = null
        }
        composeRule.waitForIdle()

        assertEquals(ConversationEntryUnreadSnapshot(count = 2, firstUnreadMessageId = "b1"), snapshot[0])
    }

    @Test
    fun authoritativeBoundaryIsFrozenBeforeItsPageLoads() {
        val timeline = mutableStateOf(emptyList<TimelineMessage>())
        val projectionUnread = mutableStateOf(75)
        val projectionFirstUnread = mutableStateOf<String?>("oldest-unread")
        val snapshot = arrayOfNulls<ConversationEntryUnreadSnapshot>(1)

        composeRule.setContent {
            snapshot[0] =
                rememberConversationEntryUnreadSnapshot(
                    controllerIdentity = this,
                    projectionUnread = projectionUnread.value,
                    projectionFirstUnreadMessageId = projectionFirstUnread.value,
                    timeline = timeline.value,
                    readAnchorMessageId = "last-read",
                )
        }
        composeRule.waitForIdle()
        assertEquals(
            ConversationEntryUnreadSnapshot(75, "oldest-unread", readAnchorMessageId = "last-read"),
            snapshot[0],
        )

        composeRule.runOnUiThread {
            projectionUnread.value = 0
            projectionFirstUnread.value = null
            timeline.value = listOf(received("newer-unread"))
        }
        composeRule.waitForIdle()

        assertEquals(
            ConversationEntryUnreadSnapshot(75, "oldest-unread", readAnchorMessageId = "last-read"),
            snapshot[0],
        )
    }

    @Test
    fun transientZeroBeforeProjectionHydrationDoesNotHideUnreadBoundary() {
        val timeline = mutableStateOf(listOf(received("first-unread"), received("newest")))
        val projectionUnread = mutableStateOf(0)
        val projectionFirstUnread = mutableStateOf<String?>(null)
        val projectionAvailable = mutableStateOf(false)
        val snapshot = arrayOfNulls<ConversationEntryUnreadSnapshot>(1)
        val readThrough = mutableListOf<String>()

        composeRule.setContent {
            val entrySnapshot =
                rememberConversationEntryUnreadSnapshot(
                    controllerIdentity = this,
                    projectionUnread = projectionUnread.value,
                    projectionFirstUnreadMessageId = projectionFirstUnread.value,
                    projectionAvailable = projectionAvailable.value,
                    timeline = timeline.value,
                    readAnchorMessageId = null,
                )
            snapshot[0] = entrySnapshot
            ConversationNotificationReadThroughEffect(this, "first-unread", entrySnapshot.projectionCaptured) {
                readThrough.add(it)
            }
        }
        composeRule.waitForIdle()
        assertEquals(emptyList<String>(), readThrough)
        assertEquals(
            ConversationEntryUnreadSnapshot(
                count = 0,
                firstUnreadMessageId = null,
                projectionCaptured = false,
            ),
            snapshot[0],
        )

        composeRule.runOnUiThread {
            projectionUnread.value = 2
            projectionFirstUnread.value = "first-unread"
            projectionAvailable.value = true
        }
        composeRule.waitForIdle()

        val captured = ConversationEntryUnreadSnapshot(count = 2, firstUnreadMessageId = "first-unread")
        assertEquals(captured, snapshot[0])

        assertEquals(listOf("first-unread"), readThrough)

        composeRule.runOnUiThread {
            // Simulate the durable mark-read row landing immediately after the
            // notification destination captured its entry projection.
            projectionUnread.value = 0
            projectionFirstUnread.value = null
        }
        composeRule.waitForIdle()

        assertEquals(captured, snapshot[0])
        assertEquals(listOf("first-unread"), readThrough)
    }

    @Test
    fun provisionalOpenWaitsForProjectionBeforeInitialAnchor() {
        assertEquals(
            false,
            shouldCommitConversationInitialAnchor(
                hasRenderedTimeline = true,
                projectionAvailable = false,
                initialTimelineAnchored = false,
                hasScrollRestore = false,
            ),
        )
        assertEquals(
            true,
            shouldCommitConversationInitialAnchor(
                hasRenderedTimeline = true,
                projectionAvailable = true,
                initialTimelineAnchored = false,
                hasScrollRestore = false,
            ),
        )
    }

    @Test
    fun authoritativeBoundaryIsPagedInBeforeInitialAnchor() =
        runTest {
            var timeline = listOf(received("newest"))
            val requestedIds = mutableListOf<String>()

            val resolved =
                resolveConversationEntryUnreadMessageId(
                    snapshot = ConversationEntryUnreadSnapshot(51, "oldest-unread"),
                    timeline = { timeline },
                    loadUntilMessageAvailable = { id ->
                        requestedIds += id
                        timeline = listOf(received("oldest-unread"), received("newest"))
                        true
                    },
                )

            assertEquals("oldest-unread", resolved)
            assertEquals(listOf("oldest-unread"), requestedIds)
        }

    @Test
    fun notificationBacklogsOfOneFiveAndTenAllResolveOldestUnread() =
        runTest {
            listOf(1, 5, 10).forEach { unreadCount ->
                val timeline = (1..unreadCount).map { index -> received("unread-$index") }

                val resolved =
                    resolveConversationEntryUnreadMessageId(
                        snapshot =
                            ConversationEntryUnreadSnapshot(
                                count = unreadCount,
                                firstUnreadMessageId = "unread-1",
                            ),
                        timeline = { timeline },
                        loadUntilMessageAvailable = { error("loaded oldest unread must not page") },
                    )

                assertEquals("backlog=$unreadCount", "unread-1", resolved)
            }
        }

    @Test
    fun failedAuthoritativeLoadFallsBackToLoadedUnreadBoundary() =
        runTest {
            val timeline = listOf(received("fallback"), received("newest"))

            val resolved =
                resolveConversationEntryUnreadMessageId(
                    snapshot = ConversationEntryUnreadSnapshot(2, "missing"),
                    timeline = { timeline },
                    loadUntilMessageAvailable = { false },
                )

            assertEquals("fallback", resolved)
        }

    /** A stale boundary and count paged in from before the read anchor give way to the first row after it. */
    @Test
    fun staleBoundaryPagedInBeforeReadAnchorResolvesAfterAnchor() =
        runTest {
            var timeline = listOf(received("new-1"), received("new-2"))

            val resolved =
                resolveConversationEntryUnreadMessageId(
                    snapshot = ConversationEntryUnreadSnapshot(3, "old-unread", readAnchorMessageId = "read"),
                    timeline = { timeline },
                    loadUntilMessageAvailable = {
                        timeline = listOf(received("old-unread"), received("read")) + timeline
                        true
                    },
                )

            assertEquals("new-1", resolved)
        }

    /** A first-unread id equal to an unloaded anchor stays the paging target when more than a page is unread. */
    @Test
    fun firstUnreadEqualToUnloadedAnchorPagesToTheAnchor() =
        runTest {
            val page = (1..50).map { received("new-$it") }
            val composed = mutableStateOf(page)
            val entry = arrayOfNulls<ConversationEntryUnreadSnapshot>(1)
            composeRule.setContent {
                entry[0] =
                    rememberConversationEntryUnreadSnapshot(
                        controllerIdentity = this,
                        projectionUnread = 60,
                        projectionFirstUnreadMessageId = "read",
                        timeline = composed.value,
                        readAnchorMessageId = "read",
                    )
            }
            composeRule.waitForIdle()
            assertEquals(ConversationEntryUnreadSnapshot(60, "read", readAnchorMessageId = "read"), entry[0])

            var timeline = page
            val resolved =
                resolveConversationEntryUnreadMessageId(
                    snapshot = entry[0]!!,
                    timeline = { timeline },
                    loadUntilMessageAvailable = {
                        timeline = listOf(received("older"), received("read")) + timeline
                        true
                    },
                )

            assertEquals("new-1", resolved)

            // The rendered line follows once the paged anchor reaches composition.
            composeRule.runOnUiThread { composed.value = timeline }
            composeRule.waitForIdle()
            assertEquals(ConversationEntryUnreadSnapshot(60, "new-1", readAnchorMessageId = "read"), entry[0])
        }

    /** The stale row's count can be too low as well; the anchor still puts the line above new-1. */
    @Test
    fun staleBoundaryPagedInBeforeReadAnchorIgnoresStaleUndercount() =
        runTest {
            var timeline = listOf(received("new-1"), received("new-2"))

            val resolved =
                resolveConversationEntryUnreadMessageId(
                    snapshot = ConversationEntryUnreadSnapshot(1, "old-unread", readAnchorMessageId = "read"),
                    timeline = { timeline },
                    loadUntilMessageAvailable = {
                        timeline = listOf(received("old-unread"), received("read")) + timeline
                        true
                    },
                )

            assertEquals("new-1", resolved)
        }

    @Test
    fun hiddenInitialLayoutCannotAdvanceReadAnchor() {
        assertEquals(-1, conversationReadAnchorCandidateIndex(false, 12))
        assertEquals(12, conversationReadAnchorCandidateIndex(true, 12))
    }

    @Test
    fun newerOutgoingMessageRetiresFrozenUnreadBoundary() {
        assertEquals(
            true,
            hasSentMessageAfterUnreadBoundary(
                timeline = listOf(received("u1"), received("u2"), sent("reply")),
                firstUnreadMessageId = "u1",
            ),
        )
        assertFalse(
            hasSentMessageAfterUnreadBoundary(
                timeline = listOf(received("u1"), received("own-elsewhere").copy(fromOtherOwnDevice = true)),
                firstUnreadMessageId = "u1",
            ),
        )
        assertEquals(
            false,
            hasSentMessageAfterUnreadBoundary(
                timeline = listOf(sent("older-reply"), received("u1"), received("u2")),
                firstUnreadMessageId = "u1",
            ),
        )
    }

    @Test
    fun jumpToBottomLoadsThePhysicalNewestWindow() =
        runTest {
            var remainingPages = 3
            var loads = 0

            val reachedNewest =
                loadConversationTimelineToNewest(
                    hasMoreAfter = { remainingPages > 0 },
                    loadNewer = {
                        loads += 1
                        remainingPages -= 1
                        true
                    },
                )

            assertEquals(true, reachedNewest)
            assertEquals(3, loads)
        }

    /** Prefers the live-window command over replaying every newer bounded page. */
    @Test
    fun jumpToBottomReturnsLiveWindowDirectlyToNewest() =
        runTest {
            var hasMoreAfter = true
            var directReturns = 0
            var pageLoads = 0

            val reachedNewest =
                loadConversationTimelineToNewest(
                    hasMoreAfter = { hasMoreAfter },
                    loadNewer = {
                        pageLoads += 1
                        false
                    },
                    returnToLatest = {
                        directReturns += 1
                        hasMoreAfter = false
                        true
                    },
                )

            assertEquals(true, reachedNewest)
            assertEquals(1, directReturns)
            assertEquals(0, pageLoads)
        }

    /** Re-enables live following even when the currently rendered page already reaches newest. */
    @Test
    fun jumpAtNewestStillResumesTheLiveWindow() =
        runTest {
            var directReturns = 0
            var pageLoads = 0

            val reachedNewest =
                loadConversationTimelineToNewest(
                    hasMoreAfter = { false },
                    loadNewer = {
                        pageLoads += 1
                        false
                    },
                    returnToLatest = {
                        directReturns += 1
                        true
                    },
                )

            assertEquals(true, reachedNewest)
            assertEquals(1, directReturns)
            assertEquals(0, pageLoads)
        }

    /** Falls back to paging when a direct command leaves the newest edge unresolved. */
    @Test
    fun jumpToBottomPagesWhenDirectReturnDoesNotReachNewest() =
        runTest {
            var remainingPages = 1
            var directReturns = 0

            val reachedNewest =
                loadConversationTimelineToNewest(
                    hasMoreAfter = { remainingPages > 0 },
                    loadNewer = {
                        remainingPages -= 1
                        true
                    },
                    returnToLatest = {
                        directReturns += 1
                        true
                    },
                )

            assertEquals(true, reachedNewest)
            assertEquals(2, directReturns)
        }

    /** Preserves forward paging, then retries live following after reaching newest. */
    @Test
    fun jumpToBottomFallsBackWhenDirectLatestIsUnavailable() =
        runTest {
            var remainingPages = 2
            var directReturns = 0
            var pageLoads = 0

            val reachedNewest =
                loadConversationTimelineToNewest(
                    hasMoreAfter = { remainingPages > 0 },
                    loadNewer = {
                        pageLoads += 1
                        remainingPages -= 1
                        true
                    },
                    returnToLatest = {
                        directReturns += 1
                        false
                    },
                )

            assertEquals(true, reachedNewest)
            assertEquals(2, directReturns)
            assertEquals(2, pageLoads)
        }

    @Test
    fun jumpToBottomHasNoArbitraryConversationPageLimit() =
        runTest {
            var remainingPages = 41
            var loads = 0

            val reachedNewest =
                loadConversationTimelineToNewest(
                    hasMoreAfter = { remainingPages > 0 },
                    loadNewer = {
                        loads += 1
                        remainingPages -= 1
                        true
                    },
                )

            assertEquals(true, reachedNewest)
            assertEquals(41, loads)
        }

    @Test
    fun jumpToBottomStopsWhenForwardPagingMakesNoProgress() =
        runTest {
            var loads = 0

            val reachedNewest =
                loadConversationTimelineToNewest(
                    hasMoreAfter = { true },
                    loadNewer = {
                        loads += 1
                        false
                    },
                )

            assertEquals(false, reachedNewest)
            assertEquals(1, loads)
        }

    private fun received(id: String): TimelineMessage =
        message(
            id = id,
            direction = "received",
            status = MessageStatus.Received,
        )

    private fun sent(id: String): TimelineMessage =
        message(
            id = id,
            direction = "sent",
            status = MessageStatus.Sent,
        )

    /** Builds a timeline message with the given id, direction and delivery status. */
    private fun message(
        id: String,
        direction: String,
        status: MessageStatus,
    ): TimelineMessage =
        TimelineMessage(
            id = "msg:$id",
            record =
                AppMessageRecordFfi(
                    invalidated = false,
                    messageIdHex = id,
                    direction = direction,
                    groupIdHex = "group",
                    sender = "bob",
                    plaintext = "text-$id",
                    contentTokens =
                        MarkdownDocumentFfi(
                            truncated = false,
                            blocks = emptyList(),
                            blankLinesBefore = ByteArray(0),
                        ),
                    kind = 9uL,
                    tags = emptyList(),
                    sourceEpoch = null,
                    retentionSeconds = null,
                    retentionExpiresAt = null,
                    recordedAt = 1uL,
                    receivedAt = 1uL,
                    sticker = null,
                ),
            status = status,
        )
}
