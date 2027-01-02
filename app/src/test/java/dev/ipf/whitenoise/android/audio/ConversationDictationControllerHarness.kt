package dev.ipf.whitenoise.android.audio

import androidx.compose.runtime.MutableState
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.state.AppConversationDictation
import dev.ipf.whitenoise.android.state.ConversationUnsavedEdits
import kotlinx.coroutines.CoroutineScope
import org.junit.Assert.assertTrue

/** Deterministic controller harness shared by the dictation controller tests. */
open class ConversationDictationControllerHarness {
    /** Exhausts the exact final PCM's bounded automatic retry budget before terminal assertions. */
    internal fun exhaustFinalNoMatch(fixture: Fixture) {
        repeat(3) {
            fixture.platform.session.callerAudioFinalChunk = true
            fixture.platform.listener.onError(ConversationDictationFailure.NoMatch)
            if (fixture.controller.state is ConversationDictationState.Starting) fixture.scheduler.runDelay(50L)
        }
    }

    /** Reproduces a recognized segment followed by a provider-rejected nonzero tail. */
    internal fun failRecognizedTail(
        fixture: Fixture,
        send: Boolean,
    ) {
        fixture.platform.pendingCallerAudio = true
        val created = fixture.platform.sessions.size
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        if (fixture.platform.sessions.size == created) fixture.scheduler.advanceBy(500L)
        fixture.platform.listener.onResult("first")
        fixture.scheduler.runDelay(500L)
        if (send) fixture.controller.send() else fixture.controller.paste()
        repeat(2) {
            fixture.platform.listener.onError(ConversationDictationFailure.NoSpeech)
            fixture.scheduler.runDelay(50L)
        }
        fixture.platform.listener.onError(ConversationDictationFailure.NoSpeech)
        assertTrue(
            fixture.controller.state is ConversationDictationState.Failed ||
                fixture.controller.state is ConversationDictationState.Processing ||
                fixture.controller.hasParkedComposerAudio(ACCOUNT, GROUP),
        )
        assertTrue(fixture.platform.pendingCallerAudio || fixture.controller.hasParkedComposerAudio(ACCOUNT, GROUP))
    }

    /** Stands in for the dictation controller the app would build on first use. */
    internal fun AppConversationDictation.useController(controller: ConversationDictationController) {
        val field = AppConversationDictation::class.java.getDeclaredField("initialized\$delegate")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        (field.get(this) as MutableState<ConversationDictationController?>).value = controller
    }

