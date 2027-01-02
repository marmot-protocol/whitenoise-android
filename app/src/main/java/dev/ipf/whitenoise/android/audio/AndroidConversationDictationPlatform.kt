@file:Suppress("TooManyFunctions")

package dev.ipf.whitenoise.android.audio

import android.Manifest
import android.app.AppOpsManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.Settings
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import androidx.core.content.pm.PackageInfoCompat
import dev.ipf.whitenoise.android.state.ConversationDictationPreferences
import dev.ipf.whitenoise.android.state.reconcileSavedDictationProvider
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

internal const val CONVERSATION_DICTATION_PREFERENCES_NAME = "whitenoise"

private const val READINESS_UI_FRAME_MILLIS = 16L

/** Attachment may precede generation registration, so caller-audio failures always queue to main. */
internal fun mainThreadDictationCallerAudioFailure(
    listener: ConversationDictationRecognitionListener,
    acknowledge: (ConversationDictationCallerAudioFailure) -> Boolean,
): (ConversationDictationCallerAudioFailure) -> Unit =
    { failure ->
        Handler(Looper.getMainLooper()).post {
            listener.onCallerAudioFailure(failure) { acknowledge(failure) }
        }
    }

internal val ConversationDictationCallerAudioFailure.recognitionFailure: ConversationDictationFailure
    get() =
        when (this) {
            ConversationDictationCallerAudioFailure.BufferFull -> ConversationDictationFailure.AudioBufferFull
            ConversationDictationCallerAudioFailure.CaptureFailed -> ConversationDictationFailure.Unknown
            ConversationDictationCallerAudioFailure.PipeFailed,
            ConversationDictationCallerAudioFailure.PipeStalled,
            -> ConversationDictationFailure.ProviderDisconnected
            ConversationDictationCallerAudioFailure.Silenced -> ConversationDictationFailure.MicrophoneInUse
        }

