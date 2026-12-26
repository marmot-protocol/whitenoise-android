package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.core.forwardEpochSecondsNow
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageAttachmentSet
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageBubbleForwardAvailability
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageBubbleForwardOverlayState
import dev.ipf.whitenoise.android.ui.conversation.messages.overlayState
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
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowSystemClock
import java.util.concurrent.TimeUnit

/**
 * Part of the [RestoredForwardSourceCoverageTest] gate (#6383): a disappearing text still being sent has no deadline
 * from MDK yet, so its forward takes the local deadline its row hides at, a send past that deadline is refused, and an
 * open picker closes at it on its own timer.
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
        // Tapping Forward takes the payload the bubble resolves at that moment.
        val fromBubble = requireNotNull(requireNotNull(availability).resolvePayload())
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

    /**
     * A picker opened on a pending disappearing text closes at the deadline it captured, on the bubble's own timer,
     * without waiting for a sweep or a timeline change to hide the row.
     */
    @Test
    fun anOpenPickerOnAPendingTextClosesAtItsCapturedDeadline() {
        val conversation =
            createForwardLocalProbeController(
                controllers = controllers,
                overrideRecords = listOf(timelineRecord("a1".repeat(32), 2uL, plaintext = "anchor")),
            ) { emptyList() }
        // Sent long enough ago that its row hides two seconds from now.
        val sentAt = forwardEpochSecondsNow() - RETENTION_SECONDS + 2uL
        val pending = pendingSend(conversation, sentAt)
        conversation.optimisticMessages[pending.id] = pending
        var availability: MessageBubbleForwardAvailability? = null
        var snapshot by mutableStateOf<ForwardMessagePayload?>(null)
        var overlay: MessageBubbleForwardOverlayState? = null
        composeRule.setContent {
            val current =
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
            availability = current
            overlay = snapshot?.let { current.overlayState(false, true, it, deleted = false) }
        }
        composeRule.waitForIdle()
        composeRule.runOnIdle { snapshot = requireNotNull(availability).resolvePayload() }
        composeRule.waitForIdle()
        assertEquals(sentAt + RETENTION_SECONDS, snapshot?.expiresAtSeconds)
        assertTrue("the picker opens before the deadline", requireNotNull(overlay).pickerVisible)
        composeRule.runOnIdle { ShadowSystemClock.advanceBy(3, TimeUnit.SECONDS) }
        // The bubble's timer waits on the paused main looper, which the Compose test clock does not run.
        val closed =
            runCatching {
                composeRule.waitUntil(timeoutMillis = 5_000) {
                    ShadowLooper.idleMainLooper()
                    requireNotNull(overlay).pickerVisible.not()
                }
            }.isSuccess
        assertTrue("an open picker must close at its pending text's captured deadline", closed)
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
