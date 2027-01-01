package dev.ipf.whitenoise.android.translation

import androidx.compose.runtime.snapshots.Snapshot
import dev.ipf.marmotkit.TimelineEditSummaryFfi
import dev.ipf.marmotkit.TimelineMessageChangeFfi
import dev.ipf.marmotkit.TimelineRemoveReasonFfi
import dev.ipf.marmotkit.TimelineUpdateTriggerFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.conversationTimelineGroupRoster
import dev.ipf.whitenoise.android.state.conversationTimelineMemberSnapshot
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.notificationChatListRow
import dev.ipf.whitenoise.android.state.publishTimelineFromIndexes
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class MessageTranslationStateTest {
    private val source = TranslationSource("message", "original", "de")

    /** Suggestions respect viewport visibility except for the selected reply's retained language. */
    @Test
    fun replyUsesItsLanguageAndChatOnlyUsesRecentUnambiguousIncomingResults() =
        runTest {
            var current = true
            val identified = mutableListOf<String>()
            val session =
                translationTestSession(backgroundScope, { current }, detectIncoming = {
                    identified += it
                    it
                }) { "English rendition" }
            val now = 100_000uL
            val recent = source.copy(messageId = "recent", text = "fr", target = "en", incomingRecordedAt = now)
            val old = recent.copy(messageId = "old", text = "de", incomingRecordedAt = 1uL)
            val mine = recent.copy(messageId = "mine", text = "it", incomingRecordedAt = null)
            listOf(recent, old, mine).forEach { session.request(it) }
            runCurrent()
            assertEquals(setOf("fr", "de"), identified.toSet())
            assertEquals("English rendition", session.renditions[recent]?.text)
            assertEquals("fr", session.suggestedTarget(null, now))
            assertEquals("de", session.suggestedTarget(old.messageId, now))

            val mixed = recent.copy(messageId = "mixed", text = "es")
            session.request(mixed)
            runCurrent()
            assertNull(session.suggestedTarget(null, now))
            assertEquals("fr", session.suggestedTarget(recent.messageId, now))

            session.remove(mixed)
            val unsupported = recent.copy(messageId = "unsupported", text = "nn")
            session.request(unsupported)
            runCurrent()
            // Nothing can be translated into the reply's language, and another message's would be the wrong one.
            assertNull(session.suggestedTarget(unsupported.messageId, now))
            assertNull(session.suggestedTarget(null, now))

            session.replyLanguage.select(old.messageId)
            session.rowExited(old)
            assertEquals("de", session.suggestedTarget(old.messageId, now))
            session.replyLanguage.revisionObserved(old.messageId, "edit")
            session.remove(unsupported)
            assertEquals("fr", session.suggestedTarget(old.messageId, now))
            current = false
            assertNull(session.suggestedTarget(old.messageId, now))
        }

    /**
     * The conversation's own edit or removal of the selected reply retires its retained language while the bubble is
     * not composed. Scrolling, an unchanged republish and the reply leaving the loaded window keep it.
     */
    @Test
    fun observedEditOrRemovalOfAnUncomposedReplyRetiresItsLanguage() =
        runTest {
            val now = 100_000uL
            val reply = timelineRecord(ConversationTimelineTestIds.MESSAGE_A, timelineAt = 10uL, plaintext = "fr")
            val other = timelineRecord(ConversationTimelineTestIds.MESSAGE_B, timelineAt = 20uL, plaintext = "de")
            // The reply is older than this window.
            val withoutReply = timelinePage(other).copy(hasMoreBefore = true)
            val controller = conversationController()
            try {
                controller.applyTimelinePage(timelinePage(reply, other), replaceWindow = true, updatePagination = true)
                val session = translationTestSession(backgroundScope, detectIncoming = { it }) { "English rendition" }
                val replyId = reply.messageIdHex
                val replySource = controller.translationSource(replyId, now)
                session.replyLanguage.select(replyId)
                session.request(replySource)
                runCurrent()
                assertEquals("fr", session.suggestedTarget(replyId, now))

                // The bubble leaves composition; nothing about the message changed.
                session.rowExited(replySource)
                session.replyLanguage.observe(replyId, controller.observedMessage(replyId))
                assertEquals("fr", session.suggestedTarget(replyId, now))
                controller.applyTimelinePage(withoutReply, replaceWindow = true, updatePagination = true)
                assertNull(controller.observedMessage(replyId))
                session.replyLanguage.observe(replyId, controller.observedMessage(replyId))
                assertEquals("fr", session.suggestedTarget(replyId, now))
                controller.applyTimelinePage(timelinePage(reply, other), replaceWindow = true, updatePagination = true)
                session.replyLanguage.observe(replyId, controller.observedMessage(replyId))
                assertEquals("fr", session.suggestedTarget(replyId, now))

                // The sender edits it into another language while it is still uncomposed.
                val edited = reply.copy(plaintext = "de", edit = TimelineEditSummaryFfi(1uL, "e1".repeat(32), 30uL))
                controller.testApplyLiveTimelineChanges(
                    listOf(
                        TimelineMessageChangeFfi.Upsert(TimelineUpdateTriggerFfi.MESSAGE_EDITED_OR_REPROJECTED, edited),
                    ),
                )
                session.replyLanguage.observe(replyId, controller.observedMessage(replyId))
                assertNull(session.suggestedTarget(replyId, now))

                // An authoritative removal retires a retained reply the same way.
                val otherSource = controller.translationSource(other.messageIdHex, now)
                session.replyLanguage.select(other.messageIdHex)
                session.request(otherSource)
                runCurrent()
                session.rowExited(otherSource)
                assertEquals("de", session.suggestedTarget(other.messageIdHex, now))
                controller.testApplyLiveTimelineChanges(
                    listOf(TimelineMessageChangeFfi.Remove(other.messageIdHex, TimelineRemoveReasonFfi.INVALIDATED)),
                )
                assertEquals(ObservedMessage.Removed, controller.observedMessage(other.messageIdHex))
                // The screen acknowledges the removal; that path retires the language even before any observation.
                session.replyLanguage.retireRemovals(
                    controller.pendingTimelineRemovedMessageIds,
                    controller::acknowledgeTimelineRemovals,
                )
                assertTrue(controller.pendingTimelineRemovedMessageIds.isEmpty())
                assertNull(session.suggestedTarget(other.messageIdHex, now))
            } finally {
                controller.onCleared()
            }
        }

    /**
     * A still-composed reply can be edited or removed before its bubble disposes. The conversation sees the change
     * first, so the disposal that follows cannot retain the language of the source it replaced.
     */
    @Test
    fun aComposedReplyChangedBeforeItsBubbleDisposesKeepsNoStaleLanguage() =
        runTest {
            val now = 100_000uL
            val reply = timelineRecord(ConversationTimelineTestIds.MESSAGE_A, timelineAt = 10uL, plaintext = "fr")
            val other = timelineRecord(ConversationTimelineTestIds.MESSAGE_B, timelineAt = 20uL, plaintext = "de")
            val controller = conversationController()
            try {
                controller.applyTimelinePage(timelinePage(reply, other), replaceWindow = true, updatePagination = true)
                val session = translationTestSession(backgroundScope, detectIncoming = { it }) { "English rendition" }
                val replyId = reply.messageIdHex
                val replySource = controller.translationSource(replyId, now)
                session.replyLanguage.select(replyId)
                session.replyLanguage.observe(replyId, controller.observedMessage(replyId))
                session.request(replySource)
                runCurrent()
                assertEquals("fr", session.suggestedTarget(replyId, now))

                val edited = reply.copy(plaintext = "de", edit = TimelineEditSummaryFfi(1uL, "e1".repeat(32), 30uL))
                controller.testApplyLiveTimelineChanges(
                    listOf(
                        TimelineMessageChangeFfi.Upsert(TimelineUpdateTriggerFfi.MESSAGE_EDITED_OR_REPROJECTED, edited),
                    ),
                )
                session.replyLanguage.observe(replyId, controller.observedMessage(replyId))
                // The bubble's old source disposes only now.
                session.rowExited(replySource)
                assertNull(session.suggestedTarget(replyId, now))

                val otherId = other.messageIdHex
                val otherSource = controller.translationSource(otherId, now)
                session.replyLanguage.select(otherId)
                session.request(otherSource)
                runCurrent()
                assertEquals("de", session.suggestedTarget(otherId, now))
                controller.testApplyLiveTimelineChanges(
                    listOf(TimelineMessageChangeFfi.Remove(otherId, TimelineRemoveReasonFfi.INVALIDATED)),
                )
                session.replyLanguage.observe(otherId, controller.observedMessage(otherId))
                session.rowExited(otherSource)
                assertNull(session.suggestedTarget(otherId, now))
            } finally {
                controller.onCleared()
            }
        }

    /** The route's observer follows the controller's reply selection and its timeline without a composed bubble. */
    @Test
    fun replyObserverRetiresTheSelectedReplyWhenTheTimelineEditsIt() =
        runTest {
            val now = 100_000uL
            val reply = timelineRecord(ConversationTimelineTestIds.MESSAGE_A, timelineAt = 10uL, plaintext = "fr")
            val controller = conversationController()
            try {
                controller.applyTimelinePage(timelinePage(reply), replaceWindow = true, updatePagination = true)
                val session = translationTestSession(backgroundScope, detectIncoming = { it }) { "English rendition" }
                val replyId = reply.messageIdHex
                val replySource = controller.translationSource(replyId, now)
                session.replyLanguage.select(replyId)
                session.request(replySource)
                runCurrent()
                session.rowExited(replySource)
                backgroundScope.launch { session.observeReplyLanguage(controller) }
                controller.replyingTo = controller.timeline.first { it.record.messageIdHex == replyId }.record
                Snapshot.sendApplyNotifications()
                runCurrent()
                assertEquals("fr", session.suggestedTarget(replyId, now))

                val edited = reply.copy(plaintext = "de", edit = TimelineEditSummaryFfi(1uL, "e1".repeat(32), 30uL))
                controller.testApplyLiveTimelineChanges(
                    listOf(
                        TimelineMessageChangeFfi.Upsert(TimelineUpdateTriggerFfi.MESSAGE_EDITED_OR_REPROJECTED, edited),
                    ),
                )
                Snapshot.sendApplyNotifications()
                runCurrent()
                assertNull(session.suggestedTarget(replyId, now))
            } finally {
                controller.onCleared()
            }
        }

    /**
     * A disappearing reply that expires leaves the timeline without an engine removal. The observer retires its
     * language then, while the same reply leaving the loaded window before expiry keeps it.
     */
    @Test
    fun replyObserverRetiresTheSelectedReplyWhenItExpires() =
        runTest {
            val now = 100_000uL
            var clockMillis = 10_000_000L
            val reply =
                timelineRecord(ConversationTimelineTestIds.MESSAGE_A, timelineAt = 10uL, plaintext = "fr")
                    .copy(retentionSeconds = 60uL, retentionExpiresAt = 20_000uL)
            val other = timelineRecord(ConversationTimelineTestIds.MESSAGE_B, timelineAt = 20uL, plaintext = "de")
            // The reply is older than this window.
            val withoutReply = timelinePage(other).copy(hasMoreBefore = true)
            val controller = conversationController(clockMillis = { clockMillis })
            try {
                controller.applyTimelinePage(timelinePage(reply, other), replaceWindow = true, updatePagination = true)
                val session = translationTestSession(backgroundScope, detectIncoming = { it }) { "English rendition" }
                val replyId = reply.messageIdHex
                val replySource = controller.translationSource(replyId, now)
                session.replyLanguage.select(replyId)
                session.request(replySource)
                runCurrent()
                backgroundScope.launch { session.observeReplyLanguage(controller) }
                backgroundScope.launch { session.observeRenditions(controller) }
                controller.replyingTo = controller.timeline.first { it.record.messageIdHex == replyId }.record
                Snapshot.sendApplyNotifications()
                runCurrent()
                assertEquals("fr", session.suggestedTarget(replyId, now))

                controller.applyTimelinePage(withoutReply, replaceWindow = true, updatePagination = true)
                Snapshot.sendApplyNotifications()
                runCurrent()
                assertNull(session.renditions[replySource])
                assertEquals("fr", session.suggestedTarget(replyId, now))
                session.rowExited(replySource)
                controller.applyTimelinePage(timelinePage(reply, other), replaceWindow = true, updatePagination = true)
                Snapshot.sendApplyNotifications()
                runCurrent()
                assertEquals("fr", session.suggestedTarget(replyId, now))

                // The foreground sweep republishes the timeline once the reply's deadline passes.
                clockMillis = 30_000_000L
                controller.publishTimelineFromIndexes()
                Snapshot.sendApplyNotifications()
                runCurrent()
                assertEquals(ObservedMessage.Removed, controller.observedMessage(replyId))
                assertNull(session.suggestedTarget(replyId, now))
            } finally {
                controller.onCleared()
            }
        }

    /** A page with the whole history shows that the reply is gone, not only outside the window. */
    @Test
    fun aWholeHistoryWithoutTheSelectedReplyRetiresItsLanguage() =
        runTest {
            val now = 100_000uL
            val reply = timelineRecord(ConversationTimelineTestIds.MESSAGE_A, timelineAt = 10uL, plaintext = "fr")
            val other = timelineRecord(ConversationTimelineTestIds.MESSAGE_B, timelineAt = 20uL, plaintext = "de")
            val controller = conversationController()
            try {
                controller.applyTimelinePage(timelinePage(reply, other), replaceWindow = true, updatePagination = true)
                val session = translationTestSession(backgroundScope, detectIncoming = { it }) { "English rendition" }
                val replyId = reply.messageIdHex
                session.replyLanguage.select(replyId)
                session.request(controller.translationSource(replyId, now))
                runCurrent()
                assertEquals("fr", session.suggestedTarget(replyId, now))

                controller.applyTimelinePage(timelinePage(other), replaceWindow = true, updatePagination = true)
                assertEquals(ObservedMessage.Removed, controller.observedMessage(replyId))
                session.replyLanguage.observe(replyId, controller.observedMessage(replyId))
                assertNull(session.suggestedTarget(replyId, now))
            } finally {
                controller.onCleared()
            }
        }

    @Test
    fun fullCacheEvictsTheOldestOffscreenRenditionBeforeAVisibleOne() =
        runTest {
            val session = translationTestSession(backgroundScope) { "Translation" }
            val sources = List(66) { source.copy(messageId = "message-$it") }
            sources.take(64).forEach {
                session.request(it)
                runCurrent()
            }
            sources.subList(1, 64).forEach(session::rowExited)
            session.toggle(sources[0])

            session.request(sources[64])
            runCurrent()

            assertEquals(64, session.renditions.size)
            assertFalse(session.renditions.getValue(sources[0]).showTranslation)
            assertFalse(sources[1] in session.renditions)
            assertTrue(sources[64] in session.renditions)

            sources.subList(2, 64).forEach(session::rowEntered)
            session.request(sources[65])
            runCurrent()

            assertEquals(64, session.renditions.size)
            assertFalse(sources[0] in session.renditions)
            assertTrue(sources[65] in session.renditions)
        }

    @Test
    fun duplicateCompositionDoesNotCreateDuplicateRequest() =
        runTest {
            val response = CompletableDeferred<String>()
            var requests = 0
            val session =
                translationTestSession(backgroundScope) {
                    requests += 1
                    response.await()
                }
            repeat(5) { session.request(source) }
            runCurrent()
            assertEquals(1, requests)
            response.complete("translation")
            runCurrent()
            assertEquals("translation", session.renditions[source]?.text)
            session.request(source)
            runCurrent()
            assertEquals(1, requests)
            session.toggle(source)
            assertFalse(session.renditions.getValue(source).showTranslation)
        }

    @Test
    fun accountOrRuntimeRetirementRejectsAnUncancellableLateCallback() =
        runTest {
            val response = CompletableDeferred<String>()
            var current = true
            val session =
                translationTestSession(backgroundScope, { current }) {
                    withContext(NonCancellable) { response.await() }
                }
            session.request(source)
            runCurrent()
            current = false
            response.complete("late plaintext")
            runCurrent()
            assertTrue(session.renditions.isEmpty())
        }

    /** Source invalidation and an owner reset each discard their previous rendition. */
    @Test
    fun explicitRemovalAndOwnerResetInvalidateOldResults() =
        runTest {
            val old = CompletableDeferred<String>()
            val fresh = CompletableDeferred<String>()
            var request = 0
            val session =
                translationTestSession(backgroundScope) {
                    request += 1
                    withContext(NonCancellable) { if (request == 1) old.await() else fresh.await() }
                }
            session.request(source)
            runCurrent()
            session.clear()
            val newSource = source.copy(text = "edited", target = "fr")
            session.request(newSource)
            runCurrent()
            old.complete("obsolete")
            fresh.complete("new rendition")
            runCurrent()
            assertEquals(setOf(newSource), session.renditions.keys)
            session.remove(newSource)
            assertTrue(session.renditions.isEmpty())
        }

    /** Row exit retains finished results and rejects a late response from cancelled work. */
    @Test
    fun offscreenRequestsAreCancelledWhileCompletedResultsAndTheirToggleStayCached() =
        runTest {
            var requests = 0
            val lateResponse = CompletableDeferred<String>()
            val session =
                translationTestSession(backgroundScope) {
                    if (++requests == 1) "Translation" else withContext(NonCancellable) { lateResponse.await() }
                }
            session.request(source)
            runCurrent()
            session.toggle(source)
            session.rowExited(source)
            assertEquals("Translation", session.renditions[source]?.text)
            assertFalse(session.renditions.getValue(source).showTranslation)

            session.rowEntered(source)
            session.request(source, automatic = true)
            runCurrent()
            assertEquals(1, requests)

            val pending = source.copy(messageId = "pending")
            session.request(pending)
            runCurrent()
            assertTrue(pending in session.pendingSources)
            session.rowExited(pending)
            assertFalse(pending in session.pendingSources)
            lateResponse.complete("Late translation")
            runCurrent()
            assertEquals(setOf(source), session.renditions.keys)

            session.clear()
            assertTrue(session.trackedSources.isEmpty())
        }

    /** Row visibility and display changes do not walk the loaded timeline again. */
    @Test
    fun cachedViewportAndToggleChangesDoNotReadTheTimeline() =
        runTest {
            val first = timelineRecord(ConversationTimelineTestIds.MESSAGE_A, timelineAt = 10uL, plaintext = "Bonjour")
            val second = timelineRecord(ConversationTimelineTestIds.MESSAGE_B, timelineAt = 20uL, plaintext = "Bonsoir")
            val controller = conversationController()
            try {
                controller.applyTimelinePage(timelinePage(first, second), replaceWindow = true, updatePagination = true)
                val tracked = controller.translationSource(first.messageIdHex, 1uL)
                val window = controller.timeline.filter { it.record.messageIdHex == first.messageIdHex }
                var reads = 0
                controller.timeline =
                    object : AbstractList<TimelineMessage>() {
                        override val size: Int get() = window.size

                        /** Count reads from the observer's unindexed timeline. */
                        override fun get(index: Int): TimelineMessage {
                            reads++
                            return window[index]
                        }
                    }
                val session = translationTestSession(backgroundScope) { "Translation" }
                backgroundScope.launch { session.observeRenditions(controller) }
                session.request(tracked)
                runCurrent()
                assertTrue(reads > 0)
                val readsBeforeViewportChanges = reads

                session.rowExited(tracked)
                Snapshot.sendApplyNotifications()
                runCurrent()
                assertEquals(readsBeforeViewportChanges, reads)
                session.toggle(tracked)
                session.rowEntered(tracked)
                Snapshot.sendApplyNotifications()
                runCurrent()

                assertEquals(readsBeforeViewportChanges, reads)
                assertFalse(session.renditions.getValue(tracked).showTranslation)
            } finally {
                controller.onCleared()
            }
        }

    /** Timeline changes retire cached plaintext for message rows that have already left composition. */
    @Test
    fun loadedTranscriptRetiresCachedOffscreenEditsDeletionsAndExpirations() =
        runTest {
            var clockMillis = 10_000_000L
            val edited = timelineRecord(ConversationTimelineTestIds.MESSAGE_A, timelineAt = 10uL, plaintext = "Bonjour")
            val deleted =
                timelineRecord(ConversationTimelineTestIds.MESSAGE_B, timelineAt = 20uL, plaintext = "Bonsoir")
            val expiring =
                timelineRecord("c".repeat(64), timelineAt = 30uL, plaintext = "Merci")
                    .copy(retentionSeconds = 60uL, retentionExpiresAt = 20_000uL)
            val controller = conversationController(clockMillis = { clockMillis })
            try {
                controller.applyTimelinePage(
                    timelinePage(edited, deleted, expiring),
                    replaceWindow = true,
                    updatePagination = true,
                )
                // A received disappearing message starts local expiry after the visit anchors a successful read.
                controller.readAnchoredAtSeconds[expiring.messageIdHex] = (clockMillis / 1_000L).toULong()
                val session = translationTestSession(backgroundScope) { "Translation" }
                backgroundScope.launch { session.observeRenditions(controller) }
                val sources =
                    listOf(edited, deleted, expiring).map { controller.translationSource(it.messageIdHex, 1uL) }
                sources.forEach { session.request(it) }
                runCurrent()
                sources.forEach(session::rowExited)
                assertEquals(sources.toSet(), session.renditions.keys)

                controller.testApplyLiveTimelineChanges(
                    listOf(
                        TimelineMessageChangeFfi.Upsert(
                            TimelineUpdateTriggerFfi.MESSAGE_EDITED_OR_REPROJECTED,
                            edited.copy(plaintext = "Salut", edit = TimelineEditSummaryFfi(1uL, "e1".repeat(32), 40uL)),
                        ),
                        TimelineMessageChangeFfi.Remove(deleted.messageIdHex, TimelineRemoveReasonFfi.INVALIDATED),
                    ),
                )
                session.retireRemovals(
                    controller.pendingTimelineRemovedMessageIds,
                    controller::acknowledgeTimelineRemovals,
                )
                assertTrue(controller.pendingTimelineRemovedMessageIds.isEmpty())
                Snapshot.sendApplyNotifications()
                runCurrent()
                assertEquals(setOf(sources.last()), session.renditions.keys)

                clockMillis = 30_000_000L
                controller.publishTimelineFromIndexes()
                assertTrue(controller.timeline.none { it.record.messageIdHex == expiring.messageIdHex })
                Snapshot.sendApplyNotifications()
                runCurrent()
                assertTrue(session.renditions.isEmpty())
            } finally {
                controller.onCleared()
            }
        }

    @Test
    fun automaticFailureIsScopedAndSuppressesFurtherRequestsUntilRetry() =
        runTest {
            var requests = 0
            val session =
                translationTestSession(backgroundScope) {
                    requests += 1
                    throw TranslationException(TranslationFailure.SOURCE_MODEL)
                }
            session.request(source, automatic = true)
            runCurrent()
            session.request(source.copy(messageId = "next"), automatic = true)
            runCurrent()
            assertEquals(1, requests)
            assertEquals(TranslationFailure.SOURCE_MODEL, session.failure)
            session.retry()
            session.request(source, automatic = true)
            runCurrent()
            assertEquals(2, requests)
        }

    @Test
    fun loadedWindowWorkIsBoundedToTwoSimultaneousRequests() =
        runTest {
            var requests = 0
            val response = CompletableDeferred<String>()
            val session =
                translationTestSession(backgroundScope) {
                    requests += 1
                    response.await()
                }
            repeat(100) { session.request(source.copy(messageId = "$it"), automatic = true) }
            runCurrent()
            assertEquals(2, requests)
            session.clear()
            assertFalse(source.copy(messageId = "0") in session.pendingSources)
        }

    @Test
    fun automaticQueueSaturationKeepsCapacityForAManualDifferentTarget() =
        runTest {
            val response = CompletableDeferred<String>()
            val session = translationTestSession(backgroundScope) { response.await() }
            repeat(16) { session.request(source.copy(messageId = "automatic-$it"), automatic = true) }
            runCurrent()
            assertEquals(15, (0 until 16).count { source.copy(messageId = "automatic-$it") in session.pendingSources })
            val manual = source.copy(messageId = "manual", target = "fr")
            session.request(manual, from = "en")
            assertTrue(manual in session.pendingSources)
            session.request(source.copy(messageId = "extra-automatic"), automatic = true)
            assertFalse(source.copy(messageId = "extra-automatic") in session.pendingSources)
            response.complete("translated")
            runCurrent()
            assertEquals("translated", session.renditions[manual]?.text)
        }

    @Test
    fun explicitManualSourceReplacesAutomaticWorkAndRejectsItsLateResult() =
        runTest {
            val automatic = CompletableDeferred<String>()
            val languages = mutableListOf<String>()
            val session =
                ConversationTranslationSession(backgroundScope, {
                    object : TranslationEngine {
                        override val identity = TranslationEngineIdentity("local", "verified", 1)
                        override val trust = TranslationTrust.LOCAL

                        override suspend fun translate(
                            text: String,
                            source: String,
                            target: String,
                        ): String {
                            languages.add(source)
                            return if (source.isEmpty()) {
                                withContext(NonCancellable) { automatic.await() }
                            } else {
                                "explicit source rendition"
                            }
                        }
                    }
                }, { true })
            session.request(source, automatic = true)
            runCurrent()
            // The production manual action clears matching work before submitting the selected language.
            session.retry()
            session.remove(source)
            session.request(source, from = "en")
            runCurrent()
            assertEquals(listOf("", "en"), languages)
            assertEquals("explicit source rendition", session.renditions[source]?.text)
            automatic.complete("obsolete detected-language rendition")
            runCurrent()
            assertEquals("explicit source rendition", session.renditions[source]?.text)
        }

    /** Automatic and manual requests carry Slovak and variant engine codes to the engine exactly as chosen. */
    @Test
    fun automaticAndManualRequestsSubmitCatalogCodesUnchanged() =
        runTest {
            val pairs = mutableListOf<Pair<String, String>>()
            val session =
                ConversationTranslationSession(backgroundScope, {
                    object : TranslationEngine {
                        override val identity = TranslationEngineIdentity("local", "verified", 1)
                        override val trust = TranslationTrust.LOCAL

                        override suspend fun translate(
                            text: String,
                            source: String,
                            target: String,
                        ): String {
                            pairs += source to target
                            return "rendition"
                        }
                    }
                }, { true })
            session.request(source.copy(messageId = "automatic", target = "sk"), automatic = true)
            session.request(source.copy(messageId = "manual", target = "en"), from = "sk")
            session.request(source.copy(messageId = "variant", target = "zh_hant"), automatic = true)
            runCurrent()
            assertEquals(listOf("" to "sk", "sk" to "en", "" to "zh_hant"), pairs)
            assertEquals("rendition", session.renditions[source.copy(messageId = "automatic", target = "sk")]?.text)
        }

    /** A target awaiting an explicit choice is rejected before the engine, rather than replaced by a default. */
    @Test
    fun emptyTargetIsRejectedBeforeTheEngine() =
        runTest {
            var requests = 0
            val session =
                translationTestSession(backgroundScope) {
                    requests += 1
                    "unexpected"
                }
            session.request(source.copy(target = ""), from = "en")
            runCurrent()
            assertEquals(0, requests)
            assertEquals(TranslationFailure.INVALID_REQUEST, session.failure)
        }

    /** Each failure with its own fix names it; anything else asks for a retry from the menu. */
    @Test
    fun recoveryNoticeNamesTheFixWhenOneIsKnown() {
        val specific =
            mapOf(
                TranslationFailure.ENGINE_UPDATE_REQUIRED to R.string.translation_engine_update_required,
                TranslationFailure.MISSING_ENGINE to R.string.translation_missing_engine,
                TranslationFailure.SOURCE_MODEL to R.string.translation_source_model_missing,
                TranslationFailure.INCOMPATIBLE_ENGINE to R.string.translation_incompatible_engine,
                TranslationFailure.CONNECTION to R.string.translation_connection_failed,
                TranslationFailure.SERVICE_DIED to R.string.translation_service_stopped,
                TranslationFailure.TIMEOUT to R.string.translation_service_stopped,
            )
        for ((failure, notice) in specific) assertEquals("$failure", notice, recoveryNotice(failure))
        for (failure in TranslationFailure.entries - specific.keys + null) {
            assertEquals("$failure", R.string.translation_recovery_notice, recoveryNotice(failure))
        }
    }

    /**
     * The menu's Translate asks nothing: the engine detects the source, an unusable target becomes the device
     * language, and a hidden translation is shown again without a second request.
     */
    @Test
    fun menuTranslateDetectsTheSourceAndReusesItsResult() =
        runTest {
            val pairs = mutableListOf<Pair<String, String>>()
            val session =
                ConversationTranslationSession(backgroundScope, {
                    object : TranslationEngine {
                        override val identity = TranslationEngineIdentity("local", "verified", 1)
                        override val trust = TranslationTrust.LOCAL

                        override suspend fun translate(
                            text: String,
                            source: String,
                            target: String,
                        ): String {
                            pairs += source to target
                            return "rendition"
                        }
                    }
                }, { true })
            val requested = session.translateMessage(source)
            runCurrent()
            assertEquals(source, requested)
            assertEquals(listOf("" to "de"), pairs)
            session.toggle(requested)
            assertEquals(requested, session.translateMessage(source))
            runCurrent()
            assertEquals(1, pairs.size)
            assertTrue(session.renditions.getValue(requested).showTranslation)

            val fallback = session.translateMessage(source.copy(messageId = "unsaved", target = "xx"))
            runCurrent()
            assertEquals(OfflineTranslatorLanguageCatalog.systemTarget(), fallback.target)
            assertEquals("" to fallback.target, pairs.last())
        }
}

