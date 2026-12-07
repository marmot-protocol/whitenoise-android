package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.audio.AttachmentSpeechDestination
import dev.ipf.whitenoise.android.audio.tts.AndroidTtsSpeechEngine
import dev.ipf.whitenoise.android.audio.tts.TtsEngineChoice
import dev.ipf.whitenoise.android.audio.tts.TtsEngineHandle
import dev.ipf.whitenoise.android.audio.tts.TtsEngineResolver
import dev.ipf.whitenoise.android.audio.tts.TtsEngineSelectionResult
import dev.ipf.whitenoise.android.audio.tts.TtsEngineSelectionSnapshot
import dev.ipf.whitenoise.android.audio.tts.TtsHistoryPager
import dev.ipf.whitenoise.android.audio.tts.TtsHistorySession
import dev.ipf.whitenoise.android.audio.tts.TtsPlaybackForegroundService
import dev.ipf.whitenoise.android.audio.tts.TtsResolutionResult
import dev.ipf.whitenoise.android.audio.tts.TtsSpeakableEntry
import dev.ipf.whitenoise.android.audio.tts.TtsState
import dev.ipf.whitenoise.android.audio.tts.TtsVoiceKey
import dev.ipf.whitenoise.android.audio.tts.TtsVoiceResolution
import dev.ipf.whitenoise.android.audio.tts.adoptTtsEngineSelection
import dev.ipf.whitenoise.android.audio.tts.resolveTtsOnDispatcher
import dev.ipf.whitenoise.android.audio.tts.speech.PreparedRenderedHit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import java.util.Locale

/** App state that read-aloud reads at call time. Nothing here is read while [AppReadAloud] is constructed. */
internal interface AppReadAloudHost {
    val activeAccountRef: String?
    val accountSwitchHandoff: AccountSwitchLocalSnapshotHandoff
    val mutationsScope: CoroutineScope
    val appLockScreenVisible: Boolean

    /** Main-thread scope for the history session, created when that session is first used. */
    fun createHistoryScope(): CoroutineScope

    fun createAutoReadContinuation(): TtsAutoReadContinuation

    fun historyPager(
        accountRef: String?,
        groupIdHex: String,
    ): TtsHistoryPager?
}

/**
 * Process-wide read-aloud: preferences, engine discovery and selection, the speech controller, and which
 * account and conversation own the current speech. One speech owner at a time; removing its account or
 * turning off its conversation's auto-read ends the speech and every navigation credential it held.
 */
