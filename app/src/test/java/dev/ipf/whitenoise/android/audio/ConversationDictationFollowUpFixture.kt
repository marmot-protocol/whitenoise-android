package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.audio.ConversationDictationDeliveryMode.PasteIntoDraft
import dev.ipf.whitenoise.android.audio.ConversationDictationDeliveryMode.SendOnFinish
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import dev.ipf.whitenoise.android.audio.ConversationDictationRecognitionSession as RecognitionSession

/** How a send that the fixture holds back ends once the test lets it go on. */
internal enum class HeldSendEnd {
    /** The message is handed over and its pending row appears. */
    Pending,

    /** The message is handed over, but the transport never confirms it. */
    Unconfirmed,

    /** A check refuses the message after it took its draft, so nothing is handed over. */
    Refused,
}

/**
 * A controller whose first dictation, session 1 for chat "group", is already being transcribed, with recorders that
 * only count what the controller asks of them.
 *
 * With [holdsSends] every Send stops before its handover until [endSend], as a translation or an attachment that is
 * still prepared would hold it. A [membership] answer that is not given yet holds every membership check instead.
 * With [sendsAfterSilence] a pause in a live recording chooses Send.
 */
internal class DictationFollowUpFixture(
    sendScope: CoroutineScope? = null,
    private val holdsSends: Boolean = false,
    membership: CompletableDeferred<ConversationDictationTargetValidation>? = null,
    sendsAfterSilence: Boolean = false,
) {
    val platform = FakeFollowUpPlatform()
    val scheduler = ConversationDictationControllerHarness.FakeTimeoutScheduler()

    /** What Send handed to the chat, translated without its composer. */
    val sent = mutableListOf<String>()

    /** Source text handed to the detached translator. */
    val translatedSources = mutableListOf<String>()

    /** The App Lock generation when unlocked, or null while locked. */
    var translationLockGeneration: Long? = 0L

    val drafts = mutableMapOf<String, TextFieldValue>()

    /** Every draft the controller wrote, by chat, in order. */
    val draftWrites = mutableListOf<Pair<String, String>>()
    val removed = mutableSetOf<String>()

    /** The replies whose message is gone. */
    val lostReplies = mutableSetOf<String>()
    val failedDraftReads = mutableSetOf<String>()

    /** Whether Android lets the foreground service start. */
    var serviceStarts = true

    /** Simulates a queued service start whose Android callback has not arrived yet. */
    var deferServiceReady = false

    /** How often the controller asked for the foreground service. */
    var serviceStartRequests = 0

    /** How often the controller stopped the foreground service. */
    var serviceStops = 0

    /** Chats whose draft holds a translation that the person edited by hand. */
    val editedTranslations = mutableSetOf<String>()

    /** Whether the composer still shows the reply that a dictation captured. */
    var replyShown = true

    /** The sends that wait for [endSend], oldest first. */
    val held = mutableListOf<Pair<ConversationDictationSendRequest, CompletableDeferred<HeldSendEnd>>>()
    private val revisions = mutableMapOf<String, Long>()
    var draft: TextFieldValue
        get() = drafts["group"] ?: TextFieldValue()
        set(value) {
            drafts["group"] = value
        }
    val target =
        ConversationDictationTarget("account", "group", TextFieldValue(), 0L, ConversationDictationMode.InApp)
    val controller =
        ConversationDictationController(
            platform = platform,
            readDraft = { _, group ->
                check(!failedDraftReads.remove(group))
                ConversationDictationDraftSnapshot(
                    drafts[group] ?: TextFieldValue(),
                    revisions[group] ?: 0L,
                    editedTranslationWaits = group in editedTranslations,
                )
            },
            writeDraft = { _, group, expected, value -> write(group, expected, value) },
            providerDisclosureAccepted = { true },
            markProviderDisclosureAccepted = {},
            scheduleTimeout = scheduler::schedule,
            targetAvailable = { _, group -> group !in removed },
            targetReplyAvailable = { _, _, reply -> replyShown && reply !in lostReplies },
            targetValidator = membership?.let { answer -> { _, _ -> answer.await() } },
            targetValidationScope = sendScope,
            finishAfterSilenceMillis = { 3_000L.takeIf { sendsAfterSilence } },
            silenceDeliveryMode = { if (sendsAfterSilence) SendOnFinish else PasteIntoDraft },
            startDurableSession = { _, ready ->
                serviceStartRequests++
                if (serviceStarts && !deferServiceReady) ready()
                serviceStarts
            },
            stopDurableSession = { serviceStops++ },
            sendTranscriptIfOriginUnchanged = { request -> if (holdsSends) heldSend(request) else handOver(request) },
            translationLockGeneration = { translationLockGeneration },
            detachedTranslation = { _, choice ->
                ConversationDictationTranslation(choice, { 1L }) { source ->
                    translatedSources += source
                    "${choice.target}: $source"
                }
            },
        ).apply {
            nextSessionId = 1L
            state = ConversationDictationState.Processing(1L, target)
            finishRequested = true
            foregroundMicrophoneRequired = false
        }

    /** Lets the oldest held send for [group] go on and end as [end]. */
    fun endSend(
        group: String,
        end: HeldSendEnd = HeldSendEnd.Pending,
    ) {
        val entry = held.first { it.first.groupIdHex == group }
        held.remove(entry)
        entry.second.complete(end)
    }

    /** Stores a draft as the host does: only over the revision it was read at once [holdsSends] tracks revisions. */
    private fun write(
        group: String,
        expected: Long,
        value: TextFieldValue,
    ): Long? {
        val current = revisions[group] ?: 0L
        if (holdsSends && expected != current) return null
        drafts[group] = value
        draftWrites += group to value.text
        if (holdsSends) revisions[group] = current + 1L
        return revisions[group] ?: 0L
    }

    /** Hands the message over at once and reports it as accepted. */
    private fun handOver(request: ConversationDictationSendRequest): Boolean {
        val accepted = request.beginDispatch()
        if (accepted) sent += request.payload
        return accepted
    }

    /** Waits for [endSend] before the handover, then ends the send as the test asked. */
    private suspend fun heldSend(request: ConversationDictationSendRequest): Boolean {
        val gate = CompletableDeferred<HeldSendEnd>()
        held += request to gate
        return when (gate.await()) {
            HeldSendEnd.Pending -> handOver(request).also { if (it) request.onPendingShown() }
            HeldSendEnd.Unconfirmed -> {
                handOver(request)
                false
            }
            HeldSendEnd.Refused -> {
                if (request.reserveDispatch()) request.onDispatchRejectedBeforeTransport()
                false
            }
        }
    }
}

