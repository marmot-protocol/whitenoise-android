package dev.ipf.whitenoise.android.translation

import androidx.compose.runtime.snapshots.Snapshot
import dev.ipf.marmotkit.TimelineMessageChangeFfi
import dev.ipf.marmotkit.TimelineRemoveReasonFfi
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.conversation.media.AudioTranscriptPhase
import dev.ipf.whitenoise.android.ui.conversation.media.AudioTranscriptUi
import dev.ipf.whitenoise.android.ui.conversation.media.VoiceTranscriptionScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The lifetime and display choice of the translations made from a voice note's transcripts. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class TranscriptTranslationStateTest {
    private val source = TranslationSource("message", "original", "de")

    /** A transcript's translation lasts as long as that exact transcript is kept and its message is not removed. */
    @Test
    fun transcriptTranslationEndsWithItsTranscriptOrItsMessage() =
        runTest {
            val ids =
                listOf(ConversationTimelineTestIds.MESSAGE_A, ConversationTimelineTestIds.MESSAGE_B, "c".repeat(64))
            val rows = ids.mapIndexed { index, id -> timelineRecord(id, timelineAt = 10uL + index.toULong()) }
            val controller = conversationController()
            try {
                val voiceNotes = rows.map { it.copy(plaintext = "") }.toTypedArray()
                controller.applyTimelinePage(timelinePage(*voiceNotes), replaceWindow = true, updatePagination = true)
                val cache = controller.appState.receivedVoiceTranscripts
                val group = controller.group.groupIdHex
                val transcripts =
                    VoiceTranscriptionScope(cache, controller.boundAccountRef.orEmpty(), automatic = true, group)
                val session = translationTestSession(backgroundScope) { "EN:$it" }
                backgroundScope.launch { session.observeRenditions(controller) }
                val sources =
                    ids.map { id ->
                        transcripts.storeResult("$id#0#1", AudioTranscriptUi(AudioTranscriptPhase.COMPLETE, "Bonjour"))
                        controller.translationSource(id, 1uL).copy(text = "Bonjour", recording = "$id#0#1")
                    }
                sources.forEach { session.request(it) }
                runCurrent()
                transcripts.setShown(ids.first(), false)
                session.rowExited(sources.first())
                Snapshot.sendApplyNotifications()
                runCurrent()
                assertEquals("hiding or scrolling keeps the result", sources.toSet(), session.renditions.keys)

                transcripts.storeResult("${ids[0]}#0#1", AudioTranscriptUi(AudioTranscriptPhase.COMPLETE, "Bonsoir"))
                controller.testApplyLiveTimelineChanges(
                    listOf(TimelineMessageChangeFfi.Remove(ids[1], TimelineRemoveReasonFfi.INVALIDATED)),
                )
                Snapshot.sendApplyNotifications()
                runCurrent()
                assertEquals(setOf(sources[2]), session.renditions.keys)

                cache.clear()
                Snapshot.sendApplyNotifications()
                runCurrent()
                assertTrue("cleared transcripts leave no translated text", session.renditions.isEmpty())
            } finally {
                controller.onCleared()
            }
        }

    /** A recording that finishes after the reader chose the original stays original until Translate shows them all. */
    @Test
    fun aPartThatFinishesLaterFollowsTheMessagesChoice() =
        runTest {
            val late = source.copy(text = "late", recording = "message#0#1")
            val otherMessage = source.copy(messageId = "other")
            val session = translationTestSession(backgroundScope) { "EN:$it" }
            listOf(source, otherMessage).forEach { session.request(it) }
            runCurrent()
            session.toggle(source)
            session.request(late)
            runCurrent()
            val parts = listOf(source, late)
            assertNull(session.shownBodyTranslation(parts))
            assertTrue(session.shownTranscriptTranslations(parts).isEmpty())
            assertEquals("EN:original", session.shownBodyTranslation(listOf(otherMessage)))

            session.translateMessage(parts)
            assertEquals("EN:original", session.shownBodyTranslation(parts))
            assertEquals(mapOf("message#0#1" to "EN:late"), session.shownTranscriptTranslations(parts))
        }
}