@Suppress("TooManyFunctions") // AppState delegates each read-aloud entry point here so screens are unchanged.
internal class AppReadAloud(
    private val appContext: Context,
    internal val host: AppReadAloudHost,
    internal val ttsVoicePreferences: TtsVoicePreferences = TtsVoicePreferences(appContext),
    private val ttsEngineResolver: TtsEngineResolver =
        TtsEngineResolver(appContext, selectedVoice = ttsVoicePreferences::selectedVoice),
) {
    internal val ttsRefreshMutex = Mutex()
    internal val ttsPlaybackTrust = TtsPlaybackTrustConsent(this) { attachedTtsHandle }
    internal var ttsLanguageRecheckPending by mutableStateOf(false)
        private set

    /** Reports whether the connected engine still requires playback consent. */
    internal fun ttsEngineNeedsAcknowledgment(): Boolean = ttsPlaybackTrust.needsAcknowledgment()

    /**
     * Discovers the engine on demand, again after a device language change, and checks the playback owner's consent
     * before sending text in [locale]. An engine with no voice for [locale] asks nothing: its start is refused before
     * any text is sent. A failed recheck stops the start without asking, and the next start rechecks.
     */
    internal suspend fun confirmTtsPlaybackTrust(
        locale: Locale,
        current: () -> Boolean,
    ): Boolean {
        if (!current()) return false
        // After a device language change, the voice check is about another language, so discovery runs again.
        if (ttsVoiceCheckIsStale()) refreshTtsAvailability() else refreshTtsAvailability(onlyIfUnresolved = true)
        return !ttsVoiceCheckIsStale() && (ttsLacksVoiceFor(locale) || ttsPlaybackTrust.confirm(current))
    }

    /** The language of the latest start refused because the engine has no voice for it, or null. */
    internal var ttsRefusedLanguageWithoutVoice: Locale? = null
        private set

    /** True when the attached engine reported, as it connected, that it has no voice for [locale]'s language. */
    internal fun ttsLacksVoiceFor(locale: Locale): Boolean {
        val resolution = ttsResolution ?: return false
        return resolution.handle === attachedTtsHandle && resolution.lacksVoiceFor(locale)
    }

    /** Refuses a start in a language the engine has no voice for, before it binds, and records it for the notice. */
    private fun refuseLanguageWithoutVoice(locale: Locale): Boolean =
        ttsLacksVoiceFor(locale).also { refused -> ttsRefusedLanguageWithoutVoice = locale.takeIf { refused } }

    internal val ttsEnginePreferences = TtsEnginePreferences(appContext)
    internal val ttsRatePreferences = TtsRatePreferences(appContext)
    internal val ttsMediaMixPreferences = TtsMediaMixPreferences(appContext)

    // Process-wide read-aloud playback: survives navigation between chats and
    // back to the chat list, matching VoicePlaybackController's lifetime.
    val ttsController = createAppTtsController(appContext, ttsRatePreferences, ttsMediaMixPreferences)
    var ttsResolution by mutableStateOf<TtsResolutionResult?>(null)
        private set
    var ttsVoiceResolution by mutableStateOf(TtsVoiceResolution.Empty)
        private set

    // The (account, conversation) pair that owns the current auto-read
    // session, or null when speech is manual or idle. Live continuation
    // appends only for the owner: a manual Speak aloud replaces the queue and
    // ends the session; another chat's — or another ACCOUNT'S view of the
    // same group — must never extend it.
    internal var ttsAutoReadSessionKey by mutableStateOf<String?>(null)
        private set
    private val ttsAutoReadContinuation by lazy { host.createAutoReadContinuation() }

    // Manual speech deliberately has no auto-read session key, but it still
    // owns decrypted text that must stop when its account is removed.
    internal var ttsSpeechAccountRef: String? = null
        private set
    internal val attachmentSpeechDestination = MutableStateFlow<AttachmentSpeechDestination?>(null)

    /** Captures a conversation's account before any suspending speech projection. */
    internal fun captureTtsAccountOwner(account: String?): () -> Boolean {
        val generation = host.accountSwitchHandoff.capture()
        return {
            account != null && account == host.activeAccountRef && host.accountSwitchHandoff.isCurrent(generation)
        }
    }

    /** Reader controls may only address speech owned by the current local account. */
    internal fun ownsCurrentAccountSpeech(): Boolean = ttsSpeechAccountRef?.let { it == host.activeAccountRef } == true

    fun ownsTtsAutoReadSession(groupIdHex: String): Boolean {
        val key = ttsAutoReadSessionKey ?: return false
        return key == ttsAutoReadKey(host.activeAccountRef, groupIdHex)
    }

    /** Starts read-aloud for one or more speakable messages after any required approval. */
    fun speakAloud(
        entries: List<TtsSpeakableEntry>,
        locale: Locale,
        startSentenceIndex: Int = 0,
    ): Boolean {
        val started =
            !refuseLanguageWithoutVoice(locale) &&
                synchronized(ttsController) {
                    val previousGeneration = ttsController.state.value.messageProgressGeneration
                    val previousCallbackGeneration = ttsController.playbackCallbackGeneration()
                    val accepted =
                        !ttsEngineNeedsAcknowledgment() && ttsController.speak(entries, locale, startSentenceIndex)
                    // A pre-playback refusal (offline-language) tears down the queue without a new message generation.
                    if (accepted ||
                        ttsController.state.value.messageProgressGeneration != previousGeneration ||
                        ttsController.playbackCallbackGeneration() != previousCallbackGeneration
                    ) {
                        clearTtsPlaybackOwnership()
                    }
                    if (accepted) ttsSpeechAccountRef = host.activeAccountRef
                    accepted
                }
        if (!started) return false

        // Stop private speech if its foreground service fails to provide a visible stop control.
        val foregroundStarted = TtsPlaybackForegroundService.start(appContext)
        if (!foregroundStarted) stopSpeaking()
        return foregroundStarted
    }

    /** [speakAloud] for an auto-read backlog, marking the owning conversation. */
    fun speakAloudAutoRead(
        groupIdHex: String,
        entries: List<TtsSpeakableEntry>,
        locale: Locale,
        startSentenceIndex: Int = 0,
    ): Boolean {
        val owner = ttsAutoReadKey(host.activeAccountRef, groupIdHex) ?: return false
        val started = speakAloud(entries, locale, startSentenceIndex)
        if (started) {
            ttsAutoReadSessionKey = owner
            ttsHistorySession.onConversationSessionStarted(host.activeAccountRef, groupIdHex)
            host.activeAccountRef?.let { ttsAutoReadContinuation.start(it, groupIdHex, locale) }
        }
        return started
    }

    /**
     * Prepares reader text off the controller lock, preserving caller/account ownership through playback commit.
     * Account-switch generation prevents an A-B-A return from reviving old work. Cleanup is session-scoped so
     * a revoked or cancelled request cannot clear a replacement queue's ownership.
     * The start's placeholder session replaces the previous queue as soon as it is claimed, so the previous
     * conversation's auto-read and history ownership is revoked there, before the language check; a change to that
     * conversation's auto-read setting can then no longer stop the new start. A refused start clears what it claimed.
     */
    suspend fun speakAloudPrepared(
        entries: List<TtsSpeakableEntry>,
        locale: Locale,
        startSentenceIndex: Int = 0,
        startRenderedHit: PreparedRenderedHit? = null,
        isCurrent: () -> Boolean = { true },
    ): Boolean {
        if (refuseLanguageWithoutVoice(locale) || ttsEngineNeedsAcknowledgment()) return false
        val ownerAccount = host.activeAccountRef
        val ownerGeneration = host.accountSwitchHandoff.capture()
        var preparingSessionId: Long? = null
        try {
            val started =
                ttsController.speakAsync(
                    entries,
                    locale,
                    startSentenceIndex,
                    startRenderedHit,
                    isCurrent = {
                        isCurrent() &&
                            !ttsEngineNeedsAcknowledgment() &&
                            host.activeAccountRef == ownerAccount &&
                            host.accountSwitchHandoff.isCurrent(ownerGeneration)
                    },
                ) {
                    preparingSessionId = ttsController.state.value.sessionId
                    ttsSpeechAccountRef = ownerAccount
                    ttsAutoReadSessionKey = null
                    ttsHistorySession.onSessionCleared()
                    TtsPlaybackForegroundService.start(appContext)
                }
            return started
        } finally {
            // Check and clear under the same monitor as queue starts, not against a stale Idle snapshot. A start
            // that ended the previous queue claimed this preparation's session first, so a refusal clears that
            // ownership too.
            synchronized(ttsController) {
                val state = ttsController.state.value
                if (state is TtsState.Idle &&
                    state.sessionId == preparingSessionId &&
                    ttsSpeechAccountRef == ownerAccount
                ) {
                    clearTtsPlaybackOwnership()
                }
            }
        }
    }

    suspend fun speakAloudAutoRead(
        groupIdHex: String,
        entries: List<TtsSpeakableEntry>,
        locale: Locale,
        startSentenceIndex: Int = 0,
        startRenderedHit: PreparedRenderedHit? = null,
        backgroundPreparation: Boolean,
        canCommit: () -> Boolean = { true },
    ): Boolean {
        if (!canCommit()) return false
        val ownerAccount = host.activeAccountRef
        return if (!backgroundPreparation) {
            speakAloudAutoRead(groupIdHex, entries, locale, startSentenceIndex)
        } else {
            ttsAutoReadKey(ownerAccount, groupIdHex)?.let { owner ->
                speakAloudPrepared(
                    entries,
                    locale,
                    startSentenceIndex,
                    startRenderedHit,
                    isCurrent = canCommit,
                ).also { started ->
                    if (started) {
                        ttsAutoReadSessionKey = owner
                        ttsHistorySession.onConversationSessionStarted(ownerAccount, groupIdHex)
                        ownerAccount?.let { ttsAutoReadContinuation.start(it, groupIdHex, locale) }
                    }
                }
            } ?: false
        }
    }

    /**
     * History paging for the read-aloud transport. The backing conversation
     * controller is resolved per edge request, so a controller recreated by
     * navigation keeps serving the same playback session.
     */
    val ttsHistorySession: TtsHistorySession by lazy {
        TtsHistorySession(
            controller = ttsController,
            scope = host.createHistoryScope(),
            resolvePager = host::historyPager,
        )
    }

    internal val ttsAutoReadPreferences = TtsAutoReadPreferences(appContext)

    fun isConversationAutoRead(groupIdHex: String): Boolean {
        val accountRef = host.activeAccountRef ?: return false
        return conversationAutoReadFor(accountRef, groupIdHex)
    }

    internal fun conversationAutoReadFor(
        accountRef: String,
        groupIdHex: String,
    ): Boolean = ttsAutoReadPreferences.isConversationAutoRead(accountRef, groupIdHex)

    fun setTtsAutoReadGlobalDefault(enabled: Boolean) {
        ttsAutoReadPreferences.setGlobalDefaultEnabled(enabled)
        reconcileOwnedTtsAutoReadSession()
    }

    fun setConversationAutoReadOverride(
        groupIdHex: String,
        override: TtsAutoReadOverride?,
    ) {
        val accountRef = host.activeAccountRef ?: return
        if (override == null) {
            ttsAutoReadPreferences.clearConversationOverride(accountRef, groupIdHex)
        } else {
            ttsAutoReadPreferences.setConversationOverride(accountRef, groupIdHex, override)
        }
        reconcileOwnedTtsAutoReadSession()
    }

    private fun reconcileOwnedTtsAutoReadSession() {
        val sessionKey = ttsAutoReadSessionKey ?: return
        val separator = sessionKey.indexOf('|')
        if (separator <= 0 || separator == sessionKey.lastIndex) return
        val accountRef = sessionKey.substring(0, separator)
        val groupIdHex = sessionKey.substring(separator + 1)
        if (!conversationAutoReadFor(accountRef, groupIdHex)) {
            stopOwnedTtsAutoReadSession()
        }
    }

    /** Stops an owned conversation auto-read queue and revokes its account/history navigation ownership. */
    internal fun stopOwnedTtsAutoReadSession() {
        if (ttsAutoReadSessionKey == null) return
        ttsController.stop()
        ttsSpeechAccountRef = null
        ttsAutoReadSessionKey = null
        ttsHistorySession.onSessionCleared()
        attachmentSpeechDestination.value = null
    }

    /** Account removal ends any owned speech so its decrypted text stops being spoken. */
    internal fun stopTtsForRemovedAccount(accountRef: String) {
        val speechOwner = ttsSpeechAccountRef
        if (speechOwner != null && speechOwner != accountRef) return
        ttsController.stop()
        ttsSpeechAccountRef = null
        ttsAutoReadSessionKey = null
        ttsHistorySession.onSessionCleared()
        attachmentSpeechDestination.value = null
    }

    /** Live continuation for auto-read: extends an active read-aloud queue. */
    fun appendSpeech(
        entry: TtsSpeakableEntry,
        locale: Locale,
    ): Boolean {
        // A session paged away from the live tail must not have arrivals
        // spliced next to unrelated older history — they stay reachable
        // through next-message paging instead.
        if (ttsEngineNeedsAcknowledgment() || !ttsHistorySession.allowsLiveAppend()) return false
        return ttsController.appendSpeech(entry, locale)
    }

    internal var ttsReaderStops = 0L // Reader Stops and declined warnings, not app-made stops or error dismissals.

    /** Stops the active speech queue and immediately revokes every transient source-navigation credential. */
    fun stopSpeaking(byReader: Boolean = false) {
        if (byReader && ttsController.state.value !is TtsState.Error) ttsReaderStops++
        ttsPlaybackTrust.cancel()
        ttsController.stop()
        clearTtsPlaybackOwnership()
    }

    /** Clears the account, auto-read, history and attachment ownership of a retired speech session. */
    internal fun clearTtsPlaybackOwnership() {
        ttsSpeechAccountRef = null
        ttsAutoReadSessionKey = null
        ttsHistorySession.onSessionCleared()
        attachmentSpeechDestination.value = null
    }

    fun setTtsRateOverride(rate: Float?) {
        ttsRatePreferences.setRateOverride(rate)
        ttsController.onSpeechRateChanged()
    }

    /** Enables the explicitly opted-in active-media mixing mode. */
    internal fun setTtsMediaMixEnabled(enabled: Boolean) {
        ttsMediaMixPreferences.setEnabled(enabled)
    }

    /** Applies a bounded mix level at the next queued sentence boundary. */
    internal fun setTtsMediaMixVolume(volume: TtsMediaMixVolume) {
        ttsMediaMixPreferences.setVolume(volume)
        ttsController.onMediaMixVolumeChanged()
    }

    internal var attachedTtsHandle: TtsEngineHandle? = null
        private set

    /**
     * Pairs [attachedTtsHandle] with [ttsVoiceResolution], so an engine's voice report lands only while it is attached.
     * Taken by no other lock's holder: an engine reports while its own language change holds it.
     */
    private val voiceResolutionLock = Any()

    /** Publishes discovery state and atomically replaces the controller's engine adapter. */
    internal fun publishTtsResolution(resolution: TtsResolutionResult?) {
        if (resolution?.handle != null) ttsLanguageRecheckPending = false
        ttsResolution = resolution
        val handle = resolution?.handle
        // Reattaching the same healthy handle would stop speech and reset its current voice.
        if (handle === attachedTtsHandle) return
        ttsPlaybackTrust.onHandleReplaced()
        clearTtsPlaybackOwnership()
        synchronized(voiceResolutionLock) {
            ttsVoiceResolution = handle?.voiceResolution ?: TtsVoiceResolution.Empty
            attachedTtsHandle = handle
        }
        if (handle != null) {
            ttsController.attachEngine(
                AndroidTtsSpeechEngine(
                    textToSpeech = handle.textToSpeech,
                    enginePackage = handle.enginePackage,
                    selectedVoice = { ttsVoicePreferences.selectedVoice(handle.enginePackage) },
                    onVoiceResolved = { voiceResolution -> publishVoiceResolution(handle, voiceResolution) },
                    requireOfflineVoice = handle.voiceResolution.effectiveKey != null,
                    onConnectionUncertain = { retireFailedTtsConnection(handle) },
                    voiceCatalogue = handle.voiceCatalogue,
                    connectionHealth = handle.connectionHealth,
                    providerRouteIsCurrent = handle.providerRouteIsCurrent,
                ),
                engineKey = handle.enginePackage,
            )
        } else {
            ttsController.detachEngine()
        }
    }

    /**
     * Records [resolution], reported by [handle]'s engine, only while [handle] is still attached: a replaced engine's
     * language change can finish after its replacement is published, and its voices must not replace the new ones.
     */
    private fun publishVoiceResolution(
        handle: TtsEngineHandle,
        resolution: TtsVoiceResolution,
    ) = synchronized(voiceResolutionLock) {
        if (attachedTtsHandle === handle) ttsVoiceResolution = resolution
    }

    /** Clears approval and releases a suspect connection before discovering an engine again. */
    private fun retireFailedTtsConnection(handle: TtsEngineHandle) {
        host.mutationsScope.launch {
            // The synchronous adapter is already retired. Defer controller replacement until its current call unwinds.
            yield()
            val retired =
                ttsRefreshMutex.withLock {
                    if (attachedTtsHandle !== handle) return@withLock false
                    publishTtsResolution(ttsResolution?.copy(handle = null))
                    runCatching { handle.release() }
                    true
                }
            if (retired) refreshTtsAvailability()
        }
    }

    val ttsDiscoveryComplete: Boolean
        get() = ttsResolution != null
    val ttsCanOfferPlayback: Boolean
        get() = !ttsDiscoveryComplete || ttsResolution?.hasUsableEngine == true || ttsLanguageRecheckPending

    /** Returns the resolved platform engine list and default used by the settings surface. */
    @Suppress("MaxLineLength")
    internal fun ttsEngineChoice(): TtsEngineChoice = ttsResolution?.engineChoice() ?: TtsEngineChoice(null, emptyList())

    /** Resolves the package currently selected by the user/default-engine policy. */
    internal fun resolvedTtsEnginePackage(): String? =
        ttsEngineResolver.preferredEnginePackage(
            engines = ttsEngineChoice().engines,
            defaultPackage = ttsEngineChoice().defaultPackage,
            selectedOverride = ttsEnginePreferences.selectedEngine(),
        )

    /** Saves a voice for the active engine and safely swaps in a newly configured handle. */
    internal fun selectTtsVoice(voice: TtsVoiceKey?) {
        val enginePackage = resolvedTtsEnginePackage() ?: return
        if (voice != null && voice.enginePackage != enginePackage) return
        host.mutationsScope.launch {
            ttsVoicePreferences.setSelectedVoice(enginePackage, voice)
            selectTtsEngineLocked(enginePackage)
        }
    }

    fun selectTtsEngine(enginePackage: String) {
        host.mutationsScope.launch {
            selectTtsEngineLocked(enginePackage)
        }
    }

    internal suspend fun selectTtsEngineLocked(enginePackage: String) {
        ttsRefreshMutex.withLock {
            val current =
                TtsEngineSelectionSnapshot(
                    resolution = ttsResolution,
                    selectedOverride = ttsEnginePreferences.selectedEngine(),
                )
            val candidate = resolveTtsOnDispatcher { ttsEngineResolver.resolve(enginePackage) }
            when (val outcome = adoptTtsEngineSelection(current, candidate, enginePackage)) {
                is TtsEngineSelectionResult.Adopted -> {
                    ttsEnginePreferences.setSelectedEngine(outcome.selectedOverride)
                    publishTtsResolution(outcome.resolution)
                    outcome.releasedHandles.forEach { handle -> runCatching { handle.release() } }
                }
                is TtsEngineSelectionResult.Retained -> {
                    withContext(Dispatchers.IO) {
                        candidate.handle?.let { handle -> runCatching { handle.release() } }
                    }
                }
            }
        }
    }

    /** Discovers a connection, keeping a healthy same-package handle, and its speech, when its voice report matches. */
    suspend fun refreshTtsAvailability(onlyIfUnresolved: Boolean = false) =
        ttsRefreshMutex.withLock {
            if (onlyIfUnresolved && ttsDiscoveryComplete && !ttsLanguageRecheckPending) return@withLock
            val previousHandle = ttsResolution?.handle
            val candidateHandles = mutableListOf<TtsEngineHandle>()
            var adoptedHandle: TtsEngineHandle? = null
            var replacementPublished = false
            try {
                val (replacement, choiceRequired) = resolveReplacement(candidateHandles)
                val previousRouteIsCurrent =
                    previousHandle != null && withContext(Dispatchers.IO) { previousHandle.providerRouteIsCurrent() }
                val recheckFailed = languageRecheckFailed(replacement, choiceRequired)
                if (recheckFailed && previousRouteIsCurrent) return@withLock
                ttsLanguageRecheckPending = recheckFailed
                val published =
                    when {
                        previousRouteIsCurrent && keepsPreviousHandle(previousHandle, replacement) ->
                            replacement.copy(handle = previousHandle)
                        else -> replacement
                    }
                adoptedHandle = published.handle
                publishTtsResolution(published)
                replacementPublished = true
            } finally {
                candidateHandles
                    .filter { it !== adoptedHandle }
                    .forEach { handle -> runCatching { handle.release() } }
                if (replacementPublished && previousHandle !== adoptedHandle) {
                    runCatching { previousHandle?.release() }
                }
            }
        }

    private suspend fun resolveReplacement(handles: MutableList<TtsEngineHandle>): Pair<TtsResolutionResult, Boolean> {
        val bootstrap = resolveTtsOnDispatcher { ttsEngineResolver.resolve(enginePackage = null) }
        bootstrap.handle?.let(handles::add)
        val preferredPackage =
            ttsEngineResolver.preferredEnginePackage(
                engines = bootstrap.engines,
                defaultPackage = bootstrap.defaultEnginePackage,
                selectedOverride = ttsEnginePreferences.selectedEngine(),
            )
        val replacement =
            when {
                preferredPackage == null -> bootstrap.copy(handle = null)
                preferredPackage == bootstrap.handle?.enginePackage -> bootstrap
                else -> {
                    val selected = resolveTtsOnDispatcher { ttsEngineResolver.resolve(preferredPackage) }
                    selected.handle?.let(handles::add)
                    if (selected.handle?.enginePackage == preferredPackage) {
                        selected
                    } else {
                        bootstrap.copy(handle = null)
                    }
                }
            }
        return replacement to (preferredPackage == null && bootstrap.hasUsableEngine)
    }

    /**
     * Whether a refresh keeps [previous], and its speech, in place of [candidate]'s connection: the same engine,
     * healthy, and the same voice report.
     */
    private fun keepsPreviousHandle(
        previous: TtsEngineHandle?,
        candidate: TtsResolutionResult,
    ): Boolean {
        if (previous == null || previous.connectionHealth.stalled) return false
        return previous.enginePackage == candidate.handle?.enginePackage &&
            ttsResolution?.languageWithoutVoice == candidate.languageWithoutVoice
    }
}