/**
 * A fixture whose sends are held, with Send chosen for the first dictation. With [membership] every membership check
 * waits for its answer instead.
 */
internal fun heldSendFixture(membership: CompletableDeferred<ConversationDictationTargetValidation>? = null) =
    DictationFollowUpFixture(
        sendScope = CoroutineScope(Dispatchers.Unconfined),
        holdsSends = true,
        membership = membership,
    ).also {
        it.controller.completion.intent
            .choose(ConversationDictationDeliveryMode.SendOnFinish)
    }

/** Queues a recording for chat "bob", finishes it with Send, and lets the first dictation reach its own Send. */
internal fun DictationFollowUpFixture.firstSendMakesWayForBob() {
    assertTrue(controller.queueDictation("account", "bob", null))
    controller.send()
    platform.pendingAudio = false
    controller.validateAndDeliverTranscript(1L, target, "first")
    assertEquals(listOf(1L), controller.asideDeliveries.all.map { it.sessionId })
    assertEquals("bob", controller.state.target?.groupIdHex)
}

/** Transcribes the recording in the slot as [words] and lets its Send end. */
internal fun DictationFollowUpFixture.deliverSlot(
    words: String,
    end: HeldSendEnd = HeldSendEnd.Pending,
) {
    val target = requireNotNull(controller.state.target)
    platform.pendingAudio = false
    controller.validateAndDeliverTranscript(requireNotNull(controller.state.sessionId), target, words)
    endSend(target.groupIdHex, end)
}

/** Counts recorders and recognizers, and keeps follow-up recorders by the session they were opened for. */
internal class FakeFollowUpPlatform : ConversationDictationPlatform {
    var captures = 0
    var recognizers = 0
    val open = mutableSetOf<Long>()
    val discarded = mutableListOf<Long>()
    val adopted = mutableListOf<Long>()

    /** The sessions whose waiting recorder the controller finished. */
    val finished = mutableListOf<Long>()

    /** What the controller runs when the waiting recorder of a session closes by itself. */
    val captureClosed = mutableMapOf<Long, () -> Unit>()
    lateinit var discardedCaptureClosed: () -> Unit

