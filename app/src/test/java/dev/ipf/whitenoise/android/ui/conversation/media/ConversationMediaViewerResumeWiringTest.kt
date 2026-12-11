package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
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
    }
}