    /** Builds a deterministic controller harness with injectable ownership, validation, and delivery seams. */
    internal fun fixture(
        draft: TextFieldValue,
        onDraftWritten: (TextFieldValue) -> Unit = {},
        targetAvailable: () -> Boolean = { true },
        targetReplyAvailable: (String?) -> Boolean? = { true },
        targetReplyDeleted: (String?) -> Boolean = { false },
        targetValidator: (suspend (String, String) -> ConversationDictationTargetValidation)? = null,
        targetValidationScope: CoroutineScope? = null,
        onBeforeRecognition: (ConversationDictationTarget) -> Unit = {},
        onAfterAudioCapture: () -> Unit = {},
        platform: FakePlatform = FakePlatform(),
        tryAcquireMicrophone: () -> Boolean = { true },
        releaseMicrophone: () -> Unit = {},
        startDurableSession: (String, () -> Unit) -> Boolean = { _, ready ->
            ready()
            true
        },
        stopDurableSession: () -> Unit = {},
        finishAfterSilenceMillis: () -> Long? = { null },
        pauseOtherAudio: () -> Boolean = { true },
        silenceDeliveryMode: () -> ConversationDictationDeliveryMode = {
            ConversationDictationDeliveryMode.PasteIntoDraft
        },
        sendTranscriptIfOriginUnchanged: suspend (ConversationDictationSendRequest) -> Boolean = { false },
        detachedTranslation: (
            target: ConversationDictationTarget,
            choice: ConversationDictationTranslationChoice,
        ) -> ConversationDictationTranslation? = { _, _ -> null },
        onReadinessEvent: (ConversationDictationReadinessEvent) -> Unit = {},
        onRecoveryExpired: () -> Unit = {},
        onRecoveryElsewhere: (ConversationDictationTarget) -> Boolean = { true },
        onSendBlocked: (ConversationDictationFailure?) -> Unit = {},
        onDraftRead: () -> Unit = {},
        allowDraftWrite: () -> Boolean = { true },
        appLocked: () -> Boolean = { false },
        appUnlockEvaluationPending: () -> Boolean = { false },
        mountedEdits: () -> ConversationUnsavedEdits? = { null },
    ): Fixture {
        val scheduler = FakeTimeoutScheduler()
        val drafts = mutableMapOf(key() to draft)
        val revisions = mutableMapOf(key() to 0L)
        val writer = FixtureDraftWriter(drafts, revisions, allowDraftWrite, onDraftWritten)
        val controller =
            ConversationDictationController(
                platform = platform,
                microphoneRecoveryAllowed = { !appLocked() && !appUnlockEvaluationPending() },
                readDraft = { account, group ->
                    onDraftRead()
                    val current = account to group
                    ConversationDictationDraftSnapshot(drafts.getValue(current), revisions[current] ?: 0L)
                },
                writeDraft = { account, group, expectedRevision, value ->
                    dev.ipf.whitenoise.android.state.writeConversationDictationDraftWhenUnlocked(
                        appLocked(),
                        appUnlockEvaluationPending(),
                    ) {
                        writer.write(account, group, expectedRevision, value)
                    }
                },
                completionWrite = { account, group, expectedRevision, value ->
                    if (appLocked() || appUnlockEvaluationPending()) {
                        ConversationDictationDraftWrite.DeferredByHost
                    } else {
                        writer
                            .write(account, group, expectedRevision, value)
                            ?.let { ConversationDictationDraftWrite.Written(it) }
                            ?: ConversationDictationDraftWrite.Refused
                    }
                },
                mountedEdits = { _, _ -> mountedEdits() },
                targetAvailable = { _, _ -> targetAvailable() },
                targetReplyAvailable = { _, _, replyToMessageIdHex -> targetReplyAvailable(replyToMessageIdHex) },
                targetReplyDeleted = { _, _, replyToMessageIdHex -> targetReplyDeleted(replyToMessageIdHex) },
                targetValidator = targetValidator,
                targetValidationScope = targetValidationScope,
                onBeforeRecognition = onBeforeRecognition,
                onAfterAudioCapture = onAfterAudioCapture,
                tryAcquireMicrophone = tryAcquireMicrophone,
                releaseMicrophone = releaseMicrophone,
                startDurableSession = startDurableSession,
                stopDurableSession = stopDurableSession,
                providerDisclosureAccepted = { true },
                markProviderDisclosureAccepted = {},
                elapsedRealtime = scheduler::now,
                scheduleTimeout = scheduler::schedule,
                finishAfterSilenceMillis = finishAfterSilenceMillis,
                pauseOtherAudio = pauseOtherAudio,
                silenceDeliveryMode = silenceDeliveryMode,
                sendTranscriptIfOriginUnchanged = sendTranscriptIfOriginUnchanged,
                detachedTranslation = detachedTranslation,
                onReadinessEvent = onReadinessEvent,
                onRecoveryExpired = onRecoveryExpired,
                onRecoveryElsewhere = onRecoveryElsewhere,
                onSendBlocked = onSendBlocked,
            )
        return Fixture(controller, platform, scheduler, drafts, revisions) { writer.writes }
    }

    /** Shares the exact successful CAS mutation and callback order between both fixture writers. */
    private class FixtureDraftWriter(
        private val drafts: MutableMap<Pair<String, String>, TextFieldValue>,
        private val revisions: MutableMap<Pair<String, String>, Long>,
        private val allowDraftWrite: () -> Boolean,
        private val onDraftWritten: (TextFieldValue) -> Unit,
    ) {
        var writes = 0
            private set

        fun write(
            account: String,
            group: String,
            expectedRevision: Long,
            value: TextFieldValue,
        ): Long? {
            val target = account to group
            return if (!allowDraftWrite() || (revisions[target] ?: 0L) != expectedRevision) {
                null
            } else {
                drafts[target] = value
                revisions[target] = expectedRevision + 1L
                writes += 1
                onDraftWritten(value)
                expectedRevision + 1L
            }
        }
    }

