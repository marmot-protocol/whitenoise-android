package dev.ipf.whitenoise.android.state

import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.whitenoise.android.core.ForwardEligibility
import dev.ipf.whitenoise.android.core.forwardEpochSecondsNow
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageAttachmentSet
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageBubbleForwardAvailability
import dev.ipf.whitenoise.android.ui.conversation.messages.rememberMessageBubbleForwardAvailability
import dev.ipf.whitenoise.android.ui.conversation.projectSelectableMessages
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Part of the [RestoredForwardSourceCoverageTest] gate (#6383): a disappearing text still being sent has no deadline
 * from MDK yet, so its forward takes the local deadline its row hides at, and a send past that deadline is refused.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@OptIn(ExperimentalCoroutinesApi::class)
class PendingTextForwardDeadlineTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val controllers = mutableListOf<ConversationController>()

    /** Releases controllers and their temporary probe caches after each test. */
    @After
    fun tearDown() {
        controllers.forEach { controller ->
            controller.onCleared()
            cleanupForwardProbeTempDir(controller)
        }
        controllers.clear()
    }

    /**
     * A pending disappearing text forwards from its bubble and from a batch with the deadline its row hides at, and a
     * forward that reaches its send at that deadline publishes nothing.
     */
    @Test
    fun aPendingDisappearingTextForwardsWithTheDeadlineItsRowHidesAt() {
        val conversation =
            createForwardLocalProbeController(
                controllers = controllers,
                overrideRecords = listOf(timelineRecord("a1".repeat(32), 2uL, plaintext = "anchor")),
            ) { emptyList() }
        val sentAt = forwardEpochSecondsNow()
        val deadline = sentAt + RETENTION_SECONDS
        val pending = pendingSend(conversation, sentAt)
        conversation.optimisticMessages[pending.id] = pending
        var availability: MessageBubbleForwardAvailability? = null
        composeRule.setContent {
            availability =
                rememberMessageBubbleForwardAvailability(
                    item = pending,
                    editState = null,
                    deleted = false,
                    invalidated = false,
                    persistedFailure = false,
                    attachments = MessageAttachmentSet(emptyList(), emptyList()),
                    controller = conversation,
                    appState = conversation.appState,
                )
        }
        composeRule.waitForIdle()
        val fromBubble = (requireNotNull(availability).eligibility.value as ForwardEligibility.Eligible).payload
        val fromBatch = projectSelectableMessages(listOf(pending), conversation, sentAt).getValue(TEMP_ID)
        assertEquals("the bubble forward must carry the row's deadline", deadline, fromBubble.expiresAtSeconds)
        val batchDeadline = fromBatch.action.forwardPayload?.expiresAtSeconds
        assertEquals("a batch forward must carry the row's deadline", deadline, batchDeadline)
        runTest {
            val transport = RecordingForwardTransport()
            val session =
                ForwardSession(this, listOf(fromBubble), listOf("target"), transport, clockSeconds = { deadline })
            session.start()
            advanceUntilIdle()
            assertTrue("a send that reaches MDK at the deadline must publish nothing", transport.published.isEmpty())
        }
    }

    /** An own text send to [conversation] that MDK has not confirmed, sent at [sentAt] under a disappearing policy. */
    private fun pendingSend(
        conversation: ConversationController,
        sentAt: ULong,
    ) = TimelineMessage(
        id = "msg:$TEMP_ID",
        record =
            StateRecords.messageRecord(
                messageIdHex = TEMP_ID,
                direction = "sent",
                groupIdHex = conversation.group.groupIdHex,
                sender = conversation.conversationAccountIdHex ?: "",
                plaintext = "vanishing words",
                recordedAt = sentAt,
                receivedAt = sentAt,
            ),
        status = MessageStatus.Pending,
        retentionAtSendSeconds = RETENTION_SECONDS,
    )

    private companion object {
        const val TEMP_ID = "pending-temp-id"
        const val RETENTION_SECONDS = 60uL
    }
}
