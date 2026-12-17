package dev.ipf.whitenoise.android.ui.conversation

import android.media.AudioManager
import android.speech.tts.TextToSpeech
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.TimelineEditSummaryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.audio.tts.EngineTrust
import dev.ipf.whitenoise.android.audio.tts.FakeSessionEngine
import dev.ipf.whitenoise.android.audio.tts.FakeSessionFocus
import dev.ipf.whitenoise.android.audio.tts.SessionHarness
import dev.ipf.whitenoise.android.audio.tts.TtsController
import dev.ipf.whitenoise.android.audio.tts.TtsEngineHandle
import dev.ipf.whitenoise.android.audio.tts.TtsHistoryDirection
import dev.ipf.whitenoise.android.audio.tts.TtsHistoryEdgeWalk
import dev.ipf.whitenoise.android.audio.tts.TtsHistoryPager
import dev.ipf.whitenoise.android.audio.tts.TtsHistorySession
import dev.ipf.whitenoise.android.audio.tts.TtsRenderedSeekRequest
import dev.ipf.whitenoise.android.audio.tts.TtsResolutionResult
import dev.ipf.whitenoise.android.audio.tts.TtsSpeakableEntry
import dev.ipf.whitenoise.android.audio.tts.TtsSpokenTextSpan
import dev.ipf.whitenoise.android.audio.tts.TtsState
import dev.ipf.whitenoise.android.audio.tts.TtsTextRange
import dev.ipf.whitenoise.android.audio.tts.TtsVisibleTextSpan
import dev.ipf.whitenoise.android.audio.tts.speech.PreparedRenderedHit
import dev.ipf.whitenoise.android.audio.tts.speech.PreparedSeekResolver
import dev.ipf.whitenoise.android.audio.tts.speech.PreparedSeekTarget
import dev.ipf.whitenoise.android.core.EditState
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.awaitConversationCondition
import dev.ipf.whitenoise.android.state.awaitOpenedTimelineSubscriptionsClosed
import dev.ipf.whitenoise.android.state.confirmTtsPlaybackTrust
import dev.ipf.whitenoise.android.state.conversationTimelineGroupRoster
import dev.ipf.whitenoise.android.state.conversationTimelineMemberSnapshot
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.speakAloudAutoRead
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.conversation.messages.captureTtsLongPressStart
import dev.ipf.whitenoise.android.ui.conversation.messages.isTtsLongPressStartCurrent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.Locale
import java.util.concurrent.TimeUnit

