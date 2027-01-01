package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.core.LoadedBodySearch
import dev.ipf.whitenoise.android.core.MessageSearchConstraints
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.hexId
import dev.ipf.whitenoise.android.state.hydratedRecord
import dev.ipf.whitenoise.android.state.withSeededController
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** An open search holds the text of loaded messages only while it can still find them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class LoadedWindowSearchTest {
    private val rows = listOf(hydratedRecord(hexId(1), 10uL, "note one"), hydratedRecord(hexId(2), 20uL, "note two"))
    private val bodies = LoadedBodySearch()

    /** A deleted message keeps its row as a placeholder, but its text is dropped and no longer found. */
    @Test
    fun aDeletedMessageIsForgottenWhileSearchStaysOpen() =
        searching { controller ->
            val shown = controller.timeline
            val deleted = shown[1].copy(projected = shown[1].projected?.copy(deleted = true))

            assertForgetsSecond(controller, listOf(shown[0], deleted))
        }

    /** An expired message is dropped even before the timer removes its row. */
    @Test
    fun anExpiredMessageIsForgottenWhileSearchStaysOpen() =
        searching { controller ->
            val shown = controller.timeline
            val record = shown[1].record.copy(retentionSeconds = 1uL, retentionExpiresAt = 21uL)
            val expired = shown[1].copy(record = record)

            assertForgetsSecond(controller, listOf(shown[0], expired))
        }

    /** Clearing the word leaves the search bar open with nothing held. */
    @Test
    fun clearingTheWordForgetsEveryMessage() =
        searching { controller ->
            assertEquals(emptyList<String>(), found(controller, controller.timeline, query = null))

            assertFalse(bodies.holds(hexId(1)))
            assertFalse(bodies.holds(hexId(2)))
        }

    /** With a sender filter on, clearing the word still finds that sender's messages but holds none of their text. */
    @Test
    fun clearingTheWordUnderAFilterForgetsEveryMessage() =
        searching { controller ->
            val fromSender = MessageSearchConstraints(senderIds = setOf("sender-1"))

            val stillFound = found(controller, controller.timeline, query = "", constraints = fromSender)

            assertEquals(listOf(hexId(1), hexId(2)), stillFound)
            assertFalse(bodies.holds(hexId(1)))
            assertFalse(bodies.holds(hexId(2)))
        }

    /** Opens a chat whose two messages have both been found. */
    private fun searching(check: (ConversationController) -> Unit) =
        runBlocking {
            withSeededController(rows) { controller ->
                assertEquals(listOf(hexId(1), hexId(2)), found(controller, controller.timeline))
                assertTrue(bodies.holds(hexId(2)))
                check(controller)
            }
        }

    /** Searches [timeline] again with the same word: only the first message is found and held. */
    private fun assertForgetsSecond(
        controller: ConversationController,
        timeline: List<TimelineMessage>,
    ) {
        assertEquals(listOf(hexId(1)), found(controller, timeline))
        assertTrue(bodies.holds(hexId(1)))
        assertFalse(bodies.holds(hexId(2)))
    }

    private fun found(
        controller: ConversationController,
        timeline: List<TimelineMessage>,
        query: String? = "note",
        constraints: MessageSearchConstraints? = null,
    ): List<String> =
        loadedWindowSearchMatches(controller, timeline, query, constraints, loadedBodies = bodies)
            .map { it.messageIdHex }
}
