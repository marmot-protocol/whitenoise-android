package dev.ipf.whitenoise.android.translation

import androidx.compose.runtime.snapshots.Snapshot
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationPageLoad
import dev.ipf.whitenoise.android.state.ConversationPagingOrigin
import dev.ipf.whitenoise.android.state.DisappearingMessageSweep.FOREGROUND_SWEEP_MAX_DELAY_MS
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.TimelinePageOutcome
import dev.ipf.whitenoise.android.state.awaitConversationCondition
import dev.ipf.whitenoise.android.state.awaitOpenedTimelineSubscriptionsClosed
import dev.ipf.whitenoise.android.state.conversationTimelineGroupRoster
import dev.ipf.whitenoise.android.state.conversationTimelineMemberSnapshot
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.loadNewerPageInternal
import dev.ipf.whitenoise.android.state.loadOlderPageInternal
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.conversation.media.AudioTranscriptPhase
import dev.ipf.whitenoise.android.ui.conversation.media.AudioTranscriptUi
import dev.ipf.whitenoise.android.ui.conversation.media.VoiceTranscriptionScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A voice note's translation while its row is outside the loaded timeline. The controller pages through a history
 * longer than it retains, so the row really leaves and returns. Paging alone keeps the translation and the reader's
 * choice, and anything that shows the message or its transcript is gone drops them, wherever the row is.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class TranscriptTranslationPagingTest {
    private var clockMillis = 10_000_000L
    private var requests = 0

    /** The original the reader switched back to is still their choice after the row was evicted and loaded again. */
    @Test
    fun pagingFarAwayAndBackKeepsTheTranslationAndTheChosenOriginal() =
        runTest {
            withHistory { controller, session ->
                val spoken = translate(controller, session, VOICE_NOTE, transcript = "Bonjour")
                val typed = translate(controller, session, TYPED_MESSAGE, transcript = null)
                session.toggle(spoken)

                pageAway(controller, session)
                assertFalse("the row left the loaded timeline", rowId(VOICE_NOTE) in controller.timelineRecords)
                assertEquals("only the transcript's translation waits", setOf(spoken), session.renditions.keys)
                assertFalse(typed in session.renditions)

                pageBack(controller)
                assertTrue("the row is loaded again", rowId(VOICE_NOTE) in controller.timelineRecords)
                assertEquals("the bubble's source", spoken, controller.spokenSource(VOICE_NOTE, "Bonjour"))
                assertEquals("EN:Bonjour", session.renditions.getValue(spoken).text)
                assertFalse("the reader chose the original", session.renditions.getValue(spoken).showTranslation)
                session.translateMessage(listOf(spoken))
                runCurrent()
                assertTrue(session.renditions.getValue(spoken).showTranslation)
                assertEquals("the typed message and the transcript were each translated once", 2, requests)
            }
        }

    /** A jump, for example to a search result, replaces all loaded rows at once and keeps the translation too. */
    @Test
    fun jumpingToAnOlderPlaceAndBackKeepsTheTranslation() =
        runTest {
            withHistory { controller, session ->
                val spoken = translate(controller, session, VOICE_NOTE, transcript = "Bonjour")
                session.rowExited(spoken)
                listOf(OLDER_WINDOWS.last() to false, SEED_WINDOW to true).forEach { (window, loaded) ->
                    controller.applyTimelinePage(page(window), replaceWindow = true, updatePagination = true)
                    drain()
                    assertEquals("$window", loaded, rowId(VOICE_NOTE) in controller.timelineRecords)
                    assertEquals("$window", setOf(spoken), session.renditions.keys)
                }
            }
        }

    /** The next page that covers the message's place without the message proves it gone, so nothing of it is kept. */
    @Test
    fun aMessageMissingFromItsPlaceDropsItsTranslation() {
        val removals = mapOf("inside the page" to setOf(VOICE_NOTE), "past the newest" to (VOICE_NOTE..NEWEST).toSet())
        removals.forEach { (case, removed) ->
            runTest {
                withHistory(removedLater = removed) { controller, session ->
                    val spoken = translate(controller, session, VOICE_NOTE, transcript = "Bonjour")
                    pageAway(controller, session)
                    assertEquals(case, setOf(spoken), session.renditions.keys)

                    pageBack(controller)
                    assertTrue("$case: the transcript is still kept", controller.keepsTranscriptOf(spoken))
                    assertTrue("$case: the message is gone", session.renditions.isEmpty())
                }
            }
        }
    }

    /** A message removed from the loaded rows is gone at once, although its transcript is still kept. */
    @Test
    fun aMessageRemovedFromTheLoadedRowsDropsItsTranslation() =
        runTest {
            withHistory { controller, session ->
                val spoken = translate(controller, session, VOICE_NOTE, transcript = "Bonjour")
                val withoutIt = page(SEED_WINDOW, removed = setOf(VOICE_NOTE))
                controller.applyTimelinePage(withoutIt, replaceWindow = false, updatePagination = true)
                drain()
                assertTrue(controller.keepsTranscriptOf(spoken))
                assertTrue(session.renditions.isEmpty())
            }
        }

    /** Outside the loaded rows, a disappearing message's translation ends at the deadline its row had. */
    @Test
    fun aDisappearingMessageDropsItsTranslationAtItsDeadlineWhereverItIs() =
        runTest {
            val deadline = DEADLINE_SECONDS.toLong() * 1_000L
            withHistory({ it.copy(retentionExpiresAt = DEADLINE_SECONDS) }) { controller, session ->
                // A received message counts down once a read anchors it.
                controller.readAnchoredAtSeconds[rowId(VOICE_NOTE)] = (clockMillis / 1_000L).toULong()
                val spoken = translate(controller, session, VOICE_NOTE, transcript = "Bonjour")
                pageAway(controller, session)
                assertEquals(setOf(spoken), session.renditions.keys)

                clockMillis = deadline - 1_000L
                advanceTimeBy(FOREGROUND_SWEEP_MAX_DELAY_MS)
                assertEquals("it may stay until the deadline", setOf(spoken), session.renditions.keys)
                clockMillis = deadline
                advanceTimeBy(FOREGROUND_SWEEP_MAX_DELAY_MS)
                assertTrue(controller.keepsTranscriptOf(spoken))
                assertTrue("the deadline passed outside the loaded rows", session.renditions.isEmpty())
            }
        }

    /** Without a known deadline nothing could end the translation in time, so it does not outlive the row. */
    @Test
    fun aDisappearingMessageWithoutADeadlineYetIsNotKeptOutsideTheLoadedRows() =
        runTest {
            withHistory({ it.copy(retentionSeconds = 60uL) }) { controller, session ->
                val spoken = translate(controller, session, VOICE_NOTE, transcript = "Bonjour")
                assertEquals(setOf(spoken), session.renditions.keys)
                pageAway(controller, session)
                assertTrue(session.renditions.isEmpty())
            }
        }

    /** A caption waits only with its translated transcript, and both end when the transcript is deleted. */
    @Test
    fun deletingTheTranscriptOutsideTheLoadedRowsDropsEveryPartOfItsMessage() =
        runTest {
            withHistory({ it.copy(plaintext = "Salut") }) { controller, session ->
                val caption = translate(controller, session, VOICE_NOTE, transcript = null)
                val spoken = translate(controller, session, VOICE_NOTE, transcript = "Bonjour")
                pageAway(controller, session)
                assertEquals(setOf(caption, spoken), session.renditions.keys)

                controller.appState.receivedVoiceTranscripts.forgetAttachment(
                    controller.boundAccountRef.orEmpty(),
                    controller.group.groupIdHex,
                    setOf(rowId(VOICE_NOTE)),
                    index = 0,
                )
                drain()
                assertFalse(controller.keepsTranscriptOf(spoken))
                assertTrue(session.renditions.isEmpty())
            }
        }

    /** Translates the typed text of row [index], or its recording's finished [transcript], as Translate does. */
    private fun TestScope.translate(
        controller: ConversationController,
        session: ConversationTranslationSession,
        index: Int,
        transcript: String?,
    ): TranslationSource {
        val source =
            if (transcript == null) {
                controller.translationSource(rowId(index), positionOf(index))
            } else {
                VoiceTranscriptionScope(
                    controller.appState.receivedVoiceTranscripts,
                    controller.boundAccountRef.orEmpty(),
                    automatic = false,
                    controller.group.groupIdHex,
                ).storeResult(recordingOf(index), AudioTranscriptUi(AudioTranscriptPhase.COMPLETE, transcript))
                controller.spokenSource(index, transcript)
            }
        session.translateMessage(listOf(source))
        drain()
        assertTrue(source in session.renditions)
        return source
    }

    /** The source a bubble builds for the [transcript] of row [index] from the row as it is loaded now. */
    private fun ConversationController.spokenSource(
        index: Int,
        transcript: String,
    ): TranslationSource {
        val typed = translationSource(rowId(index), positionOf(index))
        return typed.copy(text = transcript, recording = recordingOf(index))
    }

    /** Whether this device still keeps the transcript [source] was made from. */
    private fun ConversationController.keepsTranscriptOf(source: TranslationSource): Boolean {
        val recording = requireNotNull(source.recording)
        val transcripts = appState.receivedVoiceTranscripts
        return transcripts.finishedText(boundAccountRef.orEmpty(), group.groupIdHex, recording) == source.text
    }

    /** Disposes the bubbles on screen, then pages back in time until their rows are evicted. */
    private suspend fun TestScope.pageAway(
        controller: ConversationController,
        session: ConversationTranslationSession,
    ) {
        val onScreen = session.renditions.keys.toList()
        onScreen.forEach(session::rowExited)
        repeat(OLDER_WINDOWS.size) {
            assertEquals(ConversationPageLoad.ADVANCED, controller.loadOlderPageInternal())
            drain()
        }
    }

    /** Pages forward again until the newest rows are loaded. The first pages only hold rows that were retained. */
    private suspend fun TestScope.pageBack(controller: ConversationController) {
        val loads =
            List(OLDER_WINDOWS.size) {
                val load = controller.loadNewerPageInternal(ConversationPagingOrigin.EXPLICIT)
                drain()
                load
            }
        assertEquals(ConversationPageLoad.ADVANCED, loads.last())
        assertFalse("the newest page is loaded", controller.hasMoreAfterTimeline)
    }

    /** Delivers snapshot changes to the route's observer. */
    private fun TestScope.drain() {
        Snapshot.sendApplyNotifications()
        runCurrent()
    }

    /**
     * Opens the newest window of a history longer than the controller retains and follows it as the route does. The
     * windows on the way back no longer hold the rows [removedLater], and [voiceNote] shapes the voice note's row.
     */
    private suspend fun TestScope.withHistory(
        voiceNote: (TimelineMessageRecordFfi) -> TimelineMessageRecordFfi = { it },
        removedLater: Set<Int> = emptySet(),
        block: suspend TestScope.(ConversationController, ConversationTranslationSession) -> Unit,
    ) {
        requests = 0
        val newer = OLDER_WINDOWS.dropLast(1).reversed() + listOf(SEED_WINDOW)
        val subscription =
            ScriptedConversationTimelineSubscription(
                snapshotPage = page(SEED_WINDOW, voiceNote),
                backwardsOutcomes =
                    OLDER_WINDOWS.mapTo(mutableListOf()) { TimelinePageOutcome.Advanced(page(it, voiceNote)) },
                forwardsOutcomes =
                    newer.mapTo(mutableListOf()) { TimelinePageOutcome.Advanced(page(it, voiceNote, removedLater)) },
            )
        val group = conversationTimelineTestGroup()
        val scripted = ScriptedConversationLiveSubscriptions(listOf(subscription), group)
        val controller =
            ConversationController(
                appState = conversationTimelineTestAppState(scripted.subscriptions),
                initialGroup = group,
                initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
                clockMillis = { clockMillis },
                startOnConstruction = true,
            )
        try {
            awaitConversationCondition { controller.timelineSubscription === subscription && controller.hasMoreBefore }
            val session =
                translationTestSession(backgroundScope) {
                    requests++
                    "EN:$it"
                }
            backgroundScope.launch { session.observeRenditions(controller) }
            block(controller, session)
        } finally {
            controller.onCleared()
            awaitOpenedTimelineSubscriptionsClosed(scripted)
        }
    }

    /** One authoritative window over the rows [range] without the [removed] ones. */
    private fun page(
        range: IntRange,
        voiceNote: (TimelineMessageRecordFfi) -> TimelineMessageRecordFfi = { it },
        removed: Set<Int> = emptySet(),
    ): TimelinePageFfi =
        TimelinePageFfi(
            messages =
                (range - removed).map { index ->
                    val row = timelineRecord(rowId(index), timelineAt = positionOf(index))
                    if (index == VOICE_NOTE) voiceNote(row.copy(plaintext = "")) else row
                },
            hasMoreBefore = range.first > 0,
            hasMoreAfter = range.last < NEWEST,
        )

    /** A stable message id in history order. */
    private fun rowId(index: Int): String = index.toString(16).padStart(64, '0')

    /** The timeline position of row [index]. */
    private fun positionOf(index: Int): ULong = 1_000uL + index.toULong()

    /** The attachment key of the only recording of row [index]. */
    private fun recordingOf(index: Int): String = "${rowId(index)}#0#1"

    private companion object {
        const val NEWEST = 799
        const val VOICE_NOTE = 790
        const val TYPED_MESSAGE = 780
        const val DEADLINE_SECONDS = 10_600uL
        val SEED_WINDOW = 600..NEWEST
        val OLDER_WINDOWS = listOf(450..649, 300..499, 150..349, 0..199)
    }
}