    internal data class Fixture(
        val controller: ConversationDictationController,
        val platform: FakePlatform,
        val scheduler: FakeTimeoutScheduler,
        val drafts: MutableMap<Pair<String, String>, TextFieldValue>,
        private val revisions: MutableMap<Pair<String, String>, Long>,
        private val writeCount: () -> Int,
    ) {
        val writes: Int
            get() = writeCount()

        /** Simulates an authoritative concurrent draft edit and increments its optimistic revision. */
        fun edit(
            key: Pair<String, String>,
            value: TextFieldValue,
        ) {
            drafts[key] = value
            revisions[key] = (revisions[key] ?: 0L) + 1L
        }
    }

    @Suppress("MaxLineLength")
    internal open class FakePlatform(
        var nativeUnblockSupported: Boolean = false,
        var providerPackage: String? = null,
        var providerSignerSha256: String? = null,
        var verifiedOffline: Boolean = false,
        var pinnedProviderPresent: Boolean = true,
        var needsProviderChoice: Boolean = false,
        var hasPermission: Boolean = true,
        var configured: Boolean = true,
        var available: Boolean = true,
        var activityAvailable: Boolean = true,
        private val deferActivityReadiness: Boolean = false,
        var createFailure: Throwable? = null,
        var microphoneAccessOverride: ConversationDictationMicrophoneAccess? = null,
        private val completePreparationOnStop: Boolean = false,
        private val deferCaptureCompletion: Boolean = false,
        // Every existing case keeps the default: a platform whose provider records for itself.
        var callerAudio: ConversationDictationCallerAudioRequirement =
            ConversationDictationCallerAudioRequirement.NotNeeded,
        var probeAnswer: ConversationDictationCallerAudioRequirement =
            ConversationDictationCallerAudioRequirement.Supported,
        private val deferCallerAudioProbe: Boolean = false,
    ) : ConversationDictationPlatform {
        var nativeRequests = 0
        var nativeCleanup = 0
        var nativeChanged: (() -> Unit)? = null
        var onNativeRegistration: (() -> Unit)? = null

        override fun requestMicrophoneUnblock(onChanged: () -> Unit): (() -> Unit)? {
            if (!nativeUnblockSupported) return null
            nativeRequests += 1
            val hook = onNativeRegistration
            return if (hook != null) {
                onNativeRegistration = null
                hook()
                null
            } else {
                nativeChanged = onChanged
                val unregister: () -> Unit = { nativeCleanup += 1 }
                unregister
            }
        }

        var callerAudioRecorderEnded = false

        var onRecorderStateRead: () -> Unit = {}

        override fun callerAudioCaptureEnded(): Boolean {
            val ended = callerAudioRecorderEnded
            onRecorderStateRead()
            return ended
        }

        lateinit var listener: ConversationDictationRecognitionListener
        var session = FakeSession()
        val listeners = mutableListOf<ConversationDictationRecognitionListener>()
        val sessions = mutableListOf<FakeSession>()
        var readinessCancelled = false
            private set
        var recognitionAvailabilityChecks = 0
            private set
        var recognitionConfigurationChecks = 0
            private set
        var recognitionAvailableFailure: RuntimeException? = null
        var onRecognitionAvailableCheck: (() -> Unit)? = null
        var onMicrophoneAccessCheck: (() -> Unit)? = null
        lateinit var activityReadinessCallback: (Boolean) -> Unit
            private set
        var callerAudioProbes = 0
            private set
        var callerAudioProbeCancelled = false
            private set
        lateinit var callerAudioProbeCallback: (ConversationDictationCallerAudioRequirement) -> Unit
            private set
        var pendingCallerAudio = false
        var audioBuffer: ConversationDictationAudioChunkBuffer? = null
        var useRealAudioSettlements = false
        var useRealFollowingAudioRetry = false
        val claimedChunks = mutableListOf<ConversationDictationAudioChunk>()
        var sessionCallerAudioOwnedOverride: Boolean? = null
        var currentCallerAudioChunkId = 1L

        /** Creates caller-audio sessions whose feeder has not claimed any chunk yet. */
        var unclaimedCallerAudio = false
        var capturedSilenceMillis: Long? = null
        var forcedCallerAudioClosures = 0
        var discardedCallerAudio = 0
        var tracksCallerAudioDisposal = false
        var deferCallerAudioFinish = false
        var callerAudioFinishCallback: (() -> Unit)? = null
        var deferDiscardClosure = false
        var discardClosureCallback: (() -> Unit)? = null
        var discardCaptureActive = false
        var forceCaptureFailure: RuntimeException? = null
        var discardCaptureFailure: RuntimeException? = null
        var callerAudioStateFailure: RuntimeException? = null
        var onCallerAudioStateRead: (() -> Boolean)? = null
        var captureSessionsStarted = 0
        var onRetainedCallerAudioRetry: () -> Unit = {}

        override fun beginCaptureSession() {
            captureSessionsStarted += 1
        }

        /** How many start cues the controller asked this platform to play. */
        var listeningCues = 0

        /** How many times the controller stopped a cue it had started. */
        var listeningCueStops = 0

        /** When listening began, by the newest cue request, which the cue's start deadline counts from. */
        var listeningCueAtElapsedMillis: Long? = null

        /** Counts the cue request and hands back a stop that is counted too. */
        override fun playListeningCue(listeningAtElapsedMillis: Long): (() -> Unit)? {
            listeningCues += 1
            listeningCueAtElapsedMillis = listeningAtElapsedMillis
            return { listeningCueStops += 1 }
        }

        /** Simulates a platform that cannot even start the question, such as a recognizer refusal. */
        var callerAudioProbeFailure: RuntimeException? = null

        var deferProviderPreparation = false
        var providerPreparationCancelled = false
            private set

        override fun pinnedProviderStillAvailable(): Boolean = pinnedProviderPresent

        override fun prepareProviderSelection(): Boolean = !needsProviderChoice

        override fun prepareProviderSelectionAsync(onPrepared: (Boolean) -> Unit): ConversationDictationTimeoutHandle =
            if (deferProviderPreparation) {
                ConversationDictationTimeoutHandle { providerPreparationCancelled = true }
            } else {
                super.prepareProviderSelectionAsync(onPrepared)
            }

        override fun speechProviderPackage(): String? = providerPackage

        override fun speechProviderSignerSha256(): String? = providerSignerSha256

        override fun isVerifiedOfflineSpeechProvider(): Boolean = verifiedOffline

        override fun hasRecordAudioPermission(): Boolean = hasPermission

        override fun microphoneAccess(): ConversationDictationMicrophoneAccess {
            onMicrophoneAccessCheck?.let { callback ->
                onMicrophoneAccessCheck = null
                callback()
            }
            return microphoneAccessOverride ?: super.microphoneAccess()
        }

        override fun recognitionConfigured(): Boolean {
            recognitionConfigurationChecks += 1
            return configured
        }

        override fun recognitionAvailable(): Boolean {
            recognitionAvailabilityChecks += 1
            onRecognitionAvailableCheck?.invoke()
            recognitionAvailableFailure?.let { throw it }
            return available
        }

        override fun recognitionActivityAvailable(): Boolean = activityAvailable

        override fun checkRecognitionActivity(callback: (Boolean) -> Unit): ConversationDictationTimeoutHandle {
            activityReadinessCallback = callback
            if (!deferActivityReadiness) callback(activityAvailable)
            return ConversationDictationTimeoutHandle { readinessCancelled = true }
        }

        /** Answers the readiness question at once, or leaves it open when null. */
        var speechModel: OfflineSpeechModelReadiness? = OfflineSpeechModelReadiness.Unknown
        val speechModelQuestions = mutableListOf<(OfflineSpeechModelReadiness) -> Unit>()
        var speechModelQuestionsCancelled = 0
            private set

        /** Records the question so a test can answer it later, twice or never. */
        @Suppress("MaxLineLength")
        override fun checkSpeechModel(onAnswer: (OfflineSpeechModelReadiness) -> Unit): ConversationDictationTimeoutHandle {
            speechModelQuestions += onAnswer
            speechModel?.let(onAnswer)
            return ConversationDictationTimeoutHandle { speechModelQuestionsCancelled += 1 }
        }

        override fun callerAudioRequirement(): ConversationDictationCallerAudioRequirement = callerAudio

        /** Lets lifecycle tests retain caller PCM independently of recognizer readiness. */
        override fun callerAudioHasPending(): Boolean {
            callerAudioStateFailure?.let { throw it }
            return onCallerAudioStateRead?.invoke() ?: audioBuffer?.hasPending ?: pendingCallerAudio
        }

        var allowAudioParking = false
        var parkedAudioDiscards = 0

        override fun parkCallerAudio(): ConversationDictationParkedAudio? {
            if (!allowAudioParking || !pendingCallerAudio || deferCallerAudioFinish) return null
            val retainedBuffer = audioBuffer
            audioBuffer = null
            pendingCallerAudio = false
            return object : ConversationDictationParkedAudio {
                private var owned = true

                override fun restore(): Boolean {
                    if (!owned || pendingCallerAudio || audioBuffer != null) return false
                    owned = false
                    audioBuffer = retainedBuffer
                    pendingCallerAudio = true
                    return true
                }

                override fun discard() {
                    if (!owned) return
                    owned = false
                    parkedAudioDiscards++
                    retainedBuffer?.discard()
                }
            }
        }

        var pendingRecorderFailure: ConversationDictationCallerAudioFailure? = null

        /** Allows a test to seal the recorder before its queued failure callback is delivered. */
        override fun acknowledgeRetainedCallerAudioFailure(): ConversationDictationCallerAudioFailure? {
            onRetainedCallerAudioRetry()
            return pendingRecorderFailure.also { pendingRecorderFailure = null }
        }

        /** Supplies capture activity independently of provider callbacks. */
        override fun callerAudioSilenceMillis(): Long? = capturedSilenceMillis

        /** Simulates recorder closure separately from draining the retained caller-audio queue. */
        override fun finishCallerAudioCapture(onClosed: () -> Unit): Boolean {
            if (!pendingCallerAudio && discardClosureCallback == null) return false
            if (deferCallerAudioFinish) {
                callerAudioFinishCallback = onClosed
            } else {
                onClosed()
            }
            return true
        }

        override fun forceCallerAudioCaptureClosure(onClosed: () -> Unit): Boolean {
            forceCaptureFailure?.let { throw it }
            if (!pendingCallerAudio && discardClosureCallback == null) return false
            forcedCallerAudioClosures += 1
            onClosed()
            return true
        }

        override fun discardCallerAudio(onClosed: () -> Unit): Boolean {
            discardCaptureFailure?.let { throw it }
            if (!tracksCallerAudioDisposal || (!pendingCallerAudio && !discardCaptureActive)) return false
            discardedCallerAudio += 1
            audioBuffer?.discard()
            pendingCallerAudio = false
            if (deferDiscardClosure) discardClosureCallback = onClosed else onClosed()
            return true
        }

        @Suppress("ktlint:standard:function-signature") // One line would pass 120 columns.
        override fun probeCallerAudioSupport(
            callback: (ConversationDictationCallerAudioRequirement) -> Unit,
        ): ConversationDictationTimeoutHandle {
            callerAudioProbes += 1
            callerAudioProbeFailure?.let { throw it }
            callerAudioProbeCallback = callback
            if (!deferCallerAudioProbe) callback(probeAnswer)
            return ConversationDictationTimeoutHandle { callerAudioProbeCancelled = true }
        }

        @Suppress("ktlint:standard:function-signature") // One line would pass 120 columns.
        override fun createSession(
            listener: ConversationDictationRecognitionListener,
        ): ConversationDictationRecognitionSession {
            createFailure?.let { throw it }
            this.listener = listener
            listeners += listener
            val request =
                audioBuffer?.takeIf { useRealAudioSettlements && !unclaimedCallerAudio }?.requests?.pollRequest()
            val chunk =
                (request?.chunk ?: if (useRealAudioSettlements) null else audioBuffer?.poll())
                    ?.also { claimedChunks += it }
            session =
                FakeSession(
                    listener,
                    completePreparationOnStop,
                    deferCaptureCompletion,
                    callerAudioOwned = sessionCallerAudioOwnedOverride ?: pendingCallerAudio,
                    callerAudioChunkId =
                        if (unclaimedCallerAudio) null else chunk?.chunkId ?: currentCallerAudioChunkId,
                    onCallerAudioAcknowledged = {
                        currentCallerAudioChunkId += 1L
                        chunk?.let { audioBuffer?.acknowledge(it.chunkId) }
                    },
                    audioRequest = request,
                    settleAudio = { text -> request?.let { audioBuffer?.requests?.acknowledge(it, text) } },
                    retryAudioWithContext = { request?.let { audioBuffer?.requests?.retryWithContext(it) } == true },
                )
            session.isCallerAudioRecording = { !callerAudioRecorderEnded }
            session.onAudioRetry = { chunk?.let { audioBuffer?.retry(it.chunkId) } }
            session.onRetryWithFollowingAudio = followingAudioRetry(session, chunk)
            wireDeferredPiece(session, chunk)
            session.onRetryInPieces = { chunk?.let { audioBuffer?.retryInPieces(it.chunkId) } }
            sessions += session
            return session
        }

        private fun wireDeferredPiece(
            session: FakeSession,
            chunk: ConversationDictationAudioChunk?,
        ) {
            session.onHasSealedAudio = { audioBuffer?.hasSealedAudio == true }
            session.onDeferPiece = { chunk?.let { audioBuffer?.deferPiece(it.chunkId) } == true }
            session.onSettleDeferredPiece = { id, covered -> audioBuffer?.settleDeferredPiece(id, covered) == true }
        }

        /** Sends a following-audio retry through the real buffer when the test needs its changed sample range. */
        private fun followingAudioRetry(
            session: FakeSession,
            chunk: ConversationDictationAudioChunk?,
        ): () -> Boolean =
            if (useRealFollowingAudioRetry) {
                { chunk?.let { audioBuffer?.retryWithFollowingAudio(it.chunkId) } == true }
            } else {
                session::retryCallerAudio
            }
    }