    /** Whether the recorder of a cancelled session stays open until the test calls [closeSessionCapture]. */
    var holdsSessionCaptureClosure = false

    /** Number of attempts to interrupt a stuck recorder, independent of native closure. */
    var forcedCloseAttempts = 0
        private set

    /** A forced stop can still block. Only [closeSessionCapture] acknowledges native release. */
    override fun forceCallerAudioCaptureClosure(onClosed: () -> Unit): Boolean {
        forcedCloseAttempts++
        return discardCallerAudio(onClosed)
    }

    private val sessionCaptureClosures = mutableListOf<() -> Unit>()

    /** Whether the next recorder for a waiting recording refuses to open. */
    var refusesFollowUp = false

    /** Whether the session capture still holds audio that was not transcribed. An adopted recording always does. */
    var pendingAudio = true

    /** Whether a failed recording's audio can be set aside for its chat. Off unless a test turns it on. */
    var parksAudio = false

    /** The microphone permission is granted. */
    override fun hasRecordAudioPermission() = true

    /** A speech service is installed. */
    override fun recognitionAvailable() = true

    /** The app records for itself, so a recording can wait beside the one being transcribed. */
    override fun followUpCaptureSupported() = true

    /** Recorders that only remember which sessions opened, finished, were discarded or adopted. */
    override fun followUpCaptures() =
        object : ConversationDictationFollowUpCaptures {
            /** Opens a recorder for [sessionId]. */
            override fun beginFollowUp(sessionId: Long): Boolean {
                if (refusesFollowUp) return false
                captures++
                open += sessionId
                return true
            }

            /** Keeps the callback, so that a test decides when the recorder stops by itself. */
            override fun onFollowUpClosed(
                sessionId: Long,
                onClosed: () -> Unit,
            ) {
                captureClosed[sessionId] = onClosed
            }

            /** Closes the recorder at once and keeps its audio. */
            override fun finishFollowUp(
                sessionId: Long,
                onClosed: () -> Unit,
            ): Boolean {
                finished += sessionId
                onClosed()
                return sessionId in open
            }

            /** Drops the recording, its closure is reported when the test calls [discardedCaptureClosed]. */
            override fun discardFollowUp(
                sessionId: Long,
                onClosed: () -> Unit,
            ): Boolean {
                if (!open.remove(sessionId)) return false
                discarded += sessionId
                discardedCaptureClosed = onClosed
                return true
            }

            /** Makes the recording the session capture, with audio that waits to be transcribed. */
            override fun adoptFollowUp(sessionId: Long): Boolean {
                adopted += sessionId
                pendingAudio = true
                return open.remove(sessionId)
            }
        }

    /** Reports [pendingAudio]. */
    override fun callerAudioHasPending() = pendingAudio

    /**
     * Drops the session's audio. Without a recorder that is still closing there is nothing to wait for. With one, every
     * caller is told when it is closed, as the capture owner tells every observer of the recorder it is closing.
     */
    override fun discardCallerAudio(onClosed: () -> Unit): Boolean {
        if (!holdsSessionCaptureClosure) return false
        sessionCaptureClosures += onClosed
        return true
    }

    /** The recorder that was closing is closed. Everyone who waited for it hears of it, in the order they asked. */
    fun closeSessionCapture() {
        holdsSessionCaptureClosure = false
        val waiting = sessionCaptureClosures.toList()
        sessionCaptureClosures.clear()
        waiting.forEach { it() }
    }

    /** Sets the session's audio aside when [parksAudio] allows it, after which the session capture holds none. */
    override fun parkCallerAudio(): ConversationDictationParkedAudio? {
        if (!parksAudio) return null
        pendingAudio = false
        return object : ConversationDictationParkedAudio {
            /** Puts the audio back into the session capture. */
            override fun restore(): Boolean {
                pendingAudio = true
                return true
            }

            /** Drops the audio. */
            override fun discard() = Unit
        }
    }

    /** Counts a recognizer that never answers, the tests deliver its transcript themselves. */
    override fun createSession(listener: ConversationDictationRecognitionListener): RecognitionSession {
        recognizers++
        return object : RecognitionSession {
            /** The app records for this recognizer. */
            override fun usesCallerAudioCapture() = true

            /** Starts nothing. */
            override fun start() = Unit

            /** Stops nothing. */
            override fun stop() = Unit

            /** Cancels nothing. */
            override fun cancel() = Unit

            /** Frees nothing. */
            override fun destroy() = Unit
        }
    }
}
