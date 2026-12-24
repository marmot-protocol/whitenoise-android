package dev.ipf.whitenoise.android

import android.app.Application
import android.content.res.Resources
import android.util.Log
import androidx.work.Configuration
import androidx.work.Operation
import androidx.work.await
import dev.ipf.whitenoise.android.audio.DictationDiagnostics
import dev.ipf.whitenoise.android.audio.VoicePlaybackController
import dev.ipf.whitenoise.android.core.DateTimeFormatState
import dev.ipf.whitenoise.android.core.prewarmNativeLibrary
import dev.ipf.whitenoise.android.diagnostics.DmCreationDiagnostics
import dev.ipf.whitenoise.android.diagnostics.PerformanceDiagnostics
import dev.ipf.whitenoise.android.diagnostics.StartupDiagnostics
import dev.ipf.whitenoise.android.media.EphemeralPlaybackStore
import dev.ipf.whitenoise.android.media.fenceEphemeralPlaybackBackgroundPublications
import dev.ipf.whitenoise.android.media.reconcileSharedFileExpiry
import dev.ipf.whitenoise.android.media.recoverSharedPlaintextWipes
import dev.ipf.whitenoise.android.media.setEphemeralPlaybackAppBackgrounded
import dev.ipf.whitenoise.android.media.sweepEphemeralPlaybackPlaintext
import dev.ipf.whitenoise.android.notifications.ConversationShortcutKey
import dev.ipf.whitenoise.android.notifications.NativePushRegistrationSyncScheduler
import dev.ipf.whitenoise.android.notifications.NotificationLanguage
import dev.ipf.whitenoise.android.notifications.PushWakeRecoveryScheduler
import dev.ipf.whitenoise.android.state.AppLanguageResources
import dev.ipf.whitenoise.android.state.AttachmentTransfers
import dev.ipf.whitenoise.android.state.BackgroundAccountWorkerRuntime
import dev.ipf.whitenoise.android.state.HistoryBackupScheduleSignals
import dev.ipf.whitenoise.android.state.HistoryBackupWorker
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.applyApplicationLanguageTag
import dev.ipf.whitenoise.android.state.onChatListScreenExpected
import dev.ipf.whitenoise.android.state.openMarmotRuntime
import dev.ipf.whitenoise.android.state.persistedApplicationLanguageTag
import dev.ipf.whitenoise.android.state.readHistoryBackupEnabled
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.state.stopPausedVoicePlayback
import dev.ipf.whitenoise.android.ui.BuiltinEmojiSetChoices
import dev.ipf.whitenoise.android.ui.CustomEmojiStore
import dev.ipf.whitenoise.android.ui.conversation.media.ConversationCameraActivity
import dev.ipf.whitenoise.android.ui.createRecentEmojiRecentsOwner
import dev.ipf.whitenoise.android.ui.navigation.MainShellProcessState
import dev.ipf.whitenoise.android.ui.onboarding.setup.recordAccountSetupBackground
import dev.ipf.whitenoise.android.updates.AppUpdateWorker
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Single-flight latch for deferred periodic work scheduling with reservation-owned resets. */
internal class BackgroundWorkSchedulingGate {
    private val activeToken = AtomicReference<Any?>(null)

    /** Claims the gate once and invokes [block] if unclaimed; returns true when this caller claimed it. */
    fun start(block: () -> Unit): Boolean = start { _ -> block() }

    /** Claims the gate once and passes its unique reservation token to [block] when unclaimed. */
    fun start(block: (Any) -> Unit): Boolean {
        val token = Any()
        if (!activeToken.compareAndSet(null, token)) return false
        var started = false
        try {
            block(token)
            started = true
        } finally {
            if (!started) resetAfterFailure(token)
        }
        return true
    }

    /** Releases only the matching [token] reservation after failure or cancellation so newer claims stay intact. */
    fun resetAfterFailure(token: Any) {
        activeToken.compareAndSet(token, null)
    }
}