/** The incoming source a composed bubble would request for [messageId] at its current revision. */
internal fun ConversationController.translationSource(
    messageId: String,
    recordedAt: ULong,
): TranslationSource {
    val record = timeline.first { it.record.messageIdHex == messageId }.record
    val revision = translationSourceRevision(record, editsByTarget[messageId])
    return TranslationSource(messageId, record.plaintext, "en", revision, incomingRecordedAt = recordedAt)
}

/** A controller over a fake core for driving live timeline changes. */
internal fun conversationController(clockMillis: () -> Long = System::currentTimeMillis): ConversationController {
    val group = conversationTimelineTestGroup()
    val subscriptions = ScriptedConversationLiveSubscriptions(emptyList(), group).subscriptions
    return ConversationController(
        appState = conversationTimelineTestAppState(subscriptions),
        initialGroup = group,
        initialMemberSnapshot = conversationTimelineMemberSnapshot(),
        initialChatListRow = notificationChatListRow(),
        accountRefOverride = ConversationTimelineTestIds.ACCOUNT_REF,
        startOnConstruction = false,
        groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
        clockMillis = clockMillis,
    )
}

/** A session whose trusted local translator sends each requested text to [translate]. */
internal fun translationTestSession(
    scope: CoroutineScope,
    current: () -> Boolean = { true },
    detectIncoming: suspend (String) -> String? = { null },
    translate: suspend (String) -> String,
): ConversationTranslationSession =
    ConversationTranslationSession(scope, {
        object : TranslationEngine {
            override val identity = TranslationEngineIdentity("local", "verified", 1)
            override val trust = TranslationTrust.LOCAL

            override suspend fun translate(
                text: String,
                source: String,
                target: String,
            ): String = translate(text)
        }
    }, current, detectIncoming)
