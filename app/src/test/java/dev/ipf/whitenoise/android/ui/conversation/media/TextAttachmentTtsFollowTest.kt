package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Rect
import dev.ipf.whitenoise.android.audio.tts.SessionHarness
import dev.ipf.whitenoise.android.audio.tts.TtsState
import dev.ipf.whitenoise.android.ui.conversation.ConversationTtsFollowPolicy
import dev.ipf.whitenoise.android.ui.conversation.ConversationTtsFollowRequest
import dev.ipf.whitenoise.android.ui.conversation.ConversationTtsFollowTarget
import dev.ipf.whitenoise.android.ui.conversation.ConversationTtsSentenceLayoutRegistry
import dev.ipf.whitenoise.android.ui.conversation.TtsFollowDirection
import dev.ipf.whitenoise.android.ui.conversation.messages.RenderedTextHit
import dev.ipf.whitenoise.android.ui.conversation.messages.TtsHighlightProjectionResolver
import dev.ipf.whitenoise.android.ui.conversation.messages.preparedHitFromRenderedHit
import dev.ipf.whitenoise.android.ui.conversation.messages.readerTextLeaves
import dev.ipf.whitenoise.android.ui.conversation.messages.speakableProjection
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class TextAttachmentTtsFollowTest {
    @Test
    fun windowCoordinatesIncludeInsetsAndClampToAvailableScroll() {
        assertEquals(300, textAttachmentFollowOffset(100, 1_000, viewport, Rect(0f, 300f, 300f, 325f), request))
        assertEquals(0, textAttachmentFollowOffset(0, 1_000, viewport, Rect(0f, 50f, 300f, 75f), request))
        assertEquals(400, textAttachmentFollowOffset(350, 400, viewport, Rect(0f, 800f, 300f, 830f), request))
    }

    @Test
    fun alreadyVisibleSentenceStaysUnlessExplicitlyRevealed() {
        val sentence = Rect(0f, 120f, 300f, 150f)
        assertNull(textAttachmentFollowOffset(100, 1_000, viewport, sentence, request.copy(anchorAtTop = false)))
        assertEquals(120, textAttachmentFollowOffset(100, 1_000, viewport, sentence, request))
    }

    /** Only the exact whole-document projection exposes live or paused coordinates to the reader. */
    @Test
    fun currentProjectionOwnsSpeakingAndPausedPassagesButNeverASelectedTextQueue() =
        runTest {
            val harness = SessionHarness(this)
            val entry = textAttachmentTtsEntry(preview, "alice", "Alice", "message", 0)
            harness.speakEntries(listOf(entry))
            val playback = playback(entry, harness.controller.state.value)
            assertNotNull(textAttachmentPlaybackPassage(playback))
            harness.controller.pause()
            assertNotNull(textAttachmentPlaybackPassage(playback.copy(state = harness.controller.state.value)))
            assertNull(textAttachmentPlaybackPassage(playback.copy(isCurrent = { false })))
            assertNull(textAttachmentPlaybackPassage(playback.copy(entry = entry.copy(projectionId = "different"))))
            val otherAttachment = playback.copy(entry = entry.copy(messageIdHex = "attachment:message:1"))
            assertNull(textAttachmentPlaybackPassage(otherAttachment))
            val selected =
                textAttachmentTtsEntry(preview.copy(text = "Second sentence."), "alice", "Alice", "message", 0)
            harness.speakEntries(listOf(selected))
            assertNull(textAttachmentPlaybackPassage(playback.copy(state = harness.controller.state.value)))
        }

    /** Rendered plain-text offsets resolve through prepared speech and preserve the existing session on seek. */
    @Test
    fun realPreparedPlainAttachmentSeeksExactSentenceWithoutReplacingSession() =
        runTest {
            val harness = SessionHarness(this)
            val entry = textAttachmentTtsEntry(preview, "alice", "Alice", "message", 0)
            val hit = RenderedTextHit("plain", preview.text, preview.text.indexOf("Second"))
            assertTrue(
                harness.controller.speakAsync(
                    listOf(entry),
                    Locale.US,
                    startRenderedHit = preparedHitFromRenderedHit(entry, hit),
                ) { true },
            )
            val state = harness.controller.state.value
            val prepared = requireNotNull(harness.controller.preparedSpeechFor(entry.messageIdHex, entry.projectionId))
            val resolver = TtsHighlightProjectionResolver(entry.speakableProjection(), prepared)
            assertEquals(1, resolver.sentenceIndexAtRenderedOffset(hit))
            assertEquals(1, state.passage?.sentenceIndex)
            harness.controller.seekToSentence(entry.messageIdHex, 0, entry.projectionId)
            assertEquals(state.sessionId, harness.controller.state.value.sessionId)
            assertNull(resolver.sentenceIndexAtRenderedOffset(hit.copy(renderedText = "changed")))
        }

    /** Reopening or resuming follow reveals the paused cursor without synthesizing another utterance. */
    @Test
    fun pausedReaderReopenAndExplicitResumeRevealDoNotStartNewSpeech() =
        runTest {
            val harness = SessionHarness(this)
            val entry = textAttachmentTtsEntry(preview, "alice", "Alice", "message", 0)
            harness.speakEntries(listOf(entry))
            val spoken = harness.spokenTexts().size
            harness.controller.pause()
            val policy = ConversationTtsFollowPolicy()
            policy.observe(harness.controller.state.value, true)
            assertNull(policy.claimPendingRequest())
            assertTrue(policy.requestExplicitReveal())
            assertTrue(requireNotNull(policy.claimPendingRequest()).anchorAtTop)
            assertEquals(spoken, harness.spokenTexts().size)
            assertTrue(harness.controller.state.value is TtsState.Paused)
        }

    @Test
    fun visibleTextBeyondTheSpeechBoundNeverGuessesTheLastSentence() =
        runTest {
            val harness = SessionHarness(this)
            val bounded = preview.copy(text = "Long ".repeat(6_500) + "Unloaded tail.")
            val entry = textAttachmentTtsEntry(bounded, "alice", "Alice", "message", 0)
            harness.speakEntries(listOf(entry))
            val prepared = requireNotNull(harness.controller.preparedSpeechFor(entry.messageIdHex, entry.projectionId))
            val resolver = TtsHighlightProjectionResolver(entry.speakableProjection(), prepared)
            val last = readerTextLeaves(bounded.text).last()
            val tail = RenderedTextHit(last.leafId, last.text, last.text.indexOf("Unloaded"))
            assertNull(preparedHitFromRenderedHit(entry, tail))
            assertNull(resolver.sentenceIndexAtRenderedOffset(tail))
        }

    /** Builds a read-only projection with inert callbacks for passage-eligibility assertions. */
    private fun playback(
        entry: dev.ipf.whitenoise.android.audio.tts.TtsSpeakableEntry,
        state: TtsState,
    ) = TextAttachmentPlayback(entry, state, null, { true }, { _, _ -> null }, {})

    /** Every captured ownership dimension must still match before a seek can move a shared queue. */
    @Test
    fun staleSessionAccountSourceAndRevisionCannotSeekAnotherQueue() =
        runTest {
            val harness = SessionHarness(this)
            var currentSource = true
            var currentAccount = true
            val owner = TextAttachmentSpeechOwner(harness.controller, { currentSource }, { currentAccount })
            val entry = textAttachmentTtsEntry(preview, "alice", "Alice", "message", 0)
            harness.speakEntries(listOf(entry))
            val playback = owner.playback(entry, harness.controller.state.value) {}
            assertNotNull(playback.seek(1, entry.projectionId))
            assertEquals(
                1,
                harness.controller.state.value.passage
                    ?.sentenceIndex,
            )
            assertNull(playback.seek(0, "stale"))
            currentSource = false
            assertNull(playback.seek(0, entry.projectionId))
            currentSource = true
            currentAccount = false
            assertNull(playback.seek(0, entry.projectionId))
            assertNull(textAttachmentPlaybackPassage(owner.playback(entry, harness.controller.state.value) {}))
            currentAccount = true
            harness.speakEntries(listOf(entry))
            val replacement = harness.controller.state.value
            assertNull(playback.seek(1, entry.projectionId))
            assertEquals(replacement, harness.controller.state.value)
        }

    /** An attachment index is part of ownership, even when the parent message is the same. */
    @Test
    fun otherAttachmentNeverOwnsTheStopOrSeekAction() =
        runTest {
            val harness = SessionHarness(this)
            val owner = TextAttachmentSpeechOwner(harness.controller, { true }, { true })
            val entry = textAttachmentTtsEntry(preview, "alice", "Alice", "message", 1)
            harness.speakEntries(listOf(entry))
            org.junit.Assert.assertFalse(owner.ownsAttachment(harness.controller.state.value, "message", 0))
        }

    @Test
    fun staleInactiveCallbackCannotReplaceANewlyStartedSession() =
        runTest {
            val harness = SessionHarness(this)
            val owner = TextAttachmentSpeechOwner(harness.controller, { true }, { true })
            val entry = textAttachmentTtsEntry(preview, "alice", "Alice", "message", 0)
            var starts = 0
            val inactive = owner.playback(entry, harness.controller.state.value) { starts++ }
            harness.speakEntries(listOf(entry))
            inactive.startAt(
                dev.ipf.whitenoise.android.ui.conversation.messages
                    .RenderedTextHit("plain", preview.text, 2),
            )
            assertEquals(0, starts)
            assertEquals(0, harness.controller.state.value.sentenceIndexWithinMessage)
        }

    /** Cancelling an in-flight reader reveal restores the pending request unless user drag took ownership. */
    @Test
    fun interruptedRevealRestoresPendingRequestUnlessUserDragged() =
        runTest {
            val harness = SessionHarness(this)
            val entry = textAttachmentTtsEntry(preview, "alice", "Alice", "message", 0)
            harness.speakEntries(listOf(entry))
            val policy = ConversationTtsFollowPolicy()
            policy.observe(harness.controller.state.value, ownsSession = true)
            val layouts = ConversationTtsSentenceLayoutRegistry()
            val playbackState = mutableStateOf<TextAttachmentPlayback?>(playback(entry, harness.controller.state.value))
            val follower = TextAttachmentTtsFollow(policy, layouts, ScrollState(0), playbackState)

            // Start reveal without mounted bounds so it suspends inside snapshotFlow; cancelling restores request.
            val job = launch(start = CoroutineStart.UNDISPATCHED) { follower.reveal(viewport) }
            assertNull(policy.claimPendingRequest())
            job.cancel()
            advanceTimeBy(1)
            val restored = requireNotNull(policy.claimPendingRequest())
            assertEquals(entry.messageIdHex, restored.target.messageIdHex)

            // If user dragged before cancellation, interrupted reveal must not re-enqueue follow.
            policy.restoreInterruptedRequest(restored.target)
            val draggedJob = launch(start = CoroutineStart.UNDISPATCHED) { follower.reveal(viewport) }
            policy.onUserDrag()
            draggedJob.cancel()
            advanceTimeBy(1)
            assertNull(policy.claimPendingRequest())
        }

    /** A clipped paused sentence in the reader re-reveals without top-anchoring already-visible text. */
    @Test
    fun pausedReaderViewportClipReRevealsWithoutMovingVisibleSentence() =
        runTest {
            val harness = SessionHarness(this)
            val entry = textAttachmentTtsEntry(preview, "alice", "Alice", "message", 0)
            harness.speakEntries(listOf(entry))
            harness.controller.pause()
            val policy = ConversationTtsFollowPolicy()
            policy.observe(harness.controller.state.value, ownsSession = true)
            assertTrue(policy.requestExplicitReveal())
            val initial = requireNotNull(policy.claimPendingRequest())
            policy.onFollowSucceeded(initial.target)

            assertTrue(policy.recheckViewport(allowPaused = true))
            val recheck = requireNotNull(policy.claimPendingRequest())
            assertFalse(recheck.anchorAtTop)
            assertNull(textAttachmentFollowOffset(100, 1_000, viewport, Rect(0f, 140f, 300f, 180f), recheck))
            assertEquals(
                520,
                textAttachmentFollowOffset(100, 1_000, viewport, Rect(0f, 520f, 300f, 640f), recheck),
            )
        }

    private companion object {
        val preview =
            TextAttachmentPreview(
                TextAttachmentCandidate("notes.txt", "text/plain", TextAttachmentFormat.PlainText),
                "First sentence. Second sentence.",
            )
        val viewport = Rect(0f, 100f, 300f, 600f)
        val request =
            ConversationTtsFollowRequest(
                ConversationTtsFollowTarget(1, "attachment:message:0", 0, 2, "projection", 0uL),
                TtsFollowDirection.Forward,
                anchorAtTop = true,
            )
    }
}
