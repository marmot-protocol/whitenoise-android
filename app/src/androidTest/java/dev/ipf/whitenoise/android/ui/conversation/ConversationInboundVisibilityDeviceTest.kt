package dev.ipf.whitenoise.android.ui.conversation

import android.os.SystemClock
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ipf.marmotkit.HostPerformanceOperationFfi
import dev.ipf.marmotkit.HostPerformanceOutcomeFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.BackOptInFixtureActivity
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.core.EMPTY_MARKDOWN_DOCUMENT
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.conversationTimelineMemberSnapshot
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.testing.PerformanceTestTags
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList

/** Exercises the committed settings routes and inbound visibility recorder on Android. */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class ConversationInboundVisibilityDeviceTest {
    @get:Rule
    val compose = createAndroidComposeRule<BackOptInFixtureActivity>(effectContext = FixtureMotionDurationScale)

    /** Commits real timeline windows and observes the host outcome at the native recorder boundary. */
    @Test
    fun settingsRoutesExcludeCoveredArrivalsAndFreshVisibleArrivalStillReports() {
        val surface = ConversationSurfaceState()
        val group = conversationTimelineTestGroup()
        val members = conversationTimelineMemberSnapshot()
        val samples = CopyOnWriteArrayList<HostPerformanceOutcomeFfi>()
        val app =
            conversationTimelineTestAppState(
                ScriptedConversationLiveSubscriptions(emptyList(), group).subscriptions,
                marmotRuntime = recordingRuntime(samples),
            )
        val controller =
            ConversationController(
                appState = app,
                initialGroup = group,
                initialMemberSnapshot = members,
                startOnConstruction = false,
            )
        val initialRecord = timelineRecord("1".repeat(64), 1uL)
        val records = mutableListOf(initialRecord)
        try {
            presentConversation(
                app,
                ChatListItem(group, null, null, 1, memberSnapshot = members),
                controller,
                surface,
                initialRecord,
            )
            for ((index, route) in listOf(surface.showDetails, surface.showComposerSettings).withIndex()) {
                checkSettingsReturn(route, controller, records)
                compose.waitUntil(5_000) { samples.size > index }
                assertEquals(HostPerformanceOutcomeFfi.CANCELLED, samples[index])
            }
            val receivedAt = nextReceiptTime()
            appendInbound(controller, records, receivedAt..receivedAt)
            compose.waitUntil(5_000) { samples.size >= 3 }

            assertEquals(
                listOf(
                    HostPerformanceOutcomeFfi.CANCELLED,
                    HostPerformanceOutcomeFfi.CANCELLED,
                    HostPerformanceOutcomeFfi.SUCCESS,
                ),
                samples.toList(),
            )
        } finally {
            compose.runOnIdle {
                controller.onCleared()
                app.mutationsScope.cancel()
            }
        }
    }

    /** Interrupts an eligible attempt, then exercises arrivals while settings is open and closing. */
    private fun checkSettingsReturn(
        route: MutableState<Boolean>,
        controller: ConversationController,
        records: MutableList<TimelineMessageRecordFfi>,
    ) {
        val interruptedGeneration = openSettingsBeforePresentation(route, controller, records)
        val coveredReceipt = SystemClock.elapsedRealtime()
        appendInbound(controller, records, coveredReceipt..coveredReceipt)
        compose.runOnIdle { assertEquals(interruptedGeneration, controller.inboundMessageVisibility.generation) }

        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { route.value = false }
            repeat(2) { compose.mainClock.advanceTimeByFrame() }
            val returningReceipt = nextReceiptTime()
            appendInbound(controller, records, returningReceipt..returningReceipt)
            compose.runOnIdle { assertEquals(interruptedGeneration, controller.inboundMessageVisibility.generation) }
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.onNodeWithTag(PerformanceTestTags.CONVERSATION_TRANSCRIPT_VISIBLE).assertIsDisplayed()

        val afterReturn = nextReceiptTime()
        appendInbound(controller, records, coveredReceipt..afterReturn)
        compose.runOnIdle { assertEquals(interruptedGeneration, controller.inboundMessageVisibility.generation) }
    }

    /** Opens the committed route after admission without advancing through the reporting frames. */
    private fun openSettingsBeforePresentation(
        route: MutableState<Boolean>,
        controller: ConversationController,
        records: MutableList<TimelineMessageRecordFfi>,
    ): Long {
        val expectedGeneration = compose.runOnIdle { controller.inboundMessageVisibility.generation + 1 }
        compose.mainClock.autoAdvance = false
        try {
            val receipt = nextReceiptTime()
            appendInbound(controller, records, receipt..receipt)
            compose.runOnIdle {
                assertEquals(expectedGeneration, controller.inboundMessageVisibility.generation)
                route.value = true
            }
        } finally {
            compose.mainClock.autoAdvance = true
        }
        return expectedGeneration
    }

    /** Keeps synthetic arrivals strictly after the previous commit's millisecond. */
    private fun nextReceiptTime(): Long {
        val now = SystemClock.elapsedRealtime()
        compose.waitUntil(5_000) { SystemClock.elapsedRealtime() > now }
        return SystemClock.elapsedRealtime()
    }

    /** Seeds an authoritative transcript and waits for its real presentation before visiting settings. */
    private fun presentConversation(
        app: WhiteNoiseAppState,
        chat: ChatListItem,
        controller: ConversationController,
        surface: ConversationSurfaceState,
        initialRecord: TimelineMessageRecordFfi,
    ) {
        runBlocking(Dispatchers.Main.immediate) {
            controller.applyTimelinePage(
                timelinePage(initialRecord),
                replaceWindow = true,
                updatePagination = true,
            )
            controller.markAuthoritativeTimelinePublishedForTest()
        }
        compose.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                    ConversationScreen(
                        appState = app,
                        chat = chat,
                        controller = controller,
                        onBack = {},
                        surfaceState = surface,
                        restoredScrollSnapshot =
                            ConversationScrollSnapshot(
                                firstVisibleItemIndex = 0,
                                firstVisibleItemScrollOffset = 0,
                                anchorItemId = "msg:${initialRecord.messageIdHex}",
                                anchorMessageIdHex = initialRecord.messageIdHex,
                            ),
                    )
                }
            }
        }
        compose.onNodeWithTag(PerformanceTestTags.CONVERSATION_TRANSCRIPT_VISIBLE).assertIsDisplayed()
    }

    /** Feeds the same commit path as a coalesced window from the native subscription. */
    private fun appendInbound(
        controller: ConversationController,
        records: MutableList<TimelineMessageRecordFfi>,
        received: LongRange,
    ) {
        val sequence = records.size + 1
        val record = timelineRecord(sequence.toString(16).padStart(64, '0'), sequence.toULong())
        records += record
        compose.waitForIdle()
        runBlocking(Dispatchers.Main.immediate) {
            controller.applyTimelinePage(
                timelinePage(*records.toTypedArray()),
                replaceWindow = false,
                updatePagination = true,
                reconcileNewExtendedRecords = true,
                inboundVisibilityReceipts = received,
            )
            assertTrue(record.messageIdHex in controller.timelineRecords)
        }
    }

    /** Captures only closed-schema outcomes from this test runtime. */
    private fun recordingRuntime(samples: MutableList<HostPerformanceOutcomeFfi>): AppMarmotRuntime {
        val api = MarmotInterface::class.java
        val runtime =
            Proxy.newProxyInstance(api.classLoader, arrayOf(api)) { proxy, method, args ->
                when (method.name.substringBefore('-')) {
                    "equals" -> proxy === args?.firstOrNull()
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "Inbound visibility recorder"
                    "parseMarkdown" -> EMPTY_MARKDOWN_DOCUMENT
                    "recordHostPerformance" -> {
                        if (args?.firstOrNull() == HostPerformanceOperationFfi.INBOUND_MESSAGE_VISIBLE) {
                            (args.getOrNull(2) as? HostPerformanceOutcomeFfi)?.let(samples::add)
                        }
                        null
                    }
                    else -> throw UnsupportedOperationException("Unexpected Marmot call: ${method.name}")
                }
            } as MarmotInterface
        return AppMarmotRuntime("synthetic-visibility", runtime)
    }

    /** Keeps the Compose test clock in control even when the runner disables system animations. */
    private object FixtureMotionDurationScale : MotionDurationScale {
        override val scaleFactor = 1f
    }
}
