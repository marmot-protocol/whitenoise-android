package dev.ipf.whitenoise.android.audio.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/** Verifies off-lock prepared messages are reused by identity on matching locales and rebuilt on locale drift. */
class TtsControllerPreparedReuseTest {
    /** appendPreparedSpeech reuses the exact prebuilt message on locale match and rebuilds when locales drift. */
    @Test
    fun appendPreparedSpeechReusesPrebuiltInstanceAndRebuildsOnLocaleDrift() {
        val controller = startedController("m1", "First.", timelineAt = 1uL)

        val incoming = TtsSpeakableEntry("bob", "Bob", "Second.", messageIdHex = "m2", timelineAt = 2uL)
        val matching = requireNotNull(controller.prepareQueuedMessage(incoming, Locale.US))
        assertTrue(controller.appendPreparedSpeech(incoming, matching, Locale.US))
        assertSame(matching, controller.queuedMessagesSnapshot().last())

        val driftedEntry = TtsSpeakableEntry("carol", "Carol", "Third.", messageIdHex = "m3", timelineAt = 3uL)
        val frenchPrebuilt = requireNotNull(controller.prepareQueuedMessage(driftedEntry, Locale.FRANCE))
        assertTrue(controller.appendPreparedSpeech(driftedEntry, frenchPrebuilt, Locale.FRANCE))
        val committed = controller.queuedMessagesSnapshot().last()
        assertEquals("m3", committed.messageIdHex)
        assertNotSame(frenchPrebuilt, committed)
    }

    /** installSeekTarget reuses a matching prepared target instance and rebuilds when prepared under another locale. */
    @Test
    fun installSeekTargetReusesPrebuiltInstanceAndRebuildsOnLocaleDrift() {
        val controller = startedController("m1", "First.", timelineAt = 1uL)
        val sessionId = controller.state.value.sessionId

        val seekEntry =
            TtsSpeakableEntry("bob", "Bob", "Target.", messageIdHex = "m2", projectionId = "p2", timelineAt = 2uL)
        val matching = requireNotNull(controller.prepareQueuedMessage(seekEntry, Locale.US))
        assertTrue(
            controller.installSeekTarget(
                seekEntry,
                sentenceOrdinal = 0,
                sessionId = sessionId,
                projectionId = "p2",
                prepared = PreparedTtsMessage(Locale.US, matching),
            ),
        )
        assertSame(matching, controller.queuedMessagesSnapshot().last())

        val driftedEntry =
            TtsSpeakableEntry("carol", "Carol", "Other.", messageIdHex = "m3", projectionId = "p3", timelineAt = 3uL)
        val frenchPrebuilt = requireNotNull(controller.prepareQueuedMessage(driftedEntry, Locale.FRANCE))
        assertTrue(
            controller.installSeekTarget(
                driftedEntry,
                sentenceOrdinal = 0,
                sessionId = sessionId,
                projectionId = "p3",
                prepared = PreparedTtsMessage(Locale.FRANCE, frenchPrebuilt),
            ),
        )
        val committed = controller.queuedMessagesSnapshot().last()
        assertEquals("m3", committed.messageIdHex)
        assertNotSame(frenchPrebuilt, committed)
    }

    /** extendReadAloudWindow reuses prebuilt extension messages on locale match and rebuilds on locale drift. */
    @Test
    fun extendReadAloudWindowReusesPrebuiltInstanceAndRebuildsOnLocaleDrift() {
        val controller = startedController("m1", "First.", timelineAt = 1uL)

        val newerEntry = TtsSpeakableEntry("bob", "Bob", "Newer.", messageIdHex = "m2", timelineAt = 2uL)
        val matching = requireNotNull(controller.prepareQueuedMessage(newerEntry, Locale.US))
        assertTrue(
            controller.extendReadAloudWindow(
                TtsHistoryDirection.Newer,
                listOf(newerEntry),
                "m2",
                TtsWindowSentenceTarget.First,
                PreparedTtsWindowExtension(Locale.US, listOf(matching)),
            ),
        )
        assertSame(matching, controller.queuedMessagesSnapshot().last())

        val driftedEntry = TtsSpeakableEntry("carol", "Carol", "Latest.", messageIdHex = "m3", timelineAt = 3uL)
        val frenchPrebuilt = requireNotNull(controller.prepareQueuedMessage(driftedEntry, Locale.FRANCE))
        assertTrue(
            controller.extendReadAloudWindow(
                TtsHistoryDirection.Newer,
                listOf(driftedEntry),
                "m3",
                TtsWindowSentenceTarget.First,
                PreparedTtsWindowExtension(Locale.FRANCE, listOf(frenchPrebuilt)),
            ),
        )
        val committed = controller.queuedMessagesSnapshot().last()
        assertEquals("m3", committed.messageIdHex)
        assertNotSame(frenchPrebuilt, committed)
    }

    /** Creates an attached controller actively speaking one US-English seed message. */
    private fun startedController(
        id: String,
        text: String,
        timelineAt: ULong,
    ): TtsController {
        val controller = TtsController(FakeSessionFocus(), maxChunkLength = 4_000)
        controller.attachEngine(FakeSessionEngine())
        val seed = TtsSpeakableEntry("alice", "Alice", text, messageIdHex = id, timelineAt = timelineAt)
        assertTrue(controller.speak(listOf(seed), Locale.US))
        return controller
    }
}