/** Covers delayed-commit revalidation, indexed revocation, history filtering, and live-tail preservation. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class TtsDelayedCommitRevalidationTest {
    @Test
    fun editedMessageDuringDelayedPreparationNeverReachesEngine() =
        withController(
            timelineRecord("m1", 1uL, "First original."),
            timelineRecord("m2", 2uL, "Second original."),
        ) { controller, _ ->
            val engine = FakeSessionEngine()
            val tts = TtsController(audioFocus = FakeSessionFocus(), preparationDispatcher = Dispatchers.IO)
            tts.attachEngine(engine)
            val entries =
                listOf(
                    entry("m1", "First original."),
                    entry("m2", "Second original."),
                )
            val hold = engine.holdNextLanguageChange()
            runBlocking {
                val startJob =
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        tts.speakAsync(
                            entries = entries,
                            locale = Locale.US,
                            isCurrent = { controller.areCapturedTtsEntriesCurrent(entries) },
                        ) { true }
                    }
                try {
                    assertTrue(hold.started.await(5, TimeUnit.SECONDS))
                    // Sender edits m2 (retaining its message ID) while language preparation is held.
                    controller.editsByTarget =
                        mapOf("m2" to EditState(latestText = "Second edited.", count = 1, versions = emptyList()))
                } finally {
                    hold.release.countDown()
                }
                startJob.join()
            }

            assertFalse(controller.areCapturedTtsEntriesCurrent(entries))
            assertTrue("superseded decrypted text must never reach the engine", engine.spoken.isEmpty())
            assertTrue(tts.state.value is TtsState.Idle)
        }

    @Test
    fun editedMessageDuringHeldConsentPromptNeverReachesEngine() =
        withController(
            timelineRecord("m1", 1uL, "Before edit."),
            timelineRecord("m2", 2uL, "Also captured."),
        ) { controller, appState ->
            val context = RuntimeEnvironment.getApplication()
            shadowOf(context.getSystemService(AudioManager::class.java))
                .setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
            val spokenTexts = mutableListOf<String>()
            val frameworkTts = recordingConsentTts(context, spokenTexts)
            val handle = TtsEngineHandle(frameworkTts, "test.external.consent", EngineTrust.Unknown)
            appState.publishTtsResolution(
                TtsResolutionResult(TextToSpeech.SUCCESS, emptyList(), "test.external.consent", handle),
            )
            try {
                val entries = listOf(entry("m1", "Before edit."), entry("m2", "Also captured."))
                val canCommit = { controller.areCapturedTtsEntriesCurrent(entries) }
                runBlocking {
                    val consent =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            if (!appState.confirmTtsPlaybackTrust(Locale.US, canCommit)) return@async false
                            appState.speakAloudAutoRead(
                                controller.group.groupIdHex,
                                entries,
                                Locale.US,
                                backgroundPreparation = true,
                                capturedLiveTailId = "m2",
                                canCommit = canCommit,
                            )
                        }
                    val prompt = requireNotNull(appState.ttsPlaybackTrust.pending)
                    // Edit m2 while the real production trust consent prompt is held open.
                    controller.editsByTarget =
                        mapOf(
                            "m2" to EditState(latestText = "Edited during consent.", count = 1, versions = emptyList()),
                        )
                    prompt.respond(true)
                    assertFalse("consent must reject stale captured entries", consent.await())
                }
                assertTrue("edited message during held consent must never reach engine", spokenTexts.isEmpty())
                assertTrue(appState.ttsController.state.value is TtsState.Idle)
            } finally {
                appState.publishTtsResolution(null)
                frameworkTts.shutdown()
            }
        }

    @Test
    fun speakFromHereDeletedSubsequentMessageNeverReachesEngine() =
        withController(
            timelineRecord("m1", 1uL, "Pressed message."),
            timelineRecord("m2", 2uL, "Subsequent message."),
        ) { controller, _ ->
            val pressedRecord = controller.timeline.first().record
            val entries =
                listOf(
                    entry("m1", "Pressed message."),
                    entry("m2", "Subsequent message."),
                )
            assertTrue(controller.areCapturedTtsEntriesCurrent(entries, fallbackRecord = pressedRecord))

            controller.deletedMessageIds = setOf("m2")
            assertFalse(controller.areCapturedTtsEntriesCurrent(entries, fallbackRecord = pressedRecord))

            val engine = FakeSessionEngine()
            val tts = TtsController(audioFocus = FakeSessionFocus())
            tts.attachEngine(engine)
            runBlocking {
                val committed =
                    tts.speakAsync(
                        entries = entries,
                        locale = Locale.US,
                        isCurrent = {
                            controller.areCapturedTtsEntriesCurrent(entries, fallbackRecord = pressedRecord)
                        },
                    ) { true }
                assertFalse(committed)
            }
            assertTrue("deleted subsequent message must prevent stale queue commit", engine.spoken.isEmpty())
        }

    @Test
    fun removedPressedMessageFromPopulatedTimelineFailsClosedInsteadOfTrustingFallback() =
        withController(
            timelineRecord("m1", 1uL, "Original message."),
            timelineRecord("m2", 2uL, "Other message."),
        ) { controller, appState ->
            val pressedRecord = controller.timeline.first().record
            val owner = captureTtsLongPressStart(null, "Original message.", controller, appState)
            val entries = listOf(entry("m1", "Original message."))
            assertFalse(owner.allowStandaloneFallback)
            assertTrue(isTtsLongPressStartCurrent(owner, pressedRecord, controller, appState))
            assertTrue(controller.areCapturedTtsEntriesCurrent(entries, pressedRecord, owner.allowStandaloneFallback))

            // Native removal drops m1 from the populated timeline without leaving an optimistic tombstone.
            controller.timeline = controller.timeline.filterNot { it.record.messageIdHex == "m1" }
            assertFalse(
                "removed row must not pass via stale fallbackRecord",
                isTtsLongPressStartCurrent(owner, pressedRecord, controller, appState),
            )
            assertFalse(
                "removed row must fail closed in entry revalidation",
                controller.areCapturedTtsEntriesCurrent(entries, pressedRecord, owner.allowStandaloneFallback),
            )

            // Even if removing m1 emptied the timeline completely, capture occurred on a populated timeline.
            controller.timeline = emptyList()
            assertFalse(isTtsLongPressStartCurrent(owner, pressedRecord, controller, appState))
            assertFalse(controller.areCapturedTtsEntriesCurrent(entries, pressedRecord, owner.allowStandaloneFallback))
        }

    @Test
    fun historyExtensionEditedOrInvalidatedDuringPreparationNeverReachesEngine() =
        runTest {
            val harness = SessionHarness(this, preparationDispatcher = StandardTestDispatcher(testScheduler))
            harness.loadTimeline("m1")
            val staleRecord = harness.record("m2")
            val invalidRecord = harness.record("m3")
            harness.pager.newerPages.addLast(listOf(staleRecord, invalidRecord))
            harness.speakConversation("m1")

            val spokenBefore = harness.engine.spoken.size
            val originalPager = harness.pager
            val dispatcher = StandardTestDispatcher(testScheduler)
            val sourceTrackedSession =
                TtsHistorySession(
                    controller = harness.controller,
                    scope = CoroutineScope(dispatcher + SupervisorJob()),
                    resolvePager = { _, _ ->
                        object : TtsHistoryPager by originalPager {
                            override suspend fun projectSpeakable(record: AppMessageRecordFfi): TtsSpeakableEntry? =
                                originalPager.projectSpeakable(record)?.copy(sourceText = record.plaintext)
                        }
                    },
                    preparationDispatcher = dispatcher,
                )
            sourceTrackedSession.onConversationSessionStarted("account", "group")
            sourceTrackedSession.settlementAwaiterForTests = {
                val m2Index = harness.pager.loaded.indexOfFirst { it.messageIdHex == "m2" }
                harness.pager.loaded[m2Index] = harness.pager.loaded[m2Index].copy(plaintext = "Edited after walk.")
                val m3Index = harness.pager.loaded.indexOfFirst { it.messageIdHex == "m3" }
                harness.pager.loaded[m3Index] = harness.pager.loaded[m3Index].copy(invalidated = true)
            }

            sourceTrackedSession.nextMessage()
            advanceUntilIdle()

            assertEquals(listOf("m1"), harness.queuedIds)
            assertEquals(spokenBefore, harness.engine.spoken.size)
        }

    @Test
    fun tenRevokedRowsDoNotBlockHistoryEdgeWalkFromReachingValidEleventhMessage() =
        runTest {
            val harness = SessionHarness(this, preparationDispatcher = StandardTestDispatcher(testScheduler))
            val anchor = harness.record("m0")
            val revoked = (1..10).map { idx -> harness.record("revoked-$idx").copy(invalidated = true) }
            val validEleventh = harness.record("valid-11")
            harness.pager.loaded.addAll(listOf(anchor) + revoked + validEleventh)

            val result =
                TtsHistoryEdgeWalk(
                    pager = harness.pager,
                    direction = TtsHistoryDirection.Newer,
                    isStale = { false },
                ).run(anchor.messageIdHex, anchor.recordedAt)

            val found = result as TtsHistoryEdgeWalk.Result.Found
            assertEquals(listOf("valid-11"), found.entries.map(TtsSpeakableEntry::messageIdHex))
        }

    @Test
    fun inWindowRenderedSeekRecomputesAndPreservesLiveTailAttachment() =
        runTest {
            val harness = SessionHarness(this, preparationDispatcher = StandardTestDispatcher(testScheduler))
            harness.loadTimeline("m1", "m2")
            val firstEntry = renderedEntry("m1", "First. Second.")
            val secondEntry = harness.entry("m2")
            harness.speakEntries(listOf(firstEntry, secondEntry))
            assertTrue(harness.session.allowsLiveAppend())

            harness.engine.complete(0)
            harness.engine.complete(1)
            assertEquals(1, harness.speakingState.messageIndex)

            val committed = CompletableDeferred<Unit>()
            val source = requireNotNull(harness.session.conversationSource.value)
            assertTrue(
                harness.session.requestRenderedSentenceSeek(
                    messageIdHex = "m1",
                    timelineAt = 1uL,
                    expectedSource = source,
                    resolveTarget = {
                        TtsRenderedSeekRequest(
                            entry = firstEntry,
                            sentenceIndex = { prepared ->
                                val offset = firstEntry.text.indexOf("Second")
                                val hit = PreparedRenderedHit("plain", firstEntry.text, offset)
                                (PreparedSeekResolver.resolve(prepared, hit) as? PreparedSeekTarget.Sentence)?.ordinal
                            },
                            canCommit = { true },
                        )
                    },
                    onCommitted = { committed.complete(Unit) },
                ),
            )
            committed.await()

            assertEquals(listOf("m1", "m2"), harness.queuedIds)
            assertTrue("in-window seek keeping the live tail must stay attached", harness.session.allowsLiveAppend())
            assertTrue(harness.session.allowsLiveAppend(reconciledNativeWindow = true))
        }

    @Test
    fun liveAppendDuringRenderedSeekPreparationPreservesLiveTailAttachment() =
        runTest {
            val harness = SessionHarness(this, preparationDispatcher = StandardTestDispatcher(testScheduler))
            harness.loadTimeline("m1")
            val m1 = renderedEntry("m1", "First. Second.")
            harness.speakEntries(listOf(m1))
            assertTrue(harness.session.allowsLiveAppend(reconciledNativeWindow = true))

            val gate = CompletableDeferred<Unit>()
            val committed = CompletableDeferred<Unit>()
            val source = requireNotNull(harness.session.conversationSource.value)
            assertTrue(
                harness.session.requestRenderedSentenceSeek(
                    messageIdHex = "m1",
                    timelineAt = 1uL,
                    expectedSource = source,
                    resolveTarget = {
                        gate.await()
                        TtsRenderedSeekRequest(
                            entry = m1,
                            sentenceIndex = { prepared ->
                                val offset = m1.text.indexOf("Second")
                                val hit = PreparedRenderedHit("plain", m1.text, offset)
                                (PreparedSeekResolver.resolve(prepared, hit) as? PreparedSeekTarget.Sentence)?.ordinal
                            },
                            canCommit = { true },
                        )
                    },
                    onCommitted = { committed.complete(Unit) },
                ),
            )
            // Native continuation appends m2 while rendered seek is suspended and visible pager still ends at m1.
            assertTrue(harness.controller.appendSpeech(harness.entry("m2"), Locale.US))
            gate.complete(Unit)
            committed.await()

            assertEquals(listOf("m1", "m2"), harness.queuedIds)
            assertTrue(
                "seek retaining the live-appended tail must remain attached",
                harness.session.allowsLiveAppend(reconciledNativeWindow = true),
            )
        }

    @Test
    fun startScopedCapturedLiveTailPreservesAttachmentWithoutLeakingAcrossStarts() =
        runTest {
            val harness = SessionHarness(this, preparationDispatcher = StandardTestDispatcher(testScheduler))
            harness.loadTimeline("m1")
            // Message B ("m2") arrives while message A ("m1") awaits consent/preparation.
            harness.loadRecord("m2")
            harness.controller.speak(listOf(harness.entry("m1")), Locale.US)
            harness.session.onConversationSessionStarted("account", "group", capturedLiveTailId = "m1")

            assertTrue(
                "arrival during consent/preparation must keep live continuation attached",
                harness.session.allowsLiveAppend(reconciledNativeWindow = true),
            )
            assertTrue(harness.session.allowsLiveAppend(reconciledNativeWindow = false))

            // A subsequent start without capturedLiveTailId must not inherit any prior start's captured tail.
            harness.controller.speak(listOf(harness.entry("m1")), Locale.US)
            harness.session.onConversationSessionStarted("account", "group")
            assertFalse(harness.session.allowsLiveAppend(reconciledNativeWindow = true))
        }

    @Test
    fun postConsentArrivalScanPreservesInitialRetryCursor() =
        withController(timelineRecord("m0", 1uL, "Earlier.")) { controller, _ ->
            val cursor =
                ConversationLiveAutoReadCursor(controller.timeline, attachedToLiveTail = true, readerStops = 0L)
            val baseRow = controller.timeline.first()
            val timelineWithM1 = controller.timeline + baseRow.withTimelineRecord(timelineRecord("m1", 2uL, "First."))
            val timelineWithM2 = timelineWithM1 + baseRow.withTimelineRecord(timelineRecord("m2", 3uL, "Second."))

            assertEquals(listOf("m1"), cursor.idleArrivals(timelineWithM1).map { it.record.messageIdHex })
            // Empty post-consent scan must NOT wipe retryFrom.
            assertTrue(cursor.idleExtend(timelineWithM1).isEmpty())
            // Non-empty post-consent scan advances cursor while preserving retryFrom from before m1.
            assertEquals(listOf("m2"), cursor.idleExtend(timelineWithM2).map { it.record.messageIdHex })

            // Superseded/hidden start calls retry() and restores BOTH m1 and m2.
            cursor.retry()
            assertEquals(listOf("m1", "m2"), cursor.idleArrivals(timelineWithM2).map { it.record.messageIdHex })

            val bothEntries = listOf(entry("m1", "First."), entry("m2", "Second."))
            val firstOnly = bothEntries.take(1)
            assertNull(capturedSpeakFromHereLiveTail(timelineWithM2, true, "m1", firstOnly, firstOnly))
            assertEquals("m2", capturedSpeakFromHereLiveTail(timelineWithM2, false, "m1", bothEntries, bothEntries))
        }

    @Test
    fun indexedRemovalBeforeTimelinePublicationFailsClosed() =
        withController(timelineRecord("m1", 1uL, "Still in published timeline.")) { controller, appState ->
            val row = controller.timeline.single()
            val owner = captureTtsLongPressStart(null, "Still in published timeline.", controller, appState)
            val captured = entry("m1", "Still in published timeline.")
            assertTrue(isTtsLongPressStartCurrent(owner, row.record, controller, appState))
            assertTrue(controller.areCapturedTtsEntriesCurrent(listOf(captured)))

            // Simulate indexed revocation in timelineItemsById before the composed timeline list publishes.
            controller.timelineItemsById.remove(row.id)
            controller.timelineItemsById.remove("msg:${row.record.messageIdHex}")

            assertFalse(
                "long-press validation must fail closed when indexed item disappears",
                isTtsLongPressStartCurrent(owner, row.record, controller, appState),
            )
            assertFalse(
                "captured entry validation must fail closed when indexed item disappears",
                controller.areCapturedTtsEntriesCurrent(listOf(captured)),
            )
        }

    @Test
    fun indexedSecondEditSupersedesStalePublishedEditMapBeforePublish() =
        withController(timelineRecord("m1", 1uL, "Original.")) { controller, appState ->
            val row = controller.timeline.single()
            controller.editsByTarget = mapOf("m1" to EditState("Edit 1.", count = 1, versions = emptyList()))
            val owner = captureTtsLongPressStart(null, "Edit 1.", controller, appState)
            val captured = entry("m1", "Edit 1.")
            assertTrue(isTtsLongPressStartCurrent(owner, row.record, controller, appState))
            assertTrue(controller.areCapturedTtsEntriesCurrent(listOf(captured)))

            // Second edit lands in timelineItemsById while editsByTarget still holds stale Edit 1.
            val edit2Projected =
                timelineRecord("m1", 1uL, "Edit 2.").copy(
                    edit = TimelineEditSummaryFfi(2uL, "edit-2", 3uL),
                )
            val edit2Row =
                row.copy(
                    record =
                        dev.ipf.whitenoise.android.core.TimelineProjector
                            .toAppMessageRecord(edit2Projected),
                    projected = edit2Projected,
                )
            controller.timelineItemsById["msg:m1"] = edit2Row

            assertFalse(
                "stale published Edit 1 must not override newer indexed Edit 2 on long-press check",
                isTtsLongPressStartCurrent(owner, row.record, controller, appState),
            )
            assertFalse(
                "stale published Edit 1 must not override newer indexed Edit 2 on entry check",
                controller.areCapturedTtsEntriesCurrent(listOf(captured)),
            )
        }

    private fun recordingConsentTts(
        context: android.content.Context,
        spokenTexts: MutableList<String>,
    ): TextToSpeech =
        object : TextToSpeech(context, null) {
            override fun setLanguage(loc: Locale?): Int = TextToSpeech.LANG_AVAILABLE

            override fun speak(
                text: CharSequence?,
                queueMode: Int,
                params: android.os.Bundle?,
                utteranceId: String?,
            ): Int {
                spokenTexts += text?.toString().orEmpty()
                return TextToSpeech.SUCCESS
            }
        }

    private fun TimelineMessage.withTimelineRecord(raw: TimelineMessageRecordFfi) =
        copy(
            id = raw.messageIdHex,
            record =
                dev.ipf.whitenoise.android.core.TimelineProjector
                    .toAppMessageRecord(raw),
        )

    private fun ConversationLiveAutoReadCursor.idleArrivals(timeline: List<TimelineMessage>) =
        arrivals(
            timeline = timeline,
            attachedToLiveTail = true,
            visible = true,
            enabled = true,
            playback = ConversationLivePlayback.Idle,
        )

    private fun ConversationLiveAutoReadCursor.idleExtend(timeline: List<TimelineMessage>) =
        extendPendingArrivals(
            timeline = timeline,
            attachedToLiveTail = true,
            visible = true,
            enabled = true,
            playback = ConversationLivePlayback.Idle,
        )

    private fun withController(
        vararg records: TimelineMessageRecordFfi,
        group: AppGroupRecordFfi = conversationTimelineTestGroup(),
        block: (ConversationController, dev.ipf.whitenoise.android.state.WhiteNoiseAppState) -> Unit,
    ) {
        val scripted =
            ScriptedConversationLiveSubscriptions(
                timelineScripts = listOf(ScriptedConversationTimelineSubscription(timelinePage(*records))),
                group = group,
            )
        val appState = conversationTimelineTestAppState(scripted.subscriptions)
        val controller =
            ConversationController(
                appState = appState,
                initialGroup = group,
                initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
                startOnConstruction = true,
            )
        try {
            awaitConversationCondition { controller.timeline.size == records.size && controller.canSendMessages }
            block(controller, appState)
        } finally {
            controller.onCleared()
            awaitOpenedTimelineSubscriptionsClosed(scripted)
        }
    }

    private fun entry(
        id: String,
        text: String,
    ) = TtsSpeakableEntry("alice", "Alice", text, messageIdHex = id, sourceText = text)

    private fun renderedEntry(
        id: String,
        text: String,
    ) = TtsSpeakableEntry(
        senderKey = "s-$id",
        senderDisplayName = "N$id",
        text = text,
        messageIdHex = id,
        timelineAt = 1uL,
        projectionId = "rendered-$id",
        spokenTextSpans =
            listOf(
                TtsSpokenTextSpan(TtsTextRange(0, text.length), TtsVisibleTextSpan("plain", 0, text.length)),
            ),
        visibleLeaves = mapOf("plain" to text),
        sourceText = text,
    )
}