@Suppress("MaxLineLength")
internal class AndroidConversationDictationPlatform(
    private val context: Context,
    /** Names and titles already in memory for the chat being dictated into, most useful first. */
    private val preferredWords: (ConversationDictationTarget) -> Sequence<String> = { emptySequence() },
) : ConversationDictationPlatform {
    private val modelReadiness = OfflineSpeechReadinessOwner(context)
    private var sessionRecognitionService: ComponentName? = null
    private var nextCallerAudioSessionId = 0L
    private val callerAudio =
        ConversationDictationCaptureOwner {
            ConversationDictationCallerAudio.open(
                sessionId = ++nextCallerAudioSessionId,
                continuousStreaming = sessionUsesContinuousCallerAudio(),
            )
        }
    private var sessionProvider: ConversationDictationProviderChoice? = null
    private var providerPrepared = false
    private var sessionProviderCanRecord = false
    private var sessionProviderSupportsContinuous = false
    private val dictationPreferences by lazy { ConversationDictationPreferences(context) }
    private val startCue by lazy { AndroidMicrophoneStartCue.shared(context) }

    /** The microphone privacy check counts against the cue deadline from [listeningAtElapsedMillis]. */
    override fun playListeningCue(listeningAtElapsedMillis: Long): (() -> Unit)? = startListeningCue(listeningAtElapsedMillis, ::microphoneAccess, startCue)

    /** Starts a new gesture, so a recognizer that an earlier one checked but never used is released. */
    override fun beginCaptureSession() {
        modelReadiness.release()
        callerAudio.beginSession()
    }

    override fun followUpCaptureSupported(): Boolean = callerAudio.usedThisSession

    override fun followUpCaptures(): ConversationDictationFollowUpCaptures = callerAudio

    /**
     * Remembers what each provider build answered about caller-supplied audio.
     *
     * This is Android platform-capability state, not White Noise protocol data: it describes an
     * installed package's behavior, so it belongs to the device and must survive the process that
     * learned it, or every launch would probe again.
     */
    private val callerAudioVerdicts =
        ConversationDictationCallerAudioVerdicts(
            read = { key -> callerAudioPreferences().getString(key, null) },
            write = { key, value -> callerAudioPreferences().edit().putString(key, value).apply() },
        )

    /** Reports the runtime microphone grant required before creating an app-owned recognizer. */
    override fun hasRecordAudioPermission(): Boolean =
        (
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        ).also { conversationDictationDiagnostic("event=app_record_audio_permission granted=$it") }

    /** Detects system microphone blocking before opening a silent recorder. */
    override fun microphoneAccess(): ConversationDictationMicrophoneAccess =
        when {
            !hasRecordAudioPermission() -> ConversationDictationMicrophoneAccess.RuntimePermissionRequired
            context.getSystemService(AudioManager::class.java).isMicrophoneMute ->
                ConversationDictationMicrophoneAccess.MicrophoneMuted
            else -> microphoneAppOpAccess()
        }

    // Any platform RuntimeException must release the registered receiver before propagating.
    @Suppress("TooGenericExceptionCaught", "DEPRECATION")
    override fun requestMicrophoneUnblock(onChanged: () -> Unit): (() -> Unit)? {
        if (
            Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            microphoneAccess() != ConversationDictationMicrophoneAccess.MicrophoneMuted
        ) {
            return null
        }
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(
                    context: Context,
                    intent: Intent,
                ) {
                    if (intent.action == AudioManager.ACTION_MICROPHONE_MUTE_CHANGED) onChanged()
                }
            }
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(AudioManager.ACTION_MICROPHONE_MUTE_CHANGED),
            ContextCompat.RECEIVER_EXPORTED,
        )
        try {
            // Android 12+ MODE_IGNORED is exposed as MicrophoneMuted even when AudioManager hides privacy mute.
            // Note this explicit user-owned attempt without opening capture; AOSP shows its reminder
            // only when sensor privacy is enabled. MODE_ERRORED app-policy denial is rejected above.
            // An allowed app-op with AudioManager-only mute must not record a privacy access.
            val appOps = context.getSystemService(AppOpsManager::class.java)
            if (
                appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_RECORD_AUDIO, Process.myUid(), context.packageName) ==
                AppOpsManager.MODE_IGNORED
            ) {
                appOps.noteOpNoThrow(
                    AppOpsManager.OPSTR_RECORD_AUDIO,
                    Process.myUid(),
                    context.packageName,
                    context.attributionTag,
                    null,
                )
            }
        } catch (failure: RuntimeException) {
            context.unregisterReceiver(receiver)
            throw failure
        }
        return { context.unregisterReceiver(receiver) }
    }

    @Suppress("DEPRECATION")
    private fun microphoneAppOpAccess(): ConversationDictationMicrophoneAccess {
        val mode =
            context.getSystemService(AppOpsManager::class.java).unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_RECORD_AUDIO,
                Process.myUid(),
                context.packageName,
            )
        val access =
            when {
                // Android 12+ privacy overlays can hide their mute from AudioManager. Keep the
                // system-microphone recovery after refusal instead of sending users to app settings.
                mode == AppOpsManager.MODE_IGNORED && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
                    ConversationDictationMicrophoneAccess.MicrophoneMuted
                mode == AppOpsManager.MODE_IGNORED || mode == AppOpsManager.MODE_ERRORED ->
                    ConversationDictationMicrophoneAccess.AppOpDenied
                else -> ConversationDictationMicrophoneAccess.Granted
            }
        conversationDictationDiagnostic("event=app_record_audio_access mode=$mode access=${access.name}")
        return access
    }

    /** Immutable discovery snapshot computed off Main before Main reconciles saved preferences. */
    private data class PreparedDictationProvider(
        val choices: List<ConversationDictationProviderChoice>,
        val androidSelected: ComponentName?,
        val canRecordByService: Map<ComponentName, Boolean>,
        val continuousByService: Map<ComponentName, Boolean>,
    )

    /** Discovers installed speech providers and PackageManager capabilities without touching preferences. */
    private fun computePreparedProvider(): PreparedDictationProvider {
        val choices = discoverConversationDictationProviders(context).flatMap { it.choices }
        val androidSelected = selectedRecognitionService()
        val services = choices.mapNotNull { it.service }.distinct()
        val canRecordByService = services.associateWith { providerCanRecord(it, androidSelected) }
        val continuousByService =
            choices
                .asSequence()
                .filter { it.verifiedOffline }
                .mapNotNull { it.service }
                .distinct()
                .associateWith { context.packageManager.supportsContinuousCallerAudio(it) }
        return PreparedDictationProvider(choices, androidSelected, canRecordByService, continuousByService)
    }

    /** Reconciles saved preferences on Main and pins the resolved provider snapshot for this session. */
    private fun applyPreparedProvider(prepared: PreparedDictationProvider): Boolean {
        val choices = prepared.choices
        val storedSelection = dictationPreferences.current().providerSelection
        // An update changes only the version, so the same component keeps the person's choice.
        val saved = reconcileSavedDictationProvider(dictationPreferences, choices)
        val stale = storedSelection != null && saved == null
        val androidSelected = prepared.androidSelected
        val resolved =
            if (stale) {
                // A removed explicit choice never falls back to an arbitrary provider; only the default
                // offline engine or Android's own selection can replace it.
                resolveConversationDictationProvider(
                    androidSelected,
                    null,
                    choices.filter { it.isDefaultOfflineProvider || (androidSelected != null && it.service == androidSelected) },
                )
            } else {
                resolveConversationDictationProvider(androidSelected, saved, choices)
            }
        val service = resolved?.service
        sessionProvider = resolved
        sessionRecognitionService = service
        sessionProviderCanRecord = service?.let { prepared.canRecordByService[it] } ?: false
        sessionProviderSupportsContinuous =
            resolved?.verifiedOffline == true &&
            service?.let { prepared.continuousByService[it] } == true
        providerPrepared = true
        return sessionProvider != null
    }

    /** Resolves installed dictation providers synchronously and pins the selected provider for this session. */
    override fun prepareProviderSelection(): Boolean = applyPreparedProvider(computePreparedProvider())

    /**
     * Runs PackageManager provider discovery off Main on a dedicated single-thread executor and
     * applies the pinned result back on the main thread unless the returned handle was cancelled.
     */
    override fun prepareProviderSelectionAsync(onPrepared: (Boolean) -> Unit): ConversationDictationTimeoutHandle {
        val handler = Handler(Looper.getMainLooper())
        val cancelled = AtomicBoolean(false)
        discoveryExecutor.execute {
            if (cancelled.get()) return@execute
            val prepared = runCatching(::computePreparedProvider).getOrNull()
            handler.post {
                if (!cancelled.get()) {
                    val ready = prepared?.let(::applyPreparedProvider) ?: false
                    onPrepared(ready)
                }
            }
        }
        return ConversationDictationTimeoutHandle { cancelled.set(true) }
    }

    /** Legacy preflight callers also explicitly begin a fresh provider resolution. */
    override fun recognitionConfigured(): Boolean {
        prepareProviderSelection()
        return sessionRecognitionService != null
    }

    override fun pinnedRecognitionConfigured(): Boolean = recognitionAvailable()

    override fun recognitionAvailable(): Boolean {
        if (!providerPrepared) prepareProviderSelection()
        return sessionRecognitionService != null && pinnedProviderAvailable()
    }

    override fun pinnedProviderStillAvailable(): Boolean = pinnedProviderAvailable()

    /** Verifies only [sessionProvider]'s installation, signer, and component state without rescanning all packages. */
    private fun pinnedProviderAvailable(): Boolean {
        val pinned = sessionProvider ?: return false
        return providerInstallationIsCurrent(pinned) &&
            context.packageManager.isPinnedDictationChoiceRunnable(context, pinned)
    }

    /** Resolves the speech provider once per session and returns it, or null when none is usable. */
    private fun preparedProvider(): ConversationDictationProviderChoice? {
        if (!providerPrepared) prepareProviderSelection()
        return sessionProvider
    }

    override fun speechProviderPackage(): String? = preparedProvider()?.packageName

    /** Returns the pinned SHA-256 signing digest of the resolved speech provider, if readable. */
    override fun speechProviderSignerSha256(): String? = preparedProvider()?.signerSha256

    override fun isVerifiedOfflineSpeechProvider(): Boolean = sessionProvider?.verifiedOffline == true

    override fun providerActivityIntent(): Intent {
        if (!pinnedProviderAvailable()) throw ConversationDictationProviderUnavailableException()
        return conversationDictationRecognitionActivityIntent(
            sessionProvider?.activity ?: throw ConversationDictationProviderUnavailableException(),
        )
    }

    override fun recognitionActivityAvailable(): Boolean = sessionProvider?.activity != null && pinnedProviderAvailable()

    /** Resolves provider UI off the main thread and posts at most one cancellable callback. */
    override fun checkRecognitionActivity(callback: (Boolean) -> Unit): ConversationDictationTimeoutHandle {
        val handler = Handler(Looper.getMainLooper())
        val cancelled = AtomicBoolean(false)
        val worker =
            thread(name = "dictation-readiness", isDaemon = true) {
                val available = runCatching(::recognitionActivityAvailable).getOrDefault(false)
                handler.postDelayed(
                    { if (!cancelled.get()) callback(available) },
                    READINESS_UI_FRAME_MILLIS,
                )
            }
        return ConversationDictationTimeoutHandle {
            cancelled.set(true)
            worker.interrupt()
        }
    }

    /** Asks only the freshly verified offline provider, on Android versions that define the question. */
    override fun checkSpeechModel(onAnswer: (OfflineSpeechModelReadiness) -> Unit): ConversationDictationTimeoutHandle {
        val offlineService =
            sessionRecognitionService?.takeIf {
                sessionProvider?.let { it.verifiedOffline && providerInstallationIsCurrent(it) } == true
            }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && offlineService != null) {
            modelReadiness.ask(offlineService, onAnswer)
        } else {
            super.checkSpeechModel(onAnswer)
        }
    }

    /** Creates a session without a chat to read names from, so it carries no preferred words. */
    override fun createSession(listener: ConversationDictationRecognitionListener): ConversationDictationRecognitionSession =
        createSession({ emptySequence() }, listener)

    /** Reads [target]'s cached names at the moment its request is sent. */
    override fun createSession(
        target: ConversationDictationTarget,
        listener: ConversationDictationRecognitionListener,
    ): ConversationDictationRecognitionSession = createSession({ preferredWords(target) }, listener)

    /** Creates one recognizer session pinned to Android's explicit or unambiguous installed service. */
    private fun createSession(
        words: () -> Sequence<String>,
        listener: ConversationDictationRecognitionListener,
    ): ConversationDictationRecognitionSession {
        val selected =
            sessionRecognitionService?.takeIf { recognitionAvailable() }
                ?: throw ConversationDictationProviderUnavailableException()
        val pinned = sessionProvider ?: throw ConversationDictationProviderUnavailableException()
        conversationDictationDiagnostic("event=create_recognizer ${selected.describeProvider()}")
        val offline =
            OfflineSpeechSession(
                context = context,
                preferredWords = { preferredSpeechWords(words(), context.packageManager.preferredWordsLimit(selected)) },
            )
        val stream = openCallerAudioStream(selected, pinned.verifiedOffline, listener)
        return AndroidConversationDictationPlatformSession(
            callerAudio = stream,
            recognizer =
                modelReadiness.take(selected) ?: SpeechRecognizer.createSpeechRecognizer(context, selected),
            listener = listener,
            offline = offline.takeIf { pinned.verifiedOffline },
            providerIsCurrent = { providerInstallationIsCurrent(pinned) },
        )
    }

    /** Confirms [pinned] still matches the installed version and signing certificate before audio runs. */
    private fun providerInstallationIsCurrent(pinned: ConversationDictationProviderChoice): Boolean =
        if (pinned.verifiedOffline) {
            context.packageManager.verifiedOfflineSpeechProvider() == pinned.offlineInstallation
        } else {
            val installation = context.packageManager.speechProviderInstallation(pinned.packageName)
            val expectedSigner = pinned.signerSha256?.takeIf(String::isNotBlank)
            installation != null &&
                installation.versionCode == pinned.versionCode &&
                expectedSigner != null &&
                installation.signer == expectedSigner
        }

    /**
     * Keeps capture continuous across provider decoding when caller audio is established.
     * Other selected/preinstalled providers retain their own microphone without a capability probe.
     * A session that uses White Noise's recorder never gets a request without its stream.
     */
    @Suppress("MaxLineLength")
    private fun openCallerAudioStream(
        component: ComponentName,
        verifiedOffline: Boolean,
        listener: ConversationDictationRecognitionListener,
    ): ConversationDictationCallerAudioStream? {
        val systemSelected = selectedRecognitionService() != null
        val providerRecords = sessionProviderCanRecord
        val supported = conversationDictationAudioSourceSupported()
        val requirement = knownCallerAudioRequirement(pinnedCallerAudioProvider())
        val usesCallerAudio = conversationDictationUsesCallerAudio(providerRecords, supported, requirement)
        val capture = callerAudio.acquire(allowCreate = usesCallerAudio)
        val captureContinuous = capture?.continuousStreaming == true
        val providerContinuous = verifiedOffline && sessionProviderSupportsContinuous
        val continuousStreaming = captureContinuous && providerContinuous
        // Never feed a continuous-sized capture buffer through a chunked/context-edge stream.
        val source =
            if (captureContinuous && !providerContinuous) {
                null
            } else {
                val contextEdges =
                    if (verifiedOffline && !continuousStreaming) {
                        context.packageManager.callerAudioContextEdges(component)
                    } else {
                        null
                    }
                capture?.openProviderStream(
                    mainThreadDictationCallerAudioFailure(listener, capture::acknowledgeFailure),
                    contextEdges = contextEdges,
                    continuousStreaming = continuousStreaming,
                )
            }
        conversationDictationDiagnostic(
            "event=caller_audio_mode enabled=${source != null} continuous=${source?.continuousStreaming == true} " +
                "context_edges=${source?.contextEdges != null} system_selected=$systemSelected " +
                "provider_records=$providerRecords supported=$supported requirement=${requirement.name}",
        )
        if (source == null && (usesCallerAudio || capture != null)) {
            throw missingCallerAudioStream(capture, providerContinuous)
        }
        return source
    }

    /** Returns true when the active session targets the verified offline provider with continuous audio support. */
    private fun sessionUsesContinuousCallerAudio(): Boolean = sessionProvider?.verifiedOffline == true && sessionProviderSupportsContinuous

    /** Reports retained audio even after microphone closure. */
    override fun callerAudioHasPending(): Boolean = callerAudio.hasPending()

    /** Restores the original provider binding, not a later recording's capture mode. */
    override fun parkCallerAudio(): ConversationDictationParkedAudio? {
        val audio = callerAudio.park() ?: return null
        val provider = sessionProvider
        val service = sessionRecognitionService
        val providerCanRecord = sessionProviderCanRecord
        val providerSupportsContinuous = sessionProviderSupportsContinuous
        val prepared = providerPrepared
        return object : ConversationDictationParkedAudio {
            override fun restore(): Boolean {
                if (!audio.restore()) return false
                sessionProvider = provider
                sessionRecognitionService = service
                sessionProviderCanRecord = providerCanRecord
                sessionProviderSupportsContinuous = providerSupportsContinuous
                providerPrepared = prepared
                return true
            }

            override fun discard() = audio.discard()
        }
    }

    /** Accepts the failure of a recorder that ended by itself, so that its audio can be recognized. */
    override fun acknowledgeRetainedCallerAudioFailure() = callerAudio.acknowledgeRetainedFailure()

    /** Counts only the current recording. Parked and follow-up recordings wait for a turn of their own. */
    override fun callerAudioPendingMillis(): Long = callerAudio.pendingMillis()

    /** Lets a wait between two requests notice a dead recorder, since no provider session is open to report it. */
    override fun callerAudioCaptureEnded(): Boolean = callerAudio.captureEnded()

    /** Uses capture activity rather than recognizer callbacks delayed by chunk buffering. */
    override fun callerAudioSilenceMillis(): Long? = callerAudio.silenceMillis()

    override fun finishCallerAudioCapture(onClosed: () -> Unit): Boolean = callerAudio.finish(onClosed)

    override fun whenCallerAudioSealed(onSealed: () -> Unit) = callerAudio.whenSealed(onSealed)

    override fun forceCallerAudioCaptureClosure(onClosed: () -> Unit): Boolean = callerAudio.forceClose(onClosed)

    /** Detaches the logical capture before discarding PCM and notifying the caller of recorder closure. */
    override fun discardCallerAudio(onClosed: () -> Unit): Boolean {
        modelReadiness.release()
        return callerAudio.discard(onClosed)
    }

    /** Reports what is already known about the resolved provider build, without asking it. */
    override fun callerAudioRequirement(): ConversationDictationCallerAudioRequirement {
        if (!providerPrepared) prepareProviderSelection()
        if (sessionProvider != null && sessionRecognitionService == null) {
            return ConversationDictationCallerAudioRequirement.Unsupported
        }
        val requirement = knownCallerAudioRequirement(callerAudioProvider())
        conversationDictationDiagnostic("event=caller_audio_known requirement=${requirement.name}")
        return requirement
    }

    /**
     * Asks the resolved provider build whether it reads a caller-supplied descriptor, records a
     * conclusive answer for that exact build, and reports the answer once on the main thread.
     */
    override fun probeCallerAudioSupport(callback: (ConversationDictationCallerAudioRequirement) -> Unit): ConversationDictationTimeoutHandle {
        val provider = callerAudioProvider()
        val known = knownCallerAudioRequirement(provider)
        if (known != ConversationDictationCallerAudioRequirement.Unknown || provider == null) {
            // Nothing to ask: either the answer is already settled, or no provider build was
            // resolved and the ordinary session preflight owns that failure.
            callback(known)
            return ConversationDictationTimeoutHandle {}
        }
        return ConversationDictationCallerAudioProbe(
            context = context,
            provider = provider,
            verdicts = callerAudioVerdicts,
            resolveProvider = ::callerAudioProvider,
            callback = callback,
        ).start()
    }

    /** Preflight and stream creation use the same exact-build transport decision. */
    private fun knownCallerAudioRequirement(provider: ConversationDictationCallerAudioProvider?): ConversationDictationCallerAudioRequirement =
        conversationDictationKnownCallerAudioRequirement(
            provider = provider,
            audioSourceSupported = conversationDictationAudioSourceSupported(),
            providerCanRecord = sessionProviderCanRecord,
            recorded =
                provider?.let { callerAudioVerdicts.recorded(it.component, it.versionCode) }
                    ?: ConversationDictationCallerAudioRequirement.Unknown,
        )

    /**
     * Names the provider build a verdict can belong to.
     *
     * Both the component and its version code are required: a verdict describes one installed
     * build, so a version lookup that fails must leave the answer unknown rather than key a cache
     * entry on a version this app never read.
     */
    private fun callerAudioProvider(): ConversationDictationCallerAudioProvider? {
        if (!providerPrepared) prepareProviderSelection()
        return pinnedCallerAudioProvider()?.takeIf { pinnedProviderAvailable() }
    }

    private fun pinnedCallerAudioProvider(): ConversationDictationCallerAudioProvider? {
        val pinned = sessionProvider ?: return null
        return pinned.service?.let { component ->
            ConversationDictationCallerAudioProvider(component, pinned.versionCode, pinned.verifiedOffline)
        }
    }

    /** Preinstalled recognizers also receive Android's microphone binding capability. */
    private fun providerCanRecord(
        component: ComponentName?,
        androidSelected: ComponentName? = selectedRecognitionService(),
    ): Boolean {
        if (component != null && androidSelected == component) return true
        return component?.let {
            runCatching {
                val application = context.packageManager.getApplicationInfo(it.packageName, 0)
                application.flags and ApplicationInfo.FLAG_SYSTEM != 0
            }.getOrDefault(false)
        } ?: false
    }

    private fun providerVersionCode(packageName: String): Long? =
        runCatching {
            PackageInfoCompat.getLongVersionCode(context.packageManager.getPackageInfo(packageName, 0))
        }.getOrNull()

    private fun callerAudioPreferences() = context.getSharedPreferences(CONVERSATION_DICTATION_PREFERENCES_NAME, Context.MODE_PRIVATE)

    /** Parses Android's secure setting for the currently selected recognition service. */
    private fun selectedRecognitionService(): ComponentName? =
        conversationDictationRecognitionServiceComponent(
            Settings.Secure.getString(
                context.contentResolver,
                VOICE_RECOGNITION_SERVICE_SETTING,
            ),
        )

    private fun ComponentName?.describeProvider(): String {
        if (this == null) return "component=none"
        val versionCode = providerVersionCode(packageName)
        return "component=${flattenToShortString()} version_code=${versionCode ?: "unknown"}"
    }

    private companion object {
        val discoveryExecutor: Executor =
            Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "dictation-discovery").apply { isDaemon = true }
            }
    }
}
