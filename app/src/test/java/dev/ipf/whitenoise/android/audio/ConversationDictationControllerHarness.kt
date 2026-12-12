package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.CoroutineScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    /** Builds a deterministic controller harness with injectable ownership, validation, and delivery seams. */
    internal fun fixture(
        draft: TextFieldValue = TextFieldValue(""),
        onDraftWritten: (TextFieldValue) -> Unit = {},
        targetAvailable: () -> Boolean = { true },
        targetReplyAvailable: (String?) -> Boolean? = { true },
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
        onSendBlocked: () -> Unit = {},
        onDraftRead: () -> Unit = {},
        allowDraftWrite: () -> Boolean = { true },
        appLocked: () -> Boolean = { false },
        appUnlockEvaluationPending: () -> Boolean = { false },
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
                    ConversationDictationDraftSnapshot(
                        value = drafts.getValue(account to group),
                        revision = revisions[account to group] ?: 0L,
                    )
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
                targetAvailable = { _, _ -> targetAvailable() },
                targetReplyAvailable = { _, _, replyToMessageIdHex -> targetReplyAvailable(replyToMessageIdHex) },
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

        val text: String
            get() = drafts.getValue(key()).text

        val failed: ConversationDictationState.Failed
            get() = controller.state as ConversationDictationState.Failed

        fun start(
            account: String = ACCOUNT,
            group: String = GROUP,
            draft: TextFieldValue = drafts.getValue(account to group),
        ) = controller.requestStart(account, group, draft)

        fun startPending(
            account: String = ACCOUNT,
            group: String = GROUP,
        ) {
            platform.pendingCallerAudio = true
            start(account, group)
        }

        fun onResult(value: String?) = platform.listener.onResult(value)

        fun onError(failure: ConversationDictationFailure) = platform.listener.onError(failure)

        fun retryNoSpeech(
            times: Int = 2,
            delayMillis: Long = 50L,
        ) {
            repeat(times) {
                onError(ConversationDictationFailure.NoSpeech)
                scheduler.runDelay(delayMillis)
            }
        }

        val isIdle: Boolean get() = controller.state is ConversationDictationState.Idle
        val isStarting: Boolean get() = controller.state is ConversationDictationState.Starting
        val isListening: Boolean get() = controller.state is ConversationDictationState.Listening
        val isProcessing: Boolean get() = controller.state is ConversationDictationState.Processing
        val isFailed: Boolean get() = controller.state is ConversationDictationState.Failed

        fun startSegment(
            text: String,
            delayMillis: Long = 500L,
        ) {
            start()
            onResult(text)
            scheduler.advanceBy(delayMillis)
        }

        fun startPendingSegment(
            text: String,
            delayMillis: Long = 500L,
        ) {
            startPending()
            onResult(text)
            scheduler.runDelay(delayMillis)
        }

        fun finishPending(text: String) {
            platform.pendingCallerAudio = false
            onResult(text)
        }

        fun editDraft(
            text: String,
            atEnd: Boolean = false,
        ) = edit(key(), TextFieldValue(text, if (atEnd) TextRange(text.length) else TextRange.Zero))

        fun startReply(replyId: String = REPLY_MESSAGE_ID): Boolean =
            controller.requestStart(ACCOUNT, GROUP, drafts.getValue(key()), replyToMessageIdHex = replyId)

        fun startProviderActivity(launch: Boolean = true): Boolean =
            controller.requestProviderActivityStart(ACCOUNT, GROUP, drafts.getValue(key())).also {
                if (launch) controller.beginProviderActivityLaunch(controller.providerActivityRequestId)
            }

        fun sendAndResult(text: String) {
            start()
            controller.send()
            onResult(text)
        }

        fun pasteAndResult(text: String) {
            start()
            controller.paste()
            onResult(text)
        }

        fun stopAndResult(text: String) {
            start()
            controller.stop()
            onResult(text)
        }

        fun destroyService() = controller.onDurableServiceDestroyed(requireNotNull(controller.notificationSessionToken))

        fun assertIdle(
            expectedText: String? = null,
            expectedWrites: Int? = null,
        ) {
            assertTrue(isIdle)
            if (expectedText != null) assertEquals(expectedText, text)
            if (expectedWrites != null) assertEquals(expectedWrites, writes)
        }

        fun assertFailed(
            reason: ConversationDictationFailure? = null,
            cause: ConversationDictationFailure? = null,
            retained: String? = null,
            expectedText: String? = null,
        ): ConversationDictationState.Failed =
            failed.also { state ->
                if (reason != null) assertEquals(reason, state.reason)
                if (cause != null) assertEquals(cause, state.cause)
                if (retained != null) assertEquals(retained, state.retainedTranscript)
                if (expectedText != null) assertEquals(expectedText, text)
            }

        fun attachRealBuffer(
            vararg chunks: ByteArray,
            chunkBytes: Int = 8,
            requestBytes: Int = 16,
            maxBufferedBytes: Int = 24,
            finish: Boolean = true,
            realSettlements: Boolean = true,
        ): ConversationDictationAudioChunkBuffer =
            ConversationDictationAudioChunkBuffer(1L, chunkBytes, requestBytes, maxBufferedBytes).also { buffer ->
                chunks.forEach { assertTrue(buffer.append(it, it.size, hasSpeech = true)) }
                if (finish) buffer.finish()
                platform.audioBuffer = buffer
                platform.pendingCallerAudio = true
                platform.useRealAudioSettlements = realSettlements
            }
    }

    internal fun draftOf(
        text: String,
        atEnd: Boolean = false,
    ): TextFieldValue = TextFieldValue(text, if (atEnd) TextRange(text.length) else TextRange.Zero)

    internal fun recordPayloads(
        out: MutableList<String>,
        claimDispatch: Boolean = false,
    ): suspend (ConversationDictationSendRequest) -> Boolean =
        { request ->
            if (claimDispatch) {
                request.beginDispatch().also { if (it) out += request.payload }
            } else {
                out += request.payload
                true
            }
        }

    internal fun countSend(
        accept: Boolean = true,
        onSend: () -> Unit,
    ): suspend (ConversationDictationSendRequest) -> Boolean =
        {
            onSend()
            accept
        }

    internal fun mutedPlatform(nativeUnblockSupported: Boolean = false): FakePlatform =
        FakePlatform(
            nativeUnblockSupported = nativeUnblockSupported,
            microphoneAccessOverride = ConversationDictationMicrophoneAccess.MicrophoneMuted,
        )

    internal fun callerAudioPlatform(
        silenceMillis: Long? = null,
        allowParking: Boolean = false,
    ): FakePlatform =
        FakePlatform().apply {
            pendingCallerAudio = true
            capturedSilenceMillis = silenceMillis
            allowAudioParking = allowParking
        }

    internal fun sendFixture(
        scope: CoroutineScope,
        draft: TextFieldValue = draftOf("Draft", atEnd = true),
        platform: FakePlatform = FakePlatform(),
        targetValidator: (suspend (String, String) -> ConversationDictationTargetValidation)? = null,
        send: suspend (ConversationDictationSendRequest) -> Boolean,
    ): Fixture =
        fixture(
            draft = draft,
            platform = platform,
            targetValidator = targetValidator,
            targetValidationScope = scope,
            sendTranscriptIfOriginUnchanged = send,
        )

    internal fun dispatchUnknownSend(onSend: () -> Unit = {}): suspend (ConversationDictationSendRequest) -> Boolean =
        { request ->
            onSend()
            assertTrue(request.beginDispatch())
            false
        }

    internal fun preTransportRejectSend(onSend: () -> Unit = {}): ConversationDictationSend =
        { request ->
            onSend()
            assertTrue(request.beginDispatch())
            request.onDispatchRejectedBeforeTransport()
            false
        }

    internal fun deferredDiscardPlatform(): FakePlatform =
        FakePlatform(deferCaptureCompletion = true).apply {
            tracksCallerAudioDisposal = true
            discardCaptureActive = true
            deferDiscardClosure = true
        }

    internal fun probePlatform(
        probeAnswer: ConversationDictationCallerAudioRequirement =
            ConversationDictationCallerAudioRequirement.Unsupported,
        deferActivityReadiness: Boolean = false,
        deferCallerAudioProbe: Boolean = false,
    ): FakePlatform =
        FakePlatform(
            deferActivityReadiness = deferActivityReadiness,
            callerAudio = ConversationDictationCallerAudioRequirement.Unknown,
            probeAnswer = probeAnswer,
            deferCallerAudioProbe = deferCallerAudioProbe,
        )

    internal fun disclosureController(
        platform: FakePlatform,
        draft: TextFieldValue = TextFieldValue(""),
        accepted: MutableSet<DictationDisclosureIdentity>? = null,
        onMarked: () -> Unit = {},
        writeError: String? = null,
        elapsedRealtime: () -> Long = { 100L },
    ): ConversationDictationController {
        var flag = false
        return ConversationDictationController(
            platform = platform,
            readDraft = { _, _ -> ConversationDictationDraftSnapshot(draft, 0) },
            writeDraft = { _, _, _, _ -> if (writeError != null) error(writeError) else 0L },
            providerDisclosureAccepted = { identity ->
                if (accepted != null) identity != null && identity in accepted else flag
            },
            markProviderDisclosureAccepted = { identity ->
                if (accepted != null) {
                    if (identity != null) accepted += identity
                } else {
                    flag = true
                }
                onMarked()
            },
            elapsedRealtime = elapsedRealtime,
        )
    }

    internal fun assertBlockedStartState(
        fixture: Fixture,
        reason: ConversationDictationFailure,
    ) {
        assertEquals(reason, fixture.failed.reason)
        assertEquals(0L, fixture.controller.providerActivityRequestId)
        assertEquals(0L, fixture.controller.permissionRequestId)
        assertFalse(fixture.platform.session.started)
        assertFalse(fixture.controller.ownsMicrophone)
        assertFalse(fixture.controller.hasDurableSession)
    }

    @Suppress("MaxLineLength")
    internal class FakePlatform(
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

        /** Simulates a platform that cannot even start the question, such as a recognizer refusal. */
        var callerAudioProbeFailure: RuntimeException? = null

        override fun pinnedProviderStillAvailable(): Boolean = pinnedProviderPresent

        override fun prepareProviderSelection(): Boolean = !needsProviderChoice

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

        override fun acknowledgeRetainedCallerAudioFailure() = onRetainedCallerAudioRetry()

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
            val request = if (useRealAudioSettlements) audioBuffer?.requests?.pollRequest() else null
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
            session.onAudioRetry = { chunk?.let { audioBuffer?.retry(it.chunkId) } }
            sessions += session
            return session
        }
    }

    internal class FakeSession(
        private val listener: ConversationDictationRecognitionListener? = null,
        private val completePreparationOnStop: Boolean = false,
        private val deferCaptureCompletion: Boolean = false,
        private val callerAudioOwned: Boolean = false,
        private val callerAudioChunkId: Long? = null,
        private val onCallerAudioAcknowledged: () -> Unit = {},
        private val audioRequest: ConversationDictationAudioRequest? = null,
        private val settleAudio: (String) -> ConversationDictationAudioSettlement? = { null },
        private val retryAudioWithContext: () -> Boolean = { false },
    ) : ConversationDictationRecognitionSession {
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
        var callerAudioFinalChunk = false
        var callerAudioRetryAvailable = callerAudioOwned
        var onAudioRetry: () -> Unit = {}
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

        override fun callerAudioChunkId(): Long? = callerAudioChunkId.takeIf { callerAudioOwned }

        override fun callerAudioRequest(): ConversationDictationAudioRequest? = audioRequest

        override fun acknowledgeCallerAudio(transcript: String): ConversationDictationAudioSettlement? =
            if (callerAudioFeedComplete) settleAudio(transcript) else null

        /** Reports deterministic capture-side speech metadata for the owned caller-audio chunk. */
        override fun callerAudioContainsSpeech(): Boolean? = callerAudioHasSpeech.takeIf { callerAudioOwned }

        override fun callerAudioFullyFed(): Boolean = callerAudioOwned && callerAudioFeedComplete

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
            return retryCallerAudio()
        }

        override fun retryCallerAudioWithContext(): Boolean = retryAudioWithContext()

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
        val REPLY_MESSAGE_ID = "ab".repeat(32)
        const val OTHER_ACCOUNT = "other-account"
        const val OTHER_GROUP = "other-group"

        fun key(): Pair<String, String> = ACCOUNT to GROUP

        val AVAILABLE_TARGET: suspend (String, String) -> ConversationDictationTargetValidation =
            { _, _ -> ConversationDictationTargetValidation.Available }
    }
}
