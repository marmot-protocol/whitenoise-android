package dev.ipf.whitenoise.android.ui.conversation

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.core.THREAD_MESSAGE_KIND
import dev.ipf.whitenoise.android.core.TimelineRowKind
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.core.summarizeUnsupportedEvent
import dev.ipf.whitenoise.android.core.timelineRowKind
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.putTimelineRecord
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/** Verifies unsupported-event routing, inert bounded presentation, and expiry/deletion dismissal (#5158). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class UnsupportedEventFallbackTest : PollMessageTestFixtures() {
    @get:Rule val compose = createComposeRule()

    @After
    fun clearController() {
        closeProjectionStream()
        pollController.onCleared()
    }

    @Test
    fun routingPreservesSupportedChatAgentNip22PollsGroupSystemAndControlRecords() {
        // Supported chat kinds stay ordinary bubbles regardless of streaming debug.
        for (kind in listOf(1uL, 9uL, 1209uL)) {
            val rec = sampleRecord(kind = kind)
            assertEquals(TimelineRowKind.Bubble, timelineRowKind(rec, streamingDebugEnabled = false))
            assertEquals(TimelineRowKind.Bubble, timelineRowKind(rec, streamingDebugEnabled = true))
        }

        // NIP-22 reply (kind 1111) placed in a thread stays a bubble; parentless kind 1111 is unsupported.
        val nip22 = sampleRecord(kind = THREAD_MESSAGE_KIND)
        assertEquals(TimelineRowKind.Bubble, timelineRowKind(nip22, streamingDebugEnabled = false, inThread = true))
        assertEquals(TimelineRowKind.Bubble, timelineRowKind(nip22, streamingDebugEnabled = true, inThread = true))
        assertEquals(
            TimelineRowKind.UnsupportedEvent,
            timelineRowKind(nip22, streamingDebugEnabled = false, inThread = false),
        )
        assertEquals(
            TimelineRowKind.DebugRow,
            timelineRowKind(nip22, streamingDebugEnabled = true, inThread = false),
        )

        // Polls stay interactive bubbles.
        val poll = sampleRecord(kind = 1068uL)
        assertEquals(TimelineRowKind.Bubble, timelineRowKind(poll, streamingDebugEnabled = false))
        assertEquals(TimelineRowKind.Bubble, timelineRowKind(poll, streamingDebugEnabled = true))

        // Agent operations and items keep their dedicated rows.
        val agentOp = sampleRecord(kind = 1202uL)
        assertEquals(TimelineRowKind.AgentOperation, timelineRowKind(agentOp, streamingDebugEnabled = false))
        assertEquals(TimelineRowKind.AgentOperation, timelineRowKind(agentOp, streamingDebugEnabled = true))
        val agentItem = sampleRecord(kind = AgentItemReader.ITEM_KIND)
        assertEquals(TimelineRowKind.AgentItem, timelineRowKind(agentItem, streamingDebugEnabled = false))
        assertEquals(TimelineRowKind.AgentItem, timelineRowKind(agentItem, streamingDebugEnabled = true))

        // Group system stays GroupSystem.
        val groupSystem = sampleRecord(kind = 1210uL)
        assertEquals(TimelineRowKind.GroupSystem, timelineRowKind(groupSystem, streamingDebugEnabled = false))
        assertEquals(TimelineRowKind.GroupSystem, timelineRowKind(groupSystem, streamingDebugEnabled = true))

        // Control mutation records keep their hidden/debug routing and never become unsupported-event fallbacks.
        for (controlKind in listOf(5uL, 7uL, 1009uL)) {
            val control = sampleRecord(kind = controlKind)
            assertEquals(TimelineRowKind.Bubble, timelineRowKind(control, streamingDebugEnabled = false))
            assertEquals(TimelineRowKind.DebugRow, timelineRowKind(control, streamingDebugEnabled = true))
            val row = projectedRow(control)
            assertEquals(
                controlKind != 1009uL,
                conversationTimelineRowVisible(row),
            )
        }

        // Unfamiliar event kinds route to UnsupportedEvent (or DebugRow when streaming debug is on).
        val unfamiliar = sampleRecord(kind = 31922uL)
        assertEquals(TimelineRowKind.UnsupportedEvent, timelineRowKind(unfamiliar, streamingDebugEnabled = false))
        assertEquals(TimelineRowKind.DebugRow, timelineRowKind(unfamiliar, streamingDebugEnabled = true))
    }

    @Test
    fun unfamiliarEventWithMarkupRendersInertPlainTextWithZeroRemoteLookups() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val profileRefreshRequests = CopyOnWriteArrayList<String>()
        val (observedState, observedController) = observedFallbackPair(profileRefreshRequests)
        val hostileMarkup =
            "![pixel](https://tracker.example/x.png) **bold** <script>alert(1)</script> nostr:nevent1abc"
        val item = hostileFallbackItem(hostileMarkup)
        observedController.retainTimelineItemForTest(item)
        item.projected?.let { observedController.putTimelineRecord(item.record.messageIdHex, it) }
        observedController.timeline = listOf(item)
        val host = UnsupportedEventDetailsHostState()

        try {
            compose.setContent {
                WhiteNoiseTheme {
                    CompositionLocalProvider(LocalUnsupportedEventDetailsHost provides host) {
                        UnsupportedEventTimelineRow(item, observedController, observedState)
                        UnsupportedEventDetailsHost(host, observedController, observedState)
                    }
                }
            }
            compose.onNodeWithText(context.getString(R.string.unsupported_event_title)).assertIsDisplayed()
            compose.onNodeWithText(context.getString(R.string.unsupported_event_kind, 31922L)).assertIsDisplayed()
            compose.onNodeWithText("Calendar invite **not markdown** <img src=x>").assertIsDisplayed()
            compose.onNodeWithText(IdentityFormatter.short(item.record.sender)).assertIsDisplayed()
            assertNull(host.open)
            assertTrue("Fallback row must not trigger relay profile lookups", profileRefreshRequests.isEmpty())

            compose.onNodeWithTag(UNSUPPORTED_EVENT_DETAILS_ACTION_TAG).performClick()
            compose.waitForIdle()
            assertNotNull(host.open)
            compose.onNodeWithTag(UNSUPPORTED_EVENT_DETAILS_SHEET_TAG).assertIsDisplayed()
            compose.onNodeWithText(hostileMarkup).assertIsDisplayed()
            assertTrue("Details sheet must not trigger relay profile lookups", profileRefreshRequests.isEmpty())

            compose.onNodeWithTag(UNSUPPORTED_EVENT_COPY_DETAILS_TAG).performClick()
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val copied =
                clipboard.primaryClip
                    ?.getItemAt(0)
                    ?.text
                    ?.toString()
                    .orEmpty()
            assertTrue(copied.contains("Kind: 31922") && copied.contains(hostileMarkup))
            assertTrue(profileRefreshRequests.isEmpty())
            assertTrue(recordedCalls().none { it.first == "refreshProfile" })
        } finally {
            observedController.onCleared()
        }
    }

    private fun hostileFallbackItem(hostileMarkup: String): TimelineMessage =
        projectedRow(
            sampleRecord(
                id = "e1".repeat(32),
                kind = 31922uL,
                plaintext = hostileMarkup,
                tags =
                    listOf(
                        MessageTagFfi(listOf("alt", "Calendar invite **not markdown** <img src=x>")),
                        MessageTagFfi(listOf("r", "https://tracker.example/should-not-fetch")),
                    ),
            ),
        )

    private fun observedFallbackPair(requests: MutableList<String>): Pair<WhiteNoiseAppState, ConversationController> {
        val state =
            stateWithNativeDispatcher(
                dispatcher = Dispatchers.Unconfined,
                profileReader = { null },
                profileRefreshRequest = { id -> requests += id },
            )
        val controller =
            ConversationController(
                appState = state,
                initialGroup = group(),
                initialMemberSnapshot = memberSnapshot(),
                groupRosterReader = { _, _ -> authoritativeRoster() },
                clockMillis = { pollClockMillis },
            )
        return state to controller
    }

    @Test
    fun missingMalformedAndOversizedTagsAndContentAreSafelyBounded() {
        val noTags =
            summarizeUnsupportedEvent(
                sampleRecord(kind = 42069uL, plaintext = "   \u202E\u0007   ", tags = emptyList()),
            )
        assertNull(noTags.label)
        assertNull(noTags.detailsContent)
        assertFalse(noTags.detailsContentTruncated)
        assertTrue(noTags.tags.isEmpty())
        assertEquals(0, noTags.omittedTagCount)

        val oversizedTags =
            buildList {
                add(MessageTagFfi(emptyList()))
                add(MessageTagFfi(listOf("   ")))
                add(MessageTagFfi(listOf("title", "T".repeat(300))))
                repeat(40) { index ->
                    add(MessageTagFfi(listOf("tag-$index", "V".repeat(400))))
                }
            }
        val oversized =
            summarizeUnsupportedEvent(
                sampleRecord(
                    kind = 42069uL,
                    plaintext = "A".repeat(6_000),
                    tags = oversizedTags,
                ),
            )
        assertEquals(140, oversized.label?.length)
        assertTrue(oversized.label!!.endsWith("…"))
        assertTrue(oversized.detailsContentTruncated)
        assertTrue(oversized.detailsContent!!.length <= 4_001)
        assertEquals(32, oversized.tags.size)
        assertEquals(9, oversized.omittedTagCount)
        assertTrue(oversized.tags.all { it.value.length <= 240 })

        val exactCap = summarizeUnsupportedEvent(sampleRecord(kind = 42069uL, plaintext = "A".repeat(4_000)))
        assertFalse(exactCap.detailsContentTruncated)
        assertEquals(4_000, exactCap.detailsContent?.length)

        val spaceBeforeOmitted =
            summarizeUnsupportedEvent(sampleRecord(kind = 42069uL, plaintext = "A".repeat(4_000) + " B"))
        assertTrue(spaceBeforeOmitted.detailsContentTruncated)
        assertTrue(spaceBeforeOmitted.detailsContent!!.endsWith("…"))
    }

    @Test
    fun openDetailsSheetDismissesImmediatelyWhenEventIsDeleted() {
        val record = sampleRecord(id = "d1".repeat(32), kind = 30078uL, plaintext = "App state payload")
        val item = projectedRow(record)
        retain(item)
        pollController.timeline = listOf(item)
        val host = UnsupportedEventDetailsHostState()
        val owner =
            UnsupportedEventOwner(
                accountRef = pollState.activeAccountRef,
                groupIdHex = pollController.group.groupIdHex,
                messageIdHex = record.messageIdHex,
            )
        host.show(owner, item)

        compose.setContent {
            WhiteNoiseTheme {
                UnsupportedEventDetailsHost(host = host, controller = pollController, appState = pollState)
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag(UNSUPPORTED_EVENT_DETAILS_SHEET_TAG).assertIsDisplayed()

        compose.runOnUiThread {
            pollController.deletedMessageIds = pollController.deletedMessageIds + record.messageIdHex
        }
        compose.waitForIdle()
        assertNull(host.open)
        assertEquals(0, compose.onAllNodesWithTag(UNSUPPORTED_EVENT_DETAILS_SHEET_TAG).fetchSemanticsNodes().size)
    }

    @Test
    fun openDetailsSheetDismissesWhenDisappearingEventExpires() {
        val lifecycle = StartedScreen()
        val expiry = (pollClockMillis / 1_000L + 60L).toULong()
        val record =
            sampleRecord(
                id = "f2".repeat(32),
                kind = 30078uL,
                direction = "sent",
                plaintext = "Expiring event payload",
                retentionExpiresAt = expiry,
            )
        val item = projectedRow(record)
        retain(item)
        pollController.timeline = listOf(item)
        val host = UnsupportedEventDetailsHostState()
        val owner =
            UnsupportedEventOwner(
                accountRef = pollState.activeAccountRef,
                groupIdHex = pollController.group.groupIdHex,
                messageIdHex = record.messageIdHex,
            )
        host.show(owner, item)

        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides lifecycle) {
                WhiteNoiseTheme {
                    UnsupportedEventDetailsHost(host = host, controller = pollController, appState = pollState)
                }
            }
        }
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        compose.runOnIdle {
            assertNotNull(host.open)
            lifecycle.lifecycle.currentState = Lifecycle.State.CREATED
            pollController.removeProjectedRecord(record.messageIdHex)
            pollClockMillis += 120_000L
        }
        compose.mainClock.advanceTimeBy(61_000L)
        compose.runOnIdle {
            assertNotNull(host.open)
            lifecycle.lifecycle.currentState = Lifecycle.State.RESUMED
        }
        compose.mainClock.advanceTimeByFrame()
        compose.runOnIdle {
            assertNull("START reconciles the expired unsupported event and closes details", host.open)
        }
    }

    @Test
    fun openDetailsSheetDismissesWhenRowLeavesLiveWindow() {
        val record = sampleRecord(id = "e9".repeat(32), kind = 30078uL, plaintext = "Windowed payload")
        val item = projectedRow(record)
        retain(item)
        pollController.timeline = listOf(item)
        val host = UnsupportedEventDetailsHostState()
        val owner =
            UnsupportedEventOwner(
                accountRef = pollState.activeAccountRef,
                groupIdHex = pollController.group.groupIdHex,
                messageIdHex = record.messageIdHex,
            )
        host.show(owner, item)

        compose.setContent {
            WhiteNoiseTheme {
                UnsupportedEventDetailsHost(host = host, controller = pollController, appState = pollState)
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag(UNSUPPORTED_EVENT_DETAILS_SHEET_TAG).assertIsDisplayed()

        compose.runOnUiThread {
            pollController.removeProjectedRecord(record.messageIdHex)
            pollController.timeline = emptyList()
        }
        compose.waitForIdle()
        assertNull(host.open)
        assertEquals(0, compose.onAllNodesWithTag(UNSUPPORTED_EVENT_DETAILS_SHEET_TAG).fetchSemanticsNodes().size)
    }

    private fun projectedRow(record: AppMessageRecordFfi): TimelineMessage {
        val base = pollMessage(mine = record.direction == "sent")
        val projected =
            requireNotNull(base.projected).copy(
                messageIdHex = record.messageIdHex,
                direction = record.direction,
                sender = record.sender,
                plaintext = record.plaintext,
                kind = record.kind,
                tags = record.tags,
                retentionExpiresAt = record.retentionExpiresAt,
                poll = null,
                deleted = false,
                invalidationStatus = null,
            )
        return base.copy(
            id = "msg:${record.messageIdHex}",
            record = record,
            projected = projected,
        )
    }

    private fun sampleRecord(
        id: String = "a1".repeat(32),
        kind: ULong,
        direction: String = "received",
        plaintext: String = "payload",
        tags: List<MessageTagFfi> = emptyList(),
        retentionExpiresAt: ULong? = null,
    ): AppMessageRecordFfi =
        AppMessageRecordFfi(
            invalidated = false,
            messageIdHex = id,
            direction = direction,
            groupIdHex = pollController.group.groupIdHex,
            sender = "b".repeat(64),
            plaintext = plaintext,
            contentTokens =
                MarkdownDocumentFfi(
                    truncated = false,
                    blocks = emptyList(),
                    blankLinesBefore = ByteArray(0),
                ),
            kind = kind,
            tags = tags,
            sourceEpoch = null,
            retentionSeconds = if (retentionExpiresAt != null) 60uL else null,
            retentionExpiresAt = retentionExpiresAt,
            recordedAt = 1_750_000_000uL,
            receivedAt = 1_750_000_000uL,
            sticker = null,
        )

    private class StartedScreen : LifecycleOwner {
        override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
    }
}
