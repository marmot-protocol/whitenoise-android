package dev.ipf.whitenoise.android.ui.conversation

import android.media.AudioManager
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.compose.runtime.snapshots.Snapshot
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.audio.tts.EngineTrust
import dev.ipf.whitenoise.android.audio.tts.FakeHistoryPager
import dev.ipf.whitenoise.android.audio.tts.TtsEngineHandle
import dev.ipf.whitenoise.android.audio.tts.TtsEngineInfo
import dev.ipf.whitenoise.android.audio.tts.TtsResolutionResult
import dev.ipf.whitenoise.android.audio.tts.TtsSpeakableEntry
import dev.ipf.whitenoise.android.audio.tts.TtsState
import dev.ipf.whitenoise.android.audio.tts.resolveInitialLiveTail
import dev.ipf.whitenoise.android.core.EditState
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.core.TimelineProjector
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.awaitConversationCondition
import dev.ipf.whitenoise.android.state.awaitOpenedTimelineSubscriptionsClosed
import dev.ipf.whitenoise.android.state.conversationTimelineGroupRoster
import dev.ipf.whitenoise.android.state.conversationTimelineMemberSnapshot
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.saveTtsAutoReadDeviceDefault
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.Collections
import java.util.Locale
import java.util.concurrent.TimeUnit