    internal class FakeSession(
        private val listener: ConversationDictationRecognitionListener? = null,
        private val completePreparationOnStop: Boolean = false,
        private val deferCaptureCompletion: Boolean = false,
        private val callerAudioOwned: Boolean = false,
        private val callerAudioChunkId: Long? = null,
        private val onCallerAudioAcknowledged: () -> Unit = {},
        var audioRequest: ConversationDictationAudioRequest? = null,
        private val settleAudio: (String) -> ConversationDictationAudioSettlement? = { null },
        private val retryAudioWithContext: () -> Boolean = { false },
    ) : ConversationDictationRecognitionSession {
        /** Most tests use ProviderUnavailable for a missing service. A temporary server error can be retried. */
        var providerNeedsSetup = true

        override fun needsSetup(): Boolean = providerNeedsSetup

        var started = false
        var startCalls = 0
        var stopped = false
        var cancelled = false
        var destroyed = false
        var cancelCalls = 0
        var destroyCalls = 0
        var callerAudioAcknowledgmentAvailable = true
        var acknowledgedCallerAudio = 0
        var retriedCallerAudio = 0
        var retriedCallerAudioWithFollowingAudio = 0
        var callerAudioHasSpeech = true
        var callerAudioFeedComplete = true
        var callerAudioPipeDrained = true
        var callerAudioFinalChunk = false
        var callerAudioRetryAvailable = callerAudioOwned
        var isCallerAudioRecording: () -> Boolean = { true }
        var onAudioRetry: () -> Unit = {}
        var onHasSealedAudio: () -> Boolean = { false }
        var onDeferPiece: () -> Boolean = { false }
        var onSettleDeferredPiece: (Long, Boolean) -> Boolean = { _, _ -> false }
        var onRetryInPieces: () -> ConversationDictationPauseEvidence? = { null }
        var onRetryWithFollowingAudio: () -> Boolean = ::retryCallerAudio
        private val captureFinished = mutableListOf<() -> Unit>()
        private var captureClosed = false
        private var deferredProviderError: ConversationDictationFailure? = null

        /** Marks this fake recognition generation started. */
        override fun start() {
            startCalls += 1
            started = true
        }

        /** Requests a final result while retaining the capture-closure callback. */
        override fun stop(onAudioCaptureFinished: () -> Unit) {
            stopped = true
            registerCaptureFinished(onAudioCaptureFinished)
            if (completePreparationOnStop) listener?.onResult(null)
        }

        /** Requests a final result without observing capture closure. */
        override fun stop() = stop {}

        /** Closes the fake capture and delivers callbacks in platform order. */
        fun completeCapture() {
            captureClosed = true
            captureFinished.toList().also { captureFinished.clear() }.forEach { it() }
            deferredProviderError?.let { error ->
                deferredProviderError = null
                listener?.onError(error)
            }
        }

        /** Emits a provider error now or after the configured deferred capture close. */
        fun providerError(error: ConversationDictationFailure) {
            if (deferCaptureCompletion && !captureClosed) {
                deferredProviderError = error
            } else {
                listener?.onError(error)
            }
        }

        /** Registers a close acknowledgement against the fake capture lifecycle. */
        private fun registerCaptureFinished(callback: () -> Unit) {
            if (captureClosed) {
                callback()
            } else {
                captureFinished += callback
                if (!deferCaptureCompletion) completeCapture()
            }
        }

        /** Records provider cancellation without changing fake capture state. */
        override fun cancel() {
            cancelled = true
            cancelCalls += 1
        }

        /** Cancels provider work and registers capture closure acknowledgement. */
        override fun cancel(onAudioCaptureFinished: () -> Unit) {
            cancel()
            registerCaptureFinished(onAudioCaptureFinished)
        }

        /** Records recognizer destruction without changing fake capture state. */
        override fun destroy() {
            onAudioRetry()
            destroyed = true
            destroyCalls += 1
        }

        /** Destroys the recognizer and registers capture closure acknowledgement. */
        override fun destroy(onAudioCaptureFinished: () -> Unit) {
            destroy()
            registerCaptureFinished(onAudioCaptureFinished)
        }

        /** Tracks final-result acknowledgments so tests can verify serial chunk ownership. */
        override fun acknowledgeCallerAudio(): Boolean {
            if (!callerAudioOwned || !callerAudioAcknowledgmentAvailable) return false
            acknowledgedCallerAudio += 1
            onCallerAudioAcknowledged()
            return true
        }

        /** Lets a test seal the recording after the blank handler has read its earlier state. */
        override fun acknowledgeCallerAudioWhileRecording() = isCallerAudioRecording() && acknowledgeCallerAudio()

        override fun callerAudioChunkId(): Long? = callerAudioChunkId.takeIf { callerAudioOwned }

        override fun callerAudioRequest(): ConversationDictationAudioRequest? = audioRequest

        override fun acknowledgeCallerAudio(transcript: String): ConversationDictationAudioSettlement? =
            if (callerAudioFeedComplete) settleAudio(transcript) else null

        /** Reports deterministic capture-side speech metadata for the owned caller-audio chunk. */
        override fun callerAudioContainsSpeech(): Boolean? = callerAudioHasSpeech.takeIf { callerAudioOwned }

        override fun callerAudioFullyFed(): Boolean = callerAudioOwned && callerAudioFeedComplete

        override fun callerAudioConsumedAll(): Boolean = callerAudioFullyFed() && callerAudioPipeDrained

        override fun callerAudioIsFinalChunk(): Boolean = callerAudioOwned && callerAudioFinalChunk

        /** Tracks exact-chunk retry so blank and failed finals cannot consume retained PCM. */
        override fun retryCallerAudio(): Boolean {
            if (!callerAudioOwned || !callerAudioRetryAvailable) return false
            retriedCallerAudio += 1
            onAudioRetry()
            return true
        }

        /** Tracks coalescing separately from an exact-chunk retry. */
        override fun retryCallerAudioWithFollowingAudio(): Boolean {
            retriedCallerAudioWithFollowingAudio += 1
            return onRetryWithFollowingAudio()
        }

        override fun retryCallerAudioWithContext(): Boolean = retryAudioWithContext()

        override fun hasSealedCallerAudio(): Boolean = onHasSealedAudio()

        override fun deferCallerAudioPiece(): Boolean = onDeferPiece()

        override fun settleDeferredCallerAudioPiece(
            chunkId: Long,
            covered: Boolean,
        ): Boolean = onSettleDeferredPiece(chunkId, covered)

        /** Splits the audio in the real buffer, or refuses as a session without one does. */
        override fun retryCallerAudioInPieces(): ConversationDictationPauseEvidence? = onRetryInPieces()

        /** Mirrors whether this fake generation successfully owns White Noise-captured audio. */
        override fun usesCallerAudioCapture(): Boolean = callerAudioOwned
    }