open class WhiteNoiseApplication :
    Application(),
    Configuration.Provider {
    override val workManagerConfiguration: Configuration by lazy {
        Configuration.Builder().build()
    }
    private val backgroundWorkSchedulingGate = BackgroundWorkSchedulingGate()
    private val historyBackupSchedulingReleased = MutableStateFlow(false)
    internal val isHistoryBackupSchedulingReleased: Boolean
        get() = historyBackupSchedulingReleased.value
    internal val backgroundAccountWorkerRuntime by lazy {
        BackgroundAccountWorkerRuntime(
            existingRuntime = { initializedAppState()?.retentionSweepRuntimeOrNull() },
            openRuntime = { openMarmotRuntime(this) },
        )
    }

    // The scheduler reaches WorkManager only for a durable, non-exhausted wake or push-sync marker.
    private val pushWakeRecoveryStart =
        PushWakeRecoveryStart {
            applicationScope.launch(Dispatchers.IO) {
                PushWakeRecoveryScheduler.schedule(this@WhiteNoiseApplication)
                NativePushRegistrationSyncScheduler.schedule(this@WhiteNoiseApplication, passiveRecovery = true)
            }
        }

    /**
     * Process-wide app state. Open so worker tests can substitute a fixture
     * state behind the same `applicationContext as WhiteNoiseApplication`
     * boundary the production workers use.
     */
    private val appStateDelegate =
        lazy {
            prewarmNativeLibraryOnce()
            WhiteNoiseAppState(this).also { state ->
                state.accountSwitchHandoff.firstList.hasScreen = { foregroundActivities.expectsConversationHost }
                dev.ipf.whitenoise.android.widget.ConversationWidgets
                    .observe(this, state)
                applicationScope.launch(Dispatchers.IO) {
                    state.retentionWakes.observe(state)
                }
                applicationScope.launch(Dispatchers.IO) {
                    HistoryBackupWorker.observeAccountInventory(
                        context = this@WhiteNoiseApplication,
                        authoritativeAccounts = state.authoritativeAccounts,
                        schedulingReleased = historyBackupSchedulingReleased,
                        revisions = HistoryBackupScheduleSignals.revisions,
                        setupEligibility = state.accountSetup.backupScheduleEligibility,
                        readBackupEnabled = state::readHistoryBackupEnabled,
                    )
                }
            }
        }
    open val appState: WhiteNoiseAppState by appStateDelegate

    private val nativePrewarmStarted = AtomicBoolean(false)

    @Volatile
    private var startupPlaybackSweepJob: kotlinx.coroutines.Job? = null

    /** Awaits the process startup playback sweep so tests planting untracked fixture files do not race it. */
    @androidx.annotation.VisibleForTesting
    internal suspend fun awaitStartupPlaybackSweepForTests() {
        startupPlaybackSweepJob?.join()
    }

    /**
     * Loads the native library off Main, once, on the first [appState] access (the launcher
     * activity makes it right after `super.onCreate`). Tile, tone, receiver and widget starts
     * never build a runtime, so they do not map the library.
     */
    internal fun prewarmNativeLibraryOnce() {
        if (nativePrewarmStarted.compareAndSet(false, true)) {
            applicationScope.launch(Dispatchers.IO) { prewarmNativeLibrary(this@WhiteNoiseApplication) }
        }
    }

    /** Inspects an existing runtime without bootstrapping solely to decide push ownership. */
    internal open fun initializedAppState(): WhiteNoiseAppState? =
        if (appStateDelegate.isInitialized()) {
            appState
        } else {
            null
        }

    val recentEmojiRecentsOwner by lazy {
        createRecentEmojiRecentsOwner()
    }

    private val customEmojiStoreDelegate =
        lazy {
            CustomEmojiStore(File(filesDir, CustomEmojiStore.DIRECTORY)) {
                dev.ipf.whitenoise.android.ui
                    .customEmojiDomain(this)
            }
        }
    internal val customEmojiStore: CustomEmojiStore by customEmojiStoreDelegate

    /** Returns the custom emoji store only if already initialized, so trims never touch disk when cold. */
    internal fun initializedCustomEmojiStore(): CustomEmojiStore? =
        if (customEmojiStoreDelegate.isInitialized()) {
            customEmojiStore
        } else {
            null
        }

    internal val builtinEmojiSetChoices by lazy { BuiltinEmojiSetChoices(this) }

    private val mainShellProcessStateDelegate =
        lazy {
            MainShellProcessState(appState)
        }
    internal val mainShellProcessState: MainShellProcessState by mainShellProcessStateDelegate

    private val foregroundActivities =
        AppForegroundActivities(
            tracks = { it is MainActivity || it is ConversationCameraActivity },
            hostsConversation = { it is MainActivity },
            onConversationHostChanged = { visible -> initializedAppState()?.setConversationHostVisible(visible) },
            onConversationHostExpected = { expected -> initializedAppState()?.onChatListScreenExpected(expected) },
            onChanged = { activity, foreground ->
                VoicePlaybackController.appVisible.value = foreground
                if (!activity.isChangingConfigurations) {
                    setEphemeralPlaybackAppBackgrounded(!foreground, cacheDir)
                }
                if (!foreground && !activity.isChangingConfigurations) {
                    val sweepGeneration = fenceEphemeralPlaybackBackgroundPublications(cacheDir)
                    stopPausedVoicePlayback()
                    dev.ipf.whitenoise.android.media.sandbox.MediaWorkerResidency
                        .trim(hidden = true)
                    if (initializedAppState() == null) {
                        applicationScope.launch(Dispatchers.IO) {
                            sweepEphemeralPlaybackPlaintext(
                                cacheRoot = cacheDir,
                                retireHeld = true,
                                maxGeneration = sweepGeneration,
                                fencePending = false,
                            )
                        }
                    }
                }
                initializedAppState()?.takeUnless { foreground && it.appInForeground }?.let { state ->
                    if (!foreground && !activity.isChangingConfigurations) state.recordAccountSetupBackground()
                    state.setAppInForeground(foreground, dismissRetainedVisibleConversation = false)
                }
            },
        )

    /** Reports the app's own started interactive activities without constructing AppState. */
    internal val hasStartedAppActivity: Boolean
        get() = foregroundActivities.hasStartedActivity

    /** Reset task-owned UI state without discarding the process-warm chat list. */
    internal fun onTaskRemoved() {
        foregroundActivities.clearRemovedTask()
        if (mainShellProcessStateDelegate.isInitialized()) {
            mainShellProcessState.onTaskRemoved()
        }
        appState.onTaskRemoved()
    }

    /**
     * Process-lifetime scope for short fire-and-forget work that must survive
     * a component's teardown — e.g. a stopping service recording durable
     * state. Owning it here keeps such work off unowned per-call scopes. The
     * handler keeps one bad future launch from crashing the whole process:
     * SupervisorJob isolates siblings but does not swallow exceptions.
     */
    val applicationScope: CoroutineScope =
        CoroutineScope(
            SupervisorJob() +
                Dispatchers.Default +
                CoroutineExceptionHandler { _, throwable ->
                    if (BuildConfig.DEBUG) {
                        Log.w("WhiteNoiseApplication", "unhandled applicationScope failure", throwable)
                    } else {
                        Log.w("WhiteNoiseApplication", "unhandled applicationScope failure")
                    }
                },
        )

    private val languageResources = AppLanguageResources()

    /** Null in the isolated decoder processes and until [onCreate] has applied the app's language. */
    internal var notificationLanguage: NotificationLanguage? = null
        private set

    /** Reads app-wide text, such as notifications, in the app's language on every supported Android version. */
    override fun getResources(): Resources = languageResources.of(baseContext)

    /** Attaches process-wide diagnostics, language, playback and transfer-count wiring before any component runs. */
    override fun onCreate() {
        super.onCreate()
        if (android.os.Process.isIsolated()) return
        val startupGeneration = EphemeralPlaybackStore.beginStartupSweepGeneration()
        startupPlaybackSweepJob =
            applicationScope.launch(Dispatchers.IO) {
                runCatchingCancellable {
                    sweepEphemeralPlaybackPlaintext(
                        cacheRoot = cacheDir,
                        maxGeneration = startupGeneration,
                        fencePending = false,
                    )
                }.onFailure {
                    Log.w("WhiteNoiseApplication", "ephemeral playback sweep will retry on next startup")
                }
            }
        registerActivityLifecycleCallbacks(foregroundActivities)
        dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
            .install(this)
        dev.ipf.whitenoise.android.media.sandbox.MediaWorkerResidency
            .attach(this)
        dev.ipf.whitenoise.android.core.AvatarPreWarmPolicy
            .attach(this)
        DictationDiagnostics.attach(this)
        DmCreationDiagnostics.attach(this)
        StartupDiagnostics.bind(this)
        PerformanceDiagnostics.bind(this)
        // AppCompat must receive custom-stored locales before MainActivity's
        // onCreate on API 32 and lower so it can wrap the Activity context.
        // Deliberate, accepted cold-start disk read (#5663).
        applyApplicationLanguageTag(
            RuntimePolicyHooks.allowThreadDiskReads { persistedApplicationLanguageTag(this) },
        )
        notificationLanguage = NotificationLanguage(this, applicationScope).also(::registerComponentCallbacks)
        DateTimeFormatState.refreshSystem(this)
        DateTimeFormatState.observeWallClock(this)
        VoicePlaybackController.attach(this)
        AttachmentTransfers.install(this)
        ConversationShortcutKey.attach(this)
        applicationScope.launch(Dispatchers.IO) {
            runCatchingCancellable {
                ConversationShortcutKey.warmAndPurgeLegacyShortcuts(this@WhiteNoiseApplication)
            }.onFailure {
                Log.w("WhiteNoiseApplication", "conversation shortcut key warmup will retry")
            }
            recoverSharedPlaintextWipes(this@WhiteNoiseApplication) { _, _ ->
                Log.w("WhiteNoiseApplication", "shared plaintext cleanup will retry")
            }
            runCatchingCancellable {
                reconcileSharedFileExpiry(this@WhiteNoiseApplication)
            }.onFailure {
                Log.w("WhiteNoiseApplication", "shared file expiry will retry on next startup")
            }
        }
        pushWakeRecoveryStart.attach(this)
    }

    /** Handles Android's supported visibility/pressure signals without bootstrapping a cold runtime. */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (android.os.Process.isIsolated()) return
        val trim =
            dev.ipf.whitenoise.android.media
                .presentationMemoryTrim(level) ?: return
        releasePresentationMemory(trim, uiHidden = level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
    }

    /**
     * Android still sends this when the whole device runs low, including to a visible app, and older versions may send
     * it without a matching trim level. It empties expendable caches like a critical trim, without marking the UI
     * hidden.
     */
    @Suppress("OVERRIDE_DEPRECATION") // Deprecated on API 34 in favour of onTrimMemory, which is handled above.
    override fun onLowMemory() {
        super.onLowMemory()
        if (android.os.Process.isIsolated()) return
        releasePresentationMemory(dev.ipf.whitenoise.android.media.PresentationMemoryTrim.EMPTY, uiHidden = false)
    }

    /** Releases every process and app-state presentation cache to [trim]'s share; never bootstraps a cold runtime. */
    private fun releasePresentationMemory(
        trim: dev.ipf.whitenoise.android.media.PresentationMemoryTrim,
        uiHidden: Boolean,
    ) {
        dev.ipf.whitenoise.android.core.AvatarImageLoader
            .trimMemory(trim)
        dev.ipf.whitenoise.android.core.GroupAvatarImageLoader
            .trimMemory(trim)
        dev.ipf.whitenoise.android.ui.conversation.media
            .trimRemoteGiphyMemory(trim)
        dev.ipf.whitenoise.android.media.Thumbhash
            .trimMemory(trim)
        dev.ipf.whitenoise.android.audio.AudioWaveformExtractor
            .trimMemory(trim)
        dev.ipf.whitenoise.android.media.MediaInventory
            .trimMemory(trim)
        dev.ipf.whitenoise.android.ui.EmojiData
            .trimMemory(trim)
        initializedCustomEmojiStore()?.trimMemory(trim)
        dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
            .trimMemory(uiHidden = uiHidden)
        initializedAppState()?.trimPresentationMemory(trim)
    }

    /** Starts the work held back for the first frame: the push-wake check, and periodic work with retry on failure. */
    internal fun ensurePeriodicWorkScheduled(
        scope: CoroutineScope = applicationScope,
        schedule: () -> List<Operation> = {
            buildList {
                AppUpdateWorker.schedule(this@WhiteNoiseApplication)?.let(::add)
            }
        },
    ) {
        // The main screen has drawn, so the interrupted-wake check no longer competes with its first frame.
        pushWakeRecoveryStart.recover()
        historyBackupSchedulingReleased.value = true
        backgroundWorkSchedulingGate.start { reservation ->
            val scheduled = AtomicBoolean(false)
            val job =
                scope.launch {
                    runCatchingCancellable {
                        schedule().forEach { operation -> operation.await() }
                    }.onSuccess {
                        scheduled.set(true)
                    }.onFailure { error ->
                        if (BuildConfig.DEBUG) {
                            Log.w("WhiteNoiseApplication", "periodic work scheduling failed", error)
                        } else {
                            Log.w("WhiteNoiseApplication", "periodic work scheduling failed")
                        }
                    }
                }
            job.invokeOnCompletion {
                if (!scheduled.get()) backgroundWorkSchedulingGate.resetAfterFailure(reservation)
            }
        }
    }
}
