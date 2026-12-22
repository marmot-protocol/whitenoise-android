package dev.ipf.whitenoise.android.translation

import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.applyGroupState
import dev.ipf.whitenoise.android.state.conversationTimelineGroupRoster
import dev.ipf.whitenoise.android.state.conversationTimelineMemberSnapshot
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.navigation.ConversationRouteAnimatedContent
import dev.ipf.whitenoise.android.ui.navigation.rememberConversationRouteTransition
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@PullRequestDeviceSmoke
class ConversationTranslationOwnerResetDeviceTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** A successor group can arrive while navigation still retains the predecessor's slot. */
    @Test
    fun retainedPredecessorClearsTranslationsWhenAuthoritativeSuccessorArrives() {
        val predecessor = conversationTimelineTestGroup()
        val successor = predecessor.copy(groupIdHex = "e9".repeat(32))
        val live = ScriptedConversationLiveSubscriptions(emptyList(), predecessor)
        val app = conversationTimelineTestAppState(live.subscriptions)
        val controller =
            composeRule.runOnUiThread {
                ConversationController(
                    app,
                    predecessor,
                    initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                    groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
                    startOnConstruction = false,
                )
            }
        try {
            loadTimeline(controller)
            lateinit var session: ConversationTranslationSession
            composeRule.setContent {
                val transition =
                    rememberConversationRouteTransition(
                        controller,
                        suppressMotion = false,
                        ownerKey = app.activeAccountRef to app.runtimeGeneration,
                    ) { predecessor.groupIdHex }
                ConversationRouteAnimatedContent(
                    transition,
                    routeForwardDirection = 1,
                    suppressMotion = false,
                    contentKey = { it.boundAccountRef to predecessor.groupIdHex },
                ) { retained ->
                    assertSame(controller, retained)
                    session =
                        rememberConversationTranslation(app, retained.boundAccountRef, retained, routeActive = true)
                }
            }
            val outgoing = composeRule.runOnIdle { session }
            seedRenditions(outgoing, controller)
            composeRule.runOnIdle {
                assertEquals(2, outgoing.renditions.size)
                controller.applyGroupState(successor)
                assertEquals(successor.groupIdHex, controller.group.groupIdHex)
            }
            composeRule.runOnIdle {
                assertNotSame(outgoing, session)
                assertTrue("The departing owner must clear both cached renditions", outgoing.renditions.isEmpty())
                assertTrue(session.renditions.isEmpty())
            }
        } finally {
            composeRule.runOnUiThread { controller.onCleared() }
        }
    }

    /** Populate the predecessor through the controller's timeline update path. */
    private fun loadTimeline(controller: ConversationController) =
        runBlocking {
            withContext(Dispatchers.Main.immediate) {
                controller.applyTimelinePage(
                    timelinePage(
                        timelineRecord(ConversationTimelineTestIds.MESSAGE_A, timelineAt = 10uL, plaintext = "bonjour"),
                        timelineRecord(ConversationTimelineTestIds.MESSAGE_B, timelineAt = 11uL, plaintext = "merci"),
                    ),
                    replaceWindow = true,
                    updatePagination = true,
                )
            }
        }

    /** Give the outgoing owner one visible result and one hidden off-screen result. */
    private fun seedRenditions(
        outgoing: ConversationTranslationSession,
        controller: ConversationController,
    ) = composeRule.runOnIdle {
        assertTrue(outgoing.isCurrent())
        val sources =
            controller.timeline.map { row ->
                val record = row.record
                TranslationSource(
                    record.messageIdHex,
                    record.plaintext,
                    "en",
                    translationSourceRevision(record, null),
                )
            }
        assertEquals(2, sources.size)
        outgoing.renditions[sources[0]] = TranslationRendition("hello")
        outgoing.renditions[sources[1]] = TranslationRendition("thank you")
        outgoing.rowExited(sources[1])
        assertTrue(outgoing.renditions.getValue(sources[0]).rowComposed)
        assertFalse(outgoing.renditions.getValue(sources[1]).rowComposed)
    }
}