    internal class FakeTimeoutScheduler {
        private val tasks = mutableListOf<Task>()
        private var currentTimeMillis = 100L

        fun now(): Long = currentTimeMillis

        /** Deep sleep advances elapsed time while Handler callbacks remain undispatched. */
        fun sleepWithoutDispatch(delayMillis: Long) {
            currentTimeMillis += delayMillis
        }

        /** Captures a queued callback so tests can invoke it even after cancellation. */
        fun latestCallback(): () -> Unit = tasks.last { !it.cancelled && !it.ran }.callback

        fun schedule(
            delayMillis: Long,
            callback: () -> Unit,
        ): ConversationDictationTimeoutHandle {
            val task = Task(delayMillis, currentTimeMillis + delayMillis, callback)
            tasks += task
            return ConversationDictationTimeoutHandle { task.cancelled = true }
        }

        fun runLatest() {
            val task = tasks.last { !it.cancelled && !it.ran }
            currentTimeMillis = maxOf(currentTimeMillis, task.dueAtMillis)
            task.ran = true
            task.callback()
        }

        /** Runs the newest live timeout matching [delayMillis]. */
        fun runDelay(delayMillis: Long) {
            val task = tasks.last { !it.cancelled && !it.ran && it.delayMillis == delayMillis }
            currentTimeMillis = maxOf(currentTimeMillis, task.dueAtMillis)
            task.ran = true
            task.callback()
        }

