package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.awaitConversationCondition
import dev.ipf.whitenoise.android.state.conversationTimelineGroupRoster
import dev.ipf.whitenoise.android.state.conversationTimelineMemberSnapshot
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.attachmentReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The conversation's viewer host hands every viewer session the same resume positions and applies removals. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationMediaViewerResumeWiringTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun hostProvidesTheSessionPositionsAcrossReopenAndAppliesRemovals() {
        var removed by mutableStateOf(emptySet<String>())
        lateinit var state: ConversationMediaViewerSessionState
        val provided = mutableListOf<Pair<Long, VideoResumePositions?>>()
        composeRule.setContent {
            state =
                rememberConversationMediaViewerSessionState(
                    owner = ConversationMediaViewerOwner("personal", "group-a", 1),
                    removedMessageIds = { removed },
                )
            ConversationMediaViewerSessionHost(state) { active ->
                val positions = LocalVideoResumePositions.current
                SideEffect { provided += active.sessionId to positions }
            }
        }
        composeRule.runOnIdle { assertTrue(state.open(request())) }
        val firstSession = composeRule.runOnIdle { requireNotNull(state.active).sessionId }
        composeRule.runOnIdle { assertTrue(state.dismiss(firstSession)) }
        composeRule.runOnIdle { assertTrue(state.open(request())) }
        val secondSession = composeRule.runOnIdle { requireNotNull(state.active).sessionId }
        composeRule.runOnIdle {
            assertEquals(setOf(firstSession, secondSession), provided.map { it.first }.toSet())
            provided.forEach { (_, positions) -> assertSame(state.videoPositions, positions) }
        }

        val key = videoAttachmentContentKey(MESSAGE_ID, 0, reference())
        val open = composeRule.runOnIdle { state.videoPositions.handle(key).also { it.takeRestorePosition() } }
        composeRule.runOnIdle { removed = setOf(MESSAGE_ID) }
        composeRule.runOnIdle {
            assertFalse("a removal reaches the open player", open.save(2_000L, 6_000L, ended = false))
        }
    }

    /**
     * The conversation's own overload wires the controller in: its deleted and engine-removed ids refuse open
     * players, and so does a row another member deleted, which reaches neither set.
     */
    @Test
    fun theConversationOverloadRefusesRemovedAndRemotelyDeletedMessages() {
        val deletedByOther = ConversationTimelineTestIds.MESSAGE_A
        val present = ConversationTimelineTestIds.MESSAGE_B
        val scripted =
            ScriptedConversationLiveSubscriptions(
                timelineScripts =
                    listOf(
                        ScriptedConversationTimelineSubscription(
                            timelinePage(
                                timelineRecord(deletedByOther, timelineAt = 1uL).copy(deleted = true),
                                timelineRecord(present, timelineAt = 2uL),
                            ),
                        ),
                    ),
                group = conversationTimelineTestGroup(),
            )
        val controller =
            ConversationController(
                appState = conversationTimelineTestAppState(scripted.subscriptions),
                initialGroup = conversationTimelineTestGroup(),
                initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
                startOnConstruction = true,
            )
        try {
            lateinit var state: ConversationMediaViewerSessionState
            composeRule.setContent {
                state =
                    rememberConversationMediaViewerSessionState(controller, ConversationTimelineTestIds.ACCOUNT_REF, 1)
            }
            awaitConversationCondition { controller.timeline.isNotEmpty() }
            composeRule.waitForIdle()
            assertTrue(controller.isRetainedRowGone(deletedByOther))
            assertFalse(controller.isRetainedRowGone(present))

            fun openPlayer(messageId: String) =
                composeRule.runOnIdle {
                    state.videoPositions.handle(videoAttachmentContentKey(messageId, 0, reference())).also {
                        it.takeRestorePosition()
                    }
                }

            assertFalse(
                "a row deleted by another member is refused",
                openPlayer(deletedByOther).save(2_000L, 6_000L, ended = false),
            )

            val removedHere = openPlayer(LOCALLY_DELETED)
            val removedByEngine = openPlayer(ENGINE_REMOVED)
            composeRule.runOnIdle {
                controller.deletedMessageIds = setOf(LOCALLY_DELETED)
                controller.pendingTimelineRemovedMessageIds = setOf(ENGINE_REMOVED)
            }
            composeRule.waitForIdle()
            assertFalse("a local delete is refused", removedHere.save(2_000L, 6_000L, ended = false))
            assertFalse("an engine removal is refused", removedByEngine.save(2_000L, 6_000L, ended = false))
            assertTrue("a present row still records", openPlayer(present).save(2_000L, 6_000L, ended = false))
        } finally {
            controller.onCleared()
        }
    }

    private fun request() =
        ConversationMediaViewerOpenRequest(
            messageIdHex = MESSAGE_ID,
            attachments = listOf(IndexedValue(0, reference())),
            tappedAttachmentIndex = 0,
            sender = "sender",
            recordedAt = 1uL,
            mine = false,
        )

    private fun reference() =
        attachmentReference(
            ciphertextSha256 = "aa".repeat(32),
            plaintextSha256 = "bb".repeat(32),
            nonceHex = "cc".repeat(12),
            fileName = "clip.mp4",
            mediaType = "video/mp4",
            version = EncryptedMediaVersionFfi.V1,
            sourceEpoch = 1uL,
            dim = "1920x1080",
        )

    private companion object {
        const val MESSAGE_ID = "message-a"
        val LOCALLY_DELETED = "e1".repeat(32)
        val ENGINE_REMOVED = "e2".repeat(32)
    }
}