/** Covers live auto-read arrival cap transactions, overflow tail handoff, and post-consent stale-edit retry. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class TtsLiveAutoReadTransactionTest {
    @Test
    fun commitAcceptedAdvancesOnlyToLastAcceptedMessageWhenCapTrimsOverflow() =
        withController(timelineRecord("m0", 1uL, "Earlier.")) { controller, _ ->
            val baseRow = controller.timeline.single()
            val cursor =
                ConversationLiveAutoReadCursor(controller.timeline, attachedToLiveTail = true, readerStops = 0L)
            val rows1To49 = (1..49).map { i -> baseRow.withRecord(timelineRecord("m$i", (i + 1).toULong(), "Msg $i.")) }
            val rows50To51 =
                (50..51).map { i -> baseRow.withRecord(timelineRecord("m$i", (i + 1).toULong(), "Msg $i.")) }
            val timelineWith49 = controller.timeline + rows1To49
            val timelineWith51 = timelineWith49 + rows50To51

            assertEquals(49, cursor.idleArrivals(timelineWith49).size)
            assertEquals(listOf("m50", "m51"), cursor.idleExtend(timelineWith51).map { it.record.messageIdHex })

            // Only m1..m50 fit within the 50-message cap; commitAccepted must leave m51 pending.
            cursor.commitAccepted(timelineWith51, lastAcceptedMessageIdHex = "m50", attachedToLiveTail = true)
            assertEquals(
                "overflow message beyond cap must remain eligible after commitAccepted",
                listOf("m51"),
                cursor.idleArrivals(timelineWith51).map { it.record.messageIdHex },
            )
        }

    @Test
    fun overflowAtConsentCapPreservesLiveTailAttachmentForContinuation() =
        withController(timelineRecord("m0", 1uL, "Earlier.")) { controller, _ ->
            val records0To51 =
                listOf(timelineRecord("m0", 1uL, "Earlier.")) +
                    (1..51).map { i -> timelineRecord("m$i", (i + 1).toULong(), "Msg $i.") }
            runBlocking {
                controller.applyTimelinePage(
                    timelinePage(*records0To51.toTypedArray()),
                    replaceWindow = true,
                    updatePagination = true,
                )
            }
            val accepted50 =
                (1..50).map { i ->
                    TtsSpeakableEntry("alice", "Alice", "Msg $i.", messageIdHex = "m$i", sourceText = "Msg $i.")
                }

            // Accepted 50-message queue ends at m50 while authoritative tail is m51: keep tail anchor so
            // TtsAutoReadContinuation stays attached and appends m51 even if the user leaves the conversation.
            val capturedTail = controller.capturedLiveTailForEntries(accepted50, atLiveTail = true)
            assertEquals("m50", capturedTail)

            val pager = FakeHistoryPager()
            pager.loaded.addAll(records0To51.map(TimelineProjector::toAppMessageRecord))
            val tail = resolveInitialLiveTail(pager, queueTailId = "m50", capturedLiveTailId = capturedTail)
            assertTrue("overflow batch at live tail must remain attached for continuation", tail.attached)
            assertEquals("m50", tail.knownTailId)
        }

    @Test
    fun acceptedOwnedTimelinePrefixRetainsUnacceptedArrivalsUntilContinuationQueuesThem() =
        withController(timelineRecord("m0", 1uL, "Earlier.")) { controller, _ ->
            val baseRow = controller.timeline.single()
            val m1 = baseRow.withRecord(timelineRecord("m1", 2uL, "First."))
            val m2 = baseRow.withRecord(timelineRecord("m2", 3uL, "Second."))
            val fullTimeline = controller.timeline + listOf(m1, m2)

            val prefix = acceptedOwnedTimelinePrefix(fullTimeline, queuedIds = listOf("m1"))
            assertEquals(listOf("m0", "m1"), prefix.map { it.record.messageIdHex })

            val cursor =
                ConversationLiveAutoReadCursor(controller.timeline, attachedToLiveTail = true, readerStops = 0L)
            cursor.arrivals(
                timeline = prefix,
                attachedToLiveTail = true,
                visible = true,
                enabled = true,
                playback = ConversationLivePlayback.OwnedQueue,
            )

            // Queue finishes before continuation appends m2: cursor must still yield m2 when Idle returns.
            assertEquals(
                listOf("m2"),
                cursor.idleArrivals(fullTimeline).map { it.record.messageIdHex },
            )
        }

    @Test
    fun staleEditDuringHeldConsentRollsBackCursorAndRetriesWithCurrentRows() =
        withController(timelineRecord("m0", 1uL, "Initial.")) { controller, appState ->
            val spokenTexts = Collections.synchronizedList(mutableListOf<String>())
            val frameworkTts = attachUsableUnapprovedTts(appState, spokenTexts)
            appState.saveTtsAutoReadDeviceDefault(true)
            appState.setAppInForeground(true, dismissRetainedVisibleConversation = false)
            appState.setActiveConversationFromUi(ConversationTimelineTestIds.ACCOUNT_REF, controller.group.groupIdHex)
            val live = liveAutoReadFor(appState, controller)
            try {
                runBlocking {
                    val listenJob = launch(Dispatchers.Main.immediate) { live.listen() }
                    try {
                        publishArrivals(controller)
                        awaitCondition("first consent prompt opens for initial batch") {
                            appState.ttsPlaybackTrust.pending != null
                        }
                        val firstPrompt = requireNotNull(appState.ttsPlaybackTrust.pending)
                        // Edit m2 while consent is held so post-consent commit rejects stale batch and retries.
                        controller.editsByTarget =
                            mapOf("m2" to EditState(latestText = "Edited B.", count = 1, versions = emptyList()))
                        firstPrompt.respond(true)

                        awaitCondition("retry pass opens fresh consent prompt for current rows") {
                            val next = appState.ttsPlaybackTrust.pending
                            next != null && next !== firstPrompt
                        }
                        val retryPrompt = requireNotNull(appState.ttsPlaybackTrust.pending)
                        assertNotSame(firstPrompt, retryPrompt)
                        retryPrompt.respond(true)

                        awaitCondition("retry speaks unchanged A and edited B") {
                            appState.ttsController.state.value is TtsState.Speaking && spokenTexts.size >= 2
                        }
                        assertEquals(listOf("m1", "m2"), appState.ttsController.queuedMessageIds())
                        assertTrue(
                            "unchanged arrival A must survive retry",
                            spokenTexts.any { "Keep unchanged A." in it },
                        )
                        assertTrue("edited arrival B must be spoken on retry", spokenTexts.any { "Edited B." in it })
                        assertFalse("superseded draft must never reach engine", spokenTexts.any { "Draft B." in it })
                    } finally {
                        listenJob.cancel()
                        // The listener finishes cancelling on the main looper, which runBlocking would otherwise park.
                        awaitCondition("live auto-read listener stops") { listenJob.isCompleted }
                    }
                }
            } finally {
                appState.stopSpeaking()
                appState.publishTtsResolution(null)
                frameworkTts.shutdown()
            }
        }

    @Test
    fun staleEditDuringPostConsentPreparationRollsBackCursorAndRetriesWithCurrentRows() =
        withController(timelineRecord("m0", 1uL, "Initial.")) { controller, appState ->
            val spokenTexts = Collections.synchronizedList(mutableListOf<String>())
            val frameworkTts = attachUsableUnapprovedTts(appState, spokenTexts)
            appState.saveTtsAutoReadDeviceDefault(true)
            appState.setAppInForeground(true, dismissRetainedVisibleConversation = false)
            appState.setActiveConversationFromUi(ConversationTimelineTestIds.ACCOUNT_REF, controller.group.groupIdHex)
            var mutatedPostConsent = false
            val live =
                liveAutoReadFor(appState, controller) { record ->
                    val edited = controller.editsByTarget[record.messageIdHex]?.latestText
                    val body = requireNotNull(MessageProjector.copyableText(record, edited))
                    if (record.messageIdHex == "m2" && !mutatedPostConsent) {
                        mutatedPostConsent = true
                        controller.editsByTarget =
                            mapOf("m2" to EditState(latestText = "Edited B.", count = 1, versions = emptyList()))
                    }
                    TtsSpeakableEntry("alice", "Alice", body, messageIdHex = record.messageIdHex, sourceText = body)
                }
            try {
                runBlocking {
                    val listenJob = launch(Dispatchers.Main.immediate) { live.listen() }
                    try {
                        publishTimeline(controller, timelineRecord("m1", 2uL, "Keep unchanged A."))
                        awaitCondition("consent prompt opens for m1") { appState.ttsPlaybackTrust.pending != null }
                        // m2 arrives while consent is held, then mutates during post-consent projection/preparation.
                        publishTimeline(
                            controller,
                            timelineRecord("m1", 2uL, "Keep unchanged A."),
                            timelineRecord("m2", 3uL, "Draft B."),
                        )
                        requireNotNull(appState.ttsPlaybackTrust.pending).respond(true)

                        awaitCondition("post-consent retry speaks unchanged A and edited B") {
                            appState.ttsController.state.value is TtsState.Speaking && spokenTexts.size >= 2
                        }
                        assertTrue("post-consent projection hook must have fired", mutatedPostConsent)
                        assertEquals(listOf("m1", "m2"), appState.ttsController.queuedMessageIds())
                        assertTrue(spokenTexts.any { "Keep unchanged A." in it })
                        assertTrue(spokenTexts.any { "Edited B." in it })
                        assertFalse("superseded draft must never reach engine", spokenTexts.any { "Draft B." in it })
                    } finally {
                        listenJob.cancel()
                        // The listener finishes cancelling on the main looper, which runBlocking would otherwise park.
                        awaitCondition("live auto-read listener stops") { listenJob.isCompleted }
                    }
                }
            } finally {
                appState.stopSpeaking()
                appState.publishTtsResolution(null)
                frameworkTts.shutdown()
            }
        }

    private suspend fun publishArrivals(controller: ConversationController) =
        publishTimeline(
            controller,
            timelineRecord("m1", 2uL, "Keep unchanged A."),
            timelineRecord("m2", 3uL, "Draft B."),
        )

    private suspend fun publishTimeline(
        controller: ConversationController,
        vararg extra: TimelineMessageRecordFfi,
    ) {
        controller.applyTimelinePage(
            timelinePage(timelineRecord("m0", 1uL, "Initial."), *extra),
            replaceWindow = true,
            updatePagination = true,
        )
        Snapshot.sendApplyNotifications()
    }

    private fun liveAutoReadFor(
        appState: WhiteNoiseAppState,
        controller: ConversationController,
        project: suspend (AppMessageRecordFfi) -> TtsSpeakableEntry? = { record ->
            val edited = controller.editsByTarget[record.messageIdHex]?.latestText
            val body = requireNotNull(MessageProjector.copyableText(record, edited))
            TtsSpeakableEntry("alice", "Alice", body, messageIdHex = record.messageIdHex, sourceText = body)
        },
    ): ConversationLiveAutoRead =
        ConversationLiveAutoRead(
            appState = appState,
            controller = controller,
            lifecycle = resumedLifecycle(),
            captureOwner = { { true } },
            project = project,
        )

    private fun attachUsableUnapprovedTts(
        appState: WhiteNoiseAppState,
        spokenTexts: MutableList<String>,
    ): TextToSpeech {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context.getSystemService(AudioManager::class.java))
            .setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        val tts =
            object : TextToSpeech(context, null) {
                @Volatile
                private var progressListener: UtteranceProgressListener? = null

                override fun setLanguage(loc: Locale?): Int = TextToSpeech.LANG_AVAILABLE

                override fun setOnUtteranceProgressListener(listener: UtteranceProgressListener?): Int {
                    progressListener = listener
                    return TextToSpeech.SUCCESS
                }

                override fun speak(
                    text: CharSequence?,
                    queueMode: Int,
                    params: Bundle?,
                    utteranceId: String?,
                ): Int {
                    spokenTexts += text?.toString().orEmpty()
                    if (spokenTexts.size == 1 && utteranceId != null) {
                        val activeListener = progressListener
                        Thread {
                            Thread.sleep(20)
                            activeListener?.onStart(utteranceId)
                            activeListener?.onDone(utteranceId)
                        }.apply { isDaemon = true }.start()
                    }
                    return TextToSpeech.SUCCESS
                }
            }
        val pkg = "test.live.transaction"
        val handle = TtsEngineHandle(tts, pkg, EngineTrust.Unknown)
        val engines = listOf(TtsEngineInfo(pkg, "Test Engine", EngineTrust.Unknown))
        appState.publishTtsResolution(TtsResolutionResult(TextToSpeech.SUCCESS, engines, pkg, handle))
        assertTrue("non-empty usable engine list must enable playback", appState.ttsCanOfferPlayback)
        return tts
    }

    private fun resumedLifecycle(): LifecycleRegistry =
        LifecycleRegistry
            .createUnsafe(
                object : LifecycleOwner {
                    override val lifecycle: Lifecycle get() = error("unused")
                },
            ).apply { currentState = Lifecycle.State.RESUMED }

    private fun awaitCondition(
        description: String,
        predicate: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!predicate() && System.nanoTime() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(10)
        }
        ShadowLooper.idleMainLooper()
        assertTrue(description, predicate())
    }

    private fun TimelineMessage.withRecord(raw: TimelineMessageRecordFfi) =
        copy(
            id = raw.messageIdHex,
            record = TimelineProjector.toAppMessageRecord(raw),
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
        block: (ConversationController, WhiteNoiseAppState) -> Unit,
    ) {
        val scripted =
            ScriptedConversationLiveSubscriptions(
                timelineScripts =
                    listOf(
                        ScriptedConversationTimelineSubscription(timelinePage(*records)),
                        ScriptedConversationTimelineSubscription(snapshotPage = null),
                    ),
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
}