        /** Advances shared monotonic time and drains newly due callbacks in deadline order. */
        fun runThrough(delayMillis: Long) = advanceBy(delayMillis)

        fun advanceBy(delayMillis: Long) {
            val targetTime = currentTimeMillis + delayMillis
            repeat(1_000) {
                val next =
                    tasks
                        .withIndex()
                        .filter { !it.value.cancelled && !it.value.ran && it.value.dueAtMillis <= targetTime }
                        .minWithOrNull(compareBy<IndexedValue<Task>> { it.value.dueAtMillis }.thenBy { it.index })
                        ?.value
                        ?: run {
                            currentTimeMillis = targetTime
                            return
                        }
                currentTimeMillis = next.dueAtMillis
                next.ran = true
                next.callback()
            }
            error("virtual timeout scheduler exceeded its iteration bound")
        }

        /** Counts live callbacks so late provider events cannot silently schedule another completion. */
        fun liveTaskCount(): Int = tasks.count { !it.cancelled && !it.ran }

        /** Includes cancelled timers so suppression must prevent scheduling, not just cancel later. */
        fun scheduledTaskCount(delayMillis: Long): Int = tasks.count { it.delayMillis == delayMillis }

        /** Counts active timers for a specific production delay. */
        fun liveTaskCount(delayMillis: Long): Int =
            tasks.count {
                it.delayMillis == delayMillis && !it.cancelled && !it.ran
            }

        private data class Task(
            val delayMillis: Long,
            val dueAtMillis: Long,
            val callback: () -> Unit,
            var cancelled: Boolean = false,
            var ran: Boolean = false,
        )
    }

    internal companion object {
        const val ACCOUNT = "account"
        const val GROUP = "group"

        /** A PCM byte that makes samples with a peak of 0.25, well above the level the app counts as speech. */
        const val AUDIBLE_PCM: Byte = 32
        val REPLY_MESSAGE_ID = "ab".repeat(32)
        const val OTHER_ACCOUNT = "other-account"
        const val OTHER_GROUP = "other-group"

        fun key(): Pair<String, String> = ACCOUNT to GROUP
    }
}
