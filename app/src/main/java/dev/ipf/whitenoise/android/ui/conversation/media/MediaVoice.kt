package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.key
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.VoicePlaybackController
import dev.ipf.whitenoise.android.audio.VoicePlaybackController.PlaybackStartResult
import dev.ipf.whitenoise.android.audio.VoicePlaybackSource
import dev.ipf.whitenoise.android.media.AttachmentCachePublication
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.EphemeralPlaybackSlot
import dev.ipf.whitenoise.android.media.EphemeralPlaybackStore
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.state.AttachmentDownloadPriority
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.KeyedMutexPool
import dev.ipf.whitenoise.android.state.MediaAutoDownloadType
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.automaticAttachmentDownloadSuppressed
import dev.ipf.whitenoise.android.state.downloadAttachmentSource
import dev.ipf.whitenoise.android.state.evictCachedAttachment
import dev.ipf.whitenoise.android.state.readerDownloadParkedForStorage
import dev.ipf.whitenoise.android.state.recordReaderParkedDownload
import dev.ipf.whitenoise.android.state.retryAttachmentTransfer
import dev.ipf.whitenoise.android.state.voicePlaybackSource
import dev.ipf.whitenoise.android.ui.common.rememberGroupTitleCopy
import dev.ipf.whitenoise.android.ui.common.shapedPressFeedback
import dev.ipf.whitenoise.android.ui.common.shapedTouchTarget
import dev.ipf.whitenoise.android.ui.conversation.composer.VoiceSendingIndicator
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMediaTileShape
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMessageMetrics
import dev.ipf.whitenoise.android.ui.theme.isAmoledSurfaceTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

private val voiceMaterializations = SingleFlight<VoiceMaterializationFlightKey, EphemeralMaterializationResult>()

/** Serializes stable cache publication across owner-scoped presentation flights. */
private val voiceMaterializationPathLocks = KeyedMutexPool()

/** Keeps in-flight source work isolated to the controller that authorized it. */
private class VoiceMaterializationFlightKey(
    private val filePath: String,
    private val presentationOwner: Any?,
) {
    override fun equals(other: Any?): Boolean =
        other is VoiceMaterializationFlightKey &&
            filePath == other.filePath &&
            presentationOwner == other.presentationOwner

    override fun hashCode(): Int = 31 * filePath.hashCode() + presentationOwner.hashCode()
}

/** Referential screen owner plus its account/runtime generations. */
private class VoicePresentationOwnerKey(
    private val controller: ConversationController,
    private val appState: WhiteNoiseAppState,
    private val accountRef: String?,
    private val runtimeGeneration: Int,
) {
    override fun equals(other: Any?): Boolean =
        other is VoicePresentationOwnerKey &&
            controller === other.controller &&
            appState === other.appState &&
            accountRef == other.accountRef &&
            runtimeGeneration == other.runtimeGeneration

    override fun hashCode(): Int {
        var result = System.identityHashCode(controller)
        result = 31 * result + System.identityHashCode(appState)
        result = 31 * result + accountRef.hashCode()
        return 31 * result + runtimeGeneration
    }
}

/** Stable identity for one voice attachment within an owner-keyed Compose subtree. */
internal data class VoicePresentationAttachmentKey(
    val messageIdHex: String,
    val attachmentIndex: Int,
    val sourceEpoch: ULong,
)

/** Captures one exact controller/app/account/runtime generation for state and source ownership. */
private fun voicePresentationOwnerKey(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    accountRef: String?,
    runtimeGeneration: Int,
): Any = VoicePresentationOwnerKey(controller, appState, accountRef, runtimeGeneration)

/** Remembers the exact presentation owner that must bound one voice row subtree. */
@Composable
internal fun rememberVoicePresentationOwner(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
): Any {
    val accountRef = controller.boundAccountRef
    val runtimeGeneration = appState.runtimeGeneration
    return remember(controller, appState, accountRef, runtimeGeneration) {
        voicePresentationOwnerKey(
            controller = controller,
            appState = appState,
            accountRef = accountRef,
            runtimeGeneration = runtimeGeneration,
        )
    }
}

/** Inputs needed to materialize one voice attachment for presentation. */
internal data class VoiceAttachmentMaterializationRequest(
    val context: Context,
    val controller: ConversationController,
    val presentationOwner: Any,
    val messageIdHex: String,
    val attachmentIndex: Int,
    val reference: MediaAttachmentReferenceFfi,
    val mine: Boolean,
    val priority: AttachmentDownloadPriority,
)

/** External file, codec, and platform-playback boundary used by voice-note presentation. */
internal interface VoiceAttachmentPresentationRuntime {
    /** Process-wide playback state observed by voice rows. */
    val playbackState: kotlinx.coroutines.flow.StateFlow<VoicePlaybackController.PlaybackState>

    /** Playback failures that require a corrupt cache entry to be invalidated. */
    val playbackFailures: kotlinx.coroutines.flow.SharedFlow<VoicePlaybackController.PlaybackFailure>

    /** Resolves or publishes the stable local file for one attachment. */
    suspend fun materialize(request: VoiceAttachmentMaterializationRequest): java.io.File

    /** Probes the playable duration of [file] in milliseconds. */
    suspend fun durationMs(file: java.io.File): Int

    /** Starts or resumes the keyed voice clip. */
    suspend fun play(
        key: String,
        file: java.io.File,
        ownerKey: String,
        source: VoicePlaybackSource,
    ): VoicePlaybackController.PlaybackStartResult

    /** Pauses the active voice clip. */
    fun pause()

    /** Seeks the keyed voice clip to [positionMs]. */
    fun seekTo(
        key: String,
        positionMs: Int,
    )

    /** Advances the process-wide voice speed preference. */
    fun cycleSpeed()
}

private object DefaultVoiceAttachmentPresentationRuntime : VoiceAttachmentPresentationRuntime {
    override val playbackState = VoicePlaybackController.state
    override val playbackFailures = VoicePlaybackController.failures

    /** Materializes the voice attachment through the shared attachment cache. */
    override suspend fun materialize(request: VoiceAttachmentMaterializationRequest): java.io.File =
        materializeVoiceAttachment(
            context = request.context,
            controller = request.controller,
            messageIdHex = request.messageIdHex,
            attachmentIndex = request.attachmentIndex,
            reference = request.reference,
            mine = request.mine,
            priority = request.priority,
            materializationOwner = request.presentationOwner,
        )

    override suspend fun durationMs(file: java.io.File): Int = VoicePlaybackController.probeDuration(file)

    /** Starts platform playback with the captured attachment source and presentation owner kept together. */
    override suspend fun play(
        key: String,
        file: java.io.File,
        ownerKey: String,
        source: VoicePlaybackSource,
    ): VoicePlaybackController.PlaybackStartResult = VoicePlaybackController.play(key, file, ownerKey, source)

    override fun pause() {
        VoicePlaybackController.pause()
    }

    override fun seekTo(
        key: String,
        positionMs: Int,
    ) {
        VoicePlaybackController.seekTo(key, positionMs)
    }

    override fun cycleSpeed() {
        VoicePlaybackController.cycleSpeed()
    }
}

/** Test-injectable external-work boundary; production always uses the default runtime. */
internal val LocalVoiceAttachmentPresentationRuntime =
    staticCompositionLocalOf<VoiceAttachmentPresentationRuntime> { DefaultVoiceAttachmentPresentationRuntime }

internal fun voicePlaybackKey(
    messageIdHex: String,
    attachmentIndex: Int,
    sourceEpoch: ULong,
): String = AttachmentCachePublication.attachmentKey(messageIdHex, attachmentIndex, sourceEpoch)

/**
 * Renders one stable-size voice attachment row whose download and playback
 * state changes must not alter its outer lazy-list geometry.
 */
@Composable
internal fun MediaVoiceBubble(
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    presentationOwner: Any,
    mine: Boolean,
    focusPlaybackMessage: Boolean = true,
    onLongPress: () -> Unit = {},
    audioTranscription: AudioTranscriptionToggleState? = null,
    sending: Boolean = false,
    completedTranscriptInFooter: Boolean = false,
    sender: String? = null,
) {
    val playbackTitleCopy = rememberGroupTitleCopy()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val presentationRuntime = LocalVoiceAttachmentPresentationRuntime.current
    val epoch = reference.sourceEpoch
    val pillKey = voicePlaybackKey(messageIdHex, attachmentIndex, epoch)

    val cachedVoice = rememberCachedVoiceAttachmentFileState(context, messageIdHex, attachmentIndex, reference)
    var localFile by cachedVoice.file
    val retained =
        rememberLocalAttachmentAvailability(
            controller,
            messageIdHex,
            attachmentIndex,
            Triple(pillKey, epoch, reference.mediaType),
        )
    val cachedPlaintextOnEntry by retained
    val retainedPlaintextOnEntry =
        mine && controller.pendingAttachmentsList(messageIdHex).getOrNull(attachmentIndex)?.inMemoryBytes != null
    var totalDurationMs by remember(pillKey, epoch) { mutableIntStateOf(0) }
    var loading by remember(pillKey, epoch) { mutableStateOf(false) }
    var failed by remember(pillKey, epoch) { mutableStateOf(false) }
    var storageFailed by remember(pillKey, epoch) { mutableStateOf(false) }

    /** Fails this attachment, saying "Not enough storage" only when [cause] is a storage park. */
    fun markFailed(cause: Throwable? = null) {
        storageFailed = cause.parksForStorage()
        failed = true
    }
    // Auto-download gate (#407): retained/cached own clips always materialize;
    // a cache-missing own clip waits during an explicit backlog pause. Incoming
    // clips honor the Audio matrix row unless the attachment is already local.
    // A cached voice file or controller plaintext
    // cache means re-entering the chat should start at Play instead of showing
    // a fake Download affordance. Policy can grant an idle intent but cannot
    // revoke accepted work; a tap promotes the intent so manual fetch/playback
    // remains available even when auto-download is off.
    val automaticDownloadsPaused = controller.automaticEncryptedAttachmentDownloadsPaused(sender, messageIdHex)
    // The reader's Cancel is persisted per attachment, so policy cannot restart what they stopped.
    val cancelledByReader = controller.automaticAttachmentDownloadSuppressed(messageIdHex, attachmentIndex)
    val policyAllowsMaterialization =
        shouldStartVoiceAttachmentDownload(
            mine = mine,
            audioAutoDownload = appState.shouldAutoDownloadMedia(MediaAutoDownloadType.Audio) && !cancelledByReader,
            automaticDownloadsPaused = automaticDownloadsPaused,
            hasCachedAttachment = cachedPlaintextOnEntry,
            hasCachedFile = localFile != null,
            hasRetainedPlaintext = retainedPlaintextOnEntry,
        )
    val materializationIntentState =
        rememberAttachmentMaterializationIntent(
            identity = "$messageIdHex#$attachmentIndex",
            policyAllowsMaterialization = policyAllowsMaterialization,
        )
    var materializationIntent by materializationIntentState
    val startDownload = materializationIntent.shouldMaterialize
    restoreParkedDownloadOnEntry(
        identity = Triple(controller, messageIdHex, attachmentIndex),
        enabled = !mine && !startDownload && !cancelledByReader,
        parkedByReader = failed && storageFailed && materializationIntent.readerRequested,
        recordParkedByReader = { controller.recordReaderParkedDownload(messageIdHex, attachmentIndex) },
        readerParkHeld = { controller.readerDownloadParkedForStorage(messageIdHex, attachmentIndex) },
    ) {
        materializationIntent = materializationIntent.afterParkedDownloadFound()
    }
    val hasLocal = localFile != null || cachedPlaintextOnEntry || retainedPlaintextOnEntry
    val probesReady = cachedVoice.resolved.value && retained.resolved.value
    val idleRemote = isIdleRemoteAttachment(startDownload, probesReady, hasLocal)
    val transfer =
        rememberVoiceTileTransfer(
            controller,
            messageIdHex,
            attachmentIndex,
            reference,
            mine,
            cancelledByReader,
            startDownload,
            idleRemote,
        )
    var reloadToken by remember(pillKey, epoch) { mutableIntStateOf(0) }
    storageReadmissionEffect(controller, messageIdHex, attachmentIndex, parked = failed && storageFailed) {
        failed = false
        storageFailed = false
        reloadToken++
    }

    val playback by remember(pillKey, presentationRuntime) {
        presentationRuntime.playbackState
            .map { state -> state.takeIf { it.key == pillKey } }
            .distinctUntilChanged()
    }.collectAsState(null)
    val isPlayingThis = playback?.isPlaying == true
    val isPausedThis = playback?.let { !it.isPlaying && it.positionMs > 0 } == true
    val activeDurationMs =
        playback?.durationMs?.takeIf { it > 0 } ?: totalDurationMs
    val activePositionMs = playback?.positionMs ?: 0
    val progressFraction =
        if (activeDurationMs > 0) {
            (activePositionMs.toFloat() / activeDurationMs.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }

    /** Drops a corrupt cached voice file so the next play re-downloads it. */
    suspend fun clearBadVoiceCache(reason: String) {
        Log.w("MediaVoiceBubble", "voice_cache_cleared reason=${reason.replace(' ', '_')}")
        clearVoiceAttachmentCacheAfterPlaybackFailure(context, controller, messageIdHex, attachmentIndex, reference)
        localFile = null
        totalDurationMs = 0
        markFailed()
        materializationIntent =
            AttachmentMaterializationIntent.Idle.withPolicyAllowed(
                shouldStartVoiceAttachmentDownload(
                    mine = mine,
                    audioAutoDownload = appState.shouldAutoDownloadMedia(MediaAutoDownloadType.Audio),
                    automaticDownloadsPaused = automaticDownloadsPaused,
                    hasCachedAttachment = false,
                    hasCachedFile = false,
                    hasRetainedPlaintext = retainedPlaintextOnEntry,
                ),
            )
    }

    val materializationRequest =
        VoiceAttachmentMaterializationRequest(
            context = context,
            controller = controller,
            presentationOwner = presentationOwner,
            messageIdHex = messageIdHex,
            attachmentIndex = attachmentIndex,
            reference = reference,
            mine = mine,
            priority = AttachmentDownloadPriority.Interactive,
        )

    /** Plays a materialized voice file after validating it, re-materializing retained local clips when retired. */
    suspend fun playReadyVoice(file: java.io.File) {
        playOrRevalidateVoiceFile(
            file = file,
            request = materializationRequest,
            runtime = presentationRuntime,
            retainedPlaintextOnEntry = retainedPlaintextOnEntry,
            validate = { validatedAttachmentCacheFile(file) },
            onMissing = {
                localFile = null
                totalDurationMs = 0
                reloadToken++
                controller.requestAttachmentDownload(messageIdHex, attachmentIndex)
            },
            onPlay = { playable ->
                localFile = playable
                val source =
                    controller.voicePlaybackSource(appState, messageIdHex, playbackTitleCopy, focusPlaybackMessage)
                        ?: return@playOrRevalidateVoiceFile
                val result = presentationRuntime.play(pillKey, playable, controller.group.groupIdHex, source)
                if (shouldInvalidateVoiceAttachmentCache(result)) clearBadVoiceCache("playback start failed")
            },
        )
    }

    LaunchedEffect(pillKey, epoch, reference.mediaType, presentationRuntime) {
        presentationRuntime.playbackFailures.collect { failure ->
            if (failure.key == pillKey && failure.invalidatesCache) {
                clearBadVoiceCache("playback error")
            }
        }
    }

    voiceAutoMaterializationEffect(
        pillKey = pillKey,
        epoch = epoch,
        localFileState = cachedVoice.file,
        intentState = materializationIntentState,
        reloadToken = reloadToken,
        runtime = presentationRuntime,
        request = materializationRequest,
        retainedPlaintextOnEntry = retainedPlaintextOnEntry,
        onLoadingChanged = { loading = it },
        onSucceeded = { failed = false },
        onFailed = { cause ->
            Log.w("MediaVoiceBubble", "voice_auto_materialize_failed")
            markFailed(cause)
        },
    )

    // A tapped download completes in place and never starts playback; the play button plays it afterwards.
    persistedAttachmentDownloadEffect(
        messageIdHex = messageIdHex,
        attachmentIndex = attachmentIndex,
        sourceEpoch = epoch,
        controller = controller,
        appState = appState,
        isReady = { localFile != null },
        ensureMaterialization = {
            if (failed) {
                failed = false
                reloadToken++
            }
            materializationIntent = materializationIntent.afterInteractiveRequest()
        },
    )

    // Surface a cached duration as soon as the file is materialized so the
    // bubble shows "0:12" instead of "0:00" before the user taps Play.
    LaunchedEffect(pillKey, epoch, localFile, presentationRuntime) {
        val file = localFile ?: return@LaunchedEffect
        if (totalDurationMs == 0) {
            val probed = presentationRuntime.durationMs(file)
            if (probed > 0) totalDurationMs = probed
        }
    }

    Column {
        VoiceAttachmentContent(
            loading = loading,
            failed = failed,
            storageBlocked = failed && storageFailed,
            startDownload = startDownload,
            localFileAvailable = localFile != null,
            isPlaying = isPlayingThis,
            isPaused = isPausedThis,
            activePositionMs = activePositionMs,
            activeDurationMs = activeDurationMs,
            totalDurationMs = totalDurationMs,
            progressFraction = progressFraction,
            outgoing = mine,
            // The speed pill only makes sense for the clip that owns playback; a
            // seek needs a known duration to turn the track fraction into a position.
            playbackSpeed = playback?.speed?.takeIf { isPlayingThis || isPausedThis },
            onSeek =
                if ((isPlayingThis || isPausedThis) && activeDurationMs > 0) {
                    { fraction -> presentationRuntime.seekTo(pillKey, (fraction * activeDurationMs).toInt()) }
                } else {
                    null
                },
            onCycleSpeed = presentationRuntime::cycleSpeed,
            onLongPress = onLongPress,
            transfer = transfer.takeUnless { localFile != null },
            sending = sending,
            onRetryTransfer = {
                controller.retryAttachmentTransfer(
                    messageIdHex,
                    attachmentIndex,
                    onAccepted = { controller.requestAttachmentDownload(messageIdHex, attachmentIndex) },
                    onFailure = { markFailed(it) },
                )
            },
            onActionClick = {
                when {
                    failed ->
                        controller.retryAttachmentTransfer(
                            messageIdHex,
                            attachmentIndex,
                            onAccepted = { controller.requestAttachmentDownload(messageIdHex, attachmentIndex) },
                            onFailure = { markFailed(it) },
                        )
                    loading || localFile == null ->
                        controller.requestAttachmentDownload(messageIdHex, attachmentIndex)
                    isPlayingThis -> {
                        failed = false
                        presentationRuntime.pause()
                    }
                    else -> {
                        failed = false
                        scope.launch {
                            val readyFile = localFile ?: return@launch
                            playReadyVoice(readyFile)
                        }
                    }
                }
            },
        )
        if (!mine && audioTranscription != null) {
            ReceivedVoiceBubbleTranscription(
                localFile,
                pillKey,
                audioTranscription,
                completedTranscriptInFooter,
                cachedPlaintextOnEntry || retainedPlaintextOnEntry,
                materializationRequest,
                presentationRuntime,
                retainedPlaintextOnEntry,
            )
        }
    }
}

/**
 * Stable voice-row presentation shared by production materialization and the
 * real-device LazyColumn geometry regression.
 */
@Composable
// Compose naming and one stateless layout keep every visual phase geometry-identical.
@Suppress(
    "FunctionNaming", // Jetpack Compose functions use UpperCamelCase.
    "LongMethod",
    "LongParameterList",
)
/**
 * Voice bubble content: the 48dp play target, a progress track that doubles as the seek surface,
 * the time label, and a compact speed pill that appears only while this clip is playing or paused.
 * A visible [transfer] takes over the play target with its ring and Cancel or Retry action, while
 * the time label keeps the clip's time.
 * [onSeek] receives the tapped or dragged track fraction (0..1) and is null when seeking is unavailable.
 */
internal fun VoiceAttachmentContent(
    loading: Boolean,
    failed: Boolean,
    startDownload: Boolean,
    localFileAvailable: Boolean,
    isPlaying: Boolean,
    isPaused: Boolean,
    activePositionMs: Int,
    activeDurationMs: Int,
    totalDurationMs: Int,
    progressFraction: Float,
    outgoing: Boolean,
    onLongPress: () -> Unit,
    onActionClick: () -> Unit,
    transfer: TileTransfer? = null,
    onRetryTransfer: () -> Unit = {},
    playbackSpeed: Float? = null,
    onSeek: ((Float) -> Unit)? = null,
    onCycleSpeed: () -> Unit = {},
    modifier: Modifier = Modifier,
    storageBlocked: Boolean = false,
    sending: Boolean = false,
) {
    val bubbleContent = LocalContentColor.current
    val tinted = outgoing && !isAmoledSurfaceTheme()
    val container =
        if (tinted) bubbleContent.copy(alpha = VOICE_CARD_TINT_ALPHA) else MaterialTheme.colorScheme.surfaceContainer
    val content = if (tinted) bubbleContent else MaterialTheme.colorScheme.onSurface
    val secondaryContent =
        if (tinted) {
            bubbleContent.copy(alpha = VOICE_CARD_SECONDARY_ALPHA)
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        }
    val actionVisual = voiceActionVisual(loading, failed, startDownload, localFileAvailable, isPlaying, storageBlocked)
    val action = voiceAction(transfer?.takeUnless { localFileAvailable }, actionVisual, onActionClick, onRetryTransfer)
    val sendingLabel = stringResource(R.string.sending)
    val actionDescription = if (sending) "${action.description}, $sendingLabel" else action.description
    val timeText = voiceTimeText(isPlaying, isPaused, activePositionMs, activeDurationMs, totalDurationMs)
    val timeStyle = MaterialTheme.typography.labelSmall.copy(textDirection = TextDirection.Ltr)
    val speedStyle = MaterialTheme.typography.labelSmall.copy(textDirection = TextDirection.Ltr)
    val accent = if (tinted) bubbleContent else MaterialTheme.colorScheme.primary
    val trackColor = content.copy(alpha = VOICE_TRACK_ALPHA)
    Surface(
        color = container,
        contentColor = content,
        shape = ConversationMediaTileShape,
        modifier = modifier.width(ConversationMessageMetrics.RichContentCanvasWidth).testTag(VOICE_CARD_TAG),
    ) {
        VoiceAttachmentLayout(
            timeStyle = timeStyle,
            speedStyle = speedStyle,
            modifier = Modifier.padding(VoiceCardPadding),
            action = { slotModifier ->
                val resolvedAction =
                    if (sending) {
                        VoiceAction(actionDescription, action.clickLabel, action.onClick, action.transfer)
                    } else {
                        action
                    }
                VoiceActionCircle(
                    action = resolvedAction,
                    actionVisual = actionVisual,
                    onLongPress = onLongPress,
                    modifier = slotModifier,
                ) {
                    if (sending) VoiceSendingIndicator(46.dp, 2.dp, Modifier.testTag(VOICE_SENDING_RING_TAG), content)
                }
            },
            seekTrack = { slotModifier ->
                VoiceSeekTrack(
                    progressFraction = progressFraction,
                    color = accent,
                    trackColor = trackColor,
                    onSeek = onSeek,
                    positionText = timeText,
                    modifier = slotModifier,
                )
            },
            timeLabel = { slotModifier ->
                Text(
                    text = timeText,
                    style = timeStyle,
                    color = secondaryContent,
                    softWrap = false,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = slotModifier.testTag(VOICE_TIME_TEXT_TAG),
                )
            },
            speedControl =
                playbackSpeed?.let { speed ->
                    { slotModifier ->
                        VoiceSpeedPill(speed, accent, speedStyle, onCycleSpeed, slotModifier)
                    }
                },
        )
    }
}

/** Renders the 48 dp voice action circle with shared shaped press feedback and an optional sending ring overlay. */
@Suppress("FunctionNaming")
@Composable
private fun VoiceActionCircle(
    action: VoiceAction,
    actionVisual: VoiceActionVisual,
    onLongPress: () -> Unit,
    modifier: Modifier = Modifier,
    sendingOverlay: @Composable () -> Unit = {},
) {
    val actionPress = remember { MutableInteractionSource() }
    Box(
        modifier =
            modifier
                .size(48.dp)
                .semantics(mergeDescendants = true) { contentDescription = action.description }
                .shapedTouchTarget(
                    actionPress,
                    role = null,
                    onClickLabel = action.clickLabel,
                    onLongClick = onLongPress,
                    onClick = action.onClick,
                ),
        contentAlignment = Alignment.Center,
    ) {
        sendingOverlay()
        Surface(
            color = voiceActionContainerColor(action, actionVisual),
            contentColor = voiceActionContentColor(action, actionVisual),
            shape = CircleShape,
            modifier = Modifier.size(40.dp),
        ) {
            Box(Modifier.shapedPressFeedback(actionPress, CircleShape), contentAlignment = Alignment.Center) {
                if (action.transfer != null) {
                    TileTransferGlyph(
                        action.transfer,
                        ringSize = 40.dp,
                        color = LocalContentColor.current,
                        glyphSize = 22.dp,
                    )
                } else {
                    VoiceActionGlyph(actionVisual)
                }
            }
        }
    }
}

internal const val VOICE_SEEK_TRACK_TAG = "voice-seek-track"
internal const val VOICE_SENDING_RING_TAG = "voice-sending-ring"

/**
 * The progress bar is the seek surface: the whole 48dp-tall strip accepts a tap or a horizontal drag
 * and reports the pointer's position as a 0..1 fraction. Without [onSeek] it is a plain indicator.
 * While seekable it is also its own screen-reader stop that reads [positionText] and moves with the
 * reader's adjust gestures, so a voice note can be rewound without touch.
 */
@Suppress("FunctionNaming")
@Composable
private fun VoiceSeekTrack(
    progressFraction: Float,
    color: Color,
    trackColor: Color,
    onSeek: ((Float) -> Unit)?,
    positionText: String,
    modifier: Modifier = Modifier,
) {
    var widthPx by remember { mutableFloatStateOf(0f) }
    val currentOnSeek by rememberUpdatedState(onSeek)
    val seekLabel = stringResource(R.string.voice_message_seek)
    val seekSemantics =
        if (onSeek == null) {
            Modifier
        } else {
            Modifier.semantics(mergeDescendants = true) {
                contentDescription = seekLabel
                stateDescription = positionText
                progressBarRangeInfo = ProgressBarRangeInfo(progressFraction, 0f..1f)
                setProgress { target ->
                    currentOnSeek?.invoke(target.coerceIn(0f, 1f))
                    true
                }
            }
        }
    val mirrorRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    Box(
        modifier =
            modifier
                .height(VoiceSeekTargetHeight)
                .then(seekSemantics)
                .onSizeChanged { widthPx = it.width.toFloat() }
                .voiceSeekGesture(enabled = onSeek != null, widthPx = { widthPx }, mirrorRtl = mirrorRtl) { fraction ->
                    currentOnSeek?.invoke(fraction)
                }.testTag(VOICE_SEEK_TRACK_TAG),
        contentAlignment = Alignment.Center,
    ) {
        LinearProgressIndicator(
            progress = { progressFraction },
            modifier = Modifier.fillMaxWidth(),
            color = color,
            trackColor = trackColor,
            drawStopIndicator = {},
        )
    }
}

/** Compact speed action: reads the current multiplier and advances to the next preset on tap. */
@Suppress("FunctionNaming")
@Composable
private fun VoiceSpeedPill(
    currentSpeed: Float,
    accent: Color,
    style: TextStyle,
    onCycleSpeed: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val label = voiceSpeedLabel(currentSpeed)
    val description = stringResource(R.string.voice_message_speed, label)
    Surface(
        onClick = onCycleSpeed,
        color = accent.copy(alpha = VOICE_SPEED_PILL_ALPHA),
        contentColor = accent,
        shape = RoundedCornerShape(VoiceSpeedPillCorner),
        modifier =
            modifier
                .semantics {
                    contentDescription = description
                    role = Role.Button
                }.testTag(VOICE_SPEED_PILL_TAG),
    ) {
        Text(
            text = label,
            style = style,
            softWrap = false,
            maxLines = 1,
            modifier =
                Modifier.padding(
                    horizontal = VoiceSpeedPillHorizontalPadding,
                    vertical = VoiceSpeedPillVerticalPadding,
                ),
        )
    }
}

private const val VOICE_CARD_TINT_ALPHA = 0.12f
private const val VOICE_CARD_SECONDARY_ALPHA = 0.78f
private const val VOICE_TRACK_ALPHA = 0.24f
private const val VOICE_SPEED_PILL_ALPHA = 0.15f
private val VoiceSeekTargetHeight = 48.dp
private val VoiceSpeedPillCorner = 10.dp

/** Formats the fixed-height time label for download, ready, and active playback phases. */
private fun voiceTimeText(
    isPlaying: Boolean,
    isPaused: Boolean,
    activePositionMs: Int,
    activeDurationMs: Int,
    totalDurationMs: Int,
): String =
    when {
        isPlaying || isPaused -> "${formatVoiceTime(activePositionMs)} / ${formatVoiceTime(activeDurationMs)}"
        totalDurationMs > 0 -> formatVoiceTime(totalDurationMs)
        else -> "0:00"
    }

/**
 * Reuse downloaded voice bytes in a stable per-message MediaPlayer file so
 * subsequent plays are instant. Own outgoing sends short-circuit through
 * the still-retained source bytes from the pending-attachments list while
 * the Blossom upload is in flight.
 */
@Suppress("LongParameterList")
internal suspend fun materializeVoiceAttachment(
    context: android.content.Context,
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    mine: Boolean,
    priority: AttachmentDownloadPriority = AttachmentDownloadPriority.Interactive,
    materializationOwner: Any =
        voicePresentationOwnerKey(
            controller = controller,
            appState = controller.appState,
            accountRef = controller.boundAccountRef,
            runtimeGeneration = controller.appState.runtimeGeneration,
        ),
    allowWhileBackgrounded: Boolean = false,
): java.io.File =
    materializeVoiceAttachmentSource(
        context = context,
        messageIdHex = messageIdHex,
        attachmentIndex = attachmentIndex,
        reference = reference,
        materializationOwner = materializationOwner,
        allowWhileBackgrounded = allowWhileBackgrounded,
        resolveSource = {
            val retained =
                if (mine) {
                    controller.pendingAttachmentsList(messageIdHex).getOrNull(attachmentIndex)?.inMemoryBytes
                } else {
                    null
                }
            retained?.let(AttachmentPlaintext::Bytes)
                ?: controller.downloadAttachmentSource(messageIdHex, attachmentIndex, reference, priority)
        },
    )

/**
 * Publishes one closeable voice source into a randomized ephemeral playback file behind a slot-wide recheck.
 * Replacement owners reuse a live file, but resolve independently after a preceding owner fails.
 */
@VisibleForTesting
@Suppress("LongParameterList")
internal suspend fun materializeVoiceAttachmentSource(
    context: android.content.Context,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    materializationOwner: Any? = null,
    allowWhileBackgrounded: Boolean = false,
    expectedStoreBgGen: Long = EphemeralPlaybackStore.currentBackgroundGeneration(),
    expectedPubBgGen: Long = AttachmentCachePublication.currentPlaybackBackgroundGeneration(),
    resolveSource: suspend () -> AttachmentPlaintext,
): java.io.File {
    val slot = voiceEphemeralSlot(context, messageIdHex, attachmentIndex, reference)
    val attachmentKey = AttachmentCachePublication.attachmentKey(messageIdHex, attachmentIndex, reference.sourceEpoch)
    val flightKey = VoiceMaterializationFlightKey(slot.coordinationKey, materializationOwner)
    return withVoiceSlotWaiter(slot) { hasOtherWaiters ->
        val onAbandoned: (EphemeralMaterializationResult) -> Unit = { result ->
            if (!hasOtherWaiters()) retireAbandonedEphemeralMaterialization(result)
        }
        voiceMaterializations
            .run(flightKey, onAbandoned) {
                voiceMaterializationPathLocks.withLock(slot.coordinationKey) {
                    val existing = withContext(Dispatchers.IO) { EphemeralPlaybackStore.lookup(slot) }
                    if (existing != null) {
                        EphemeralMaterializationResult(existing, newlyPublished = false)
                    } else {
                        val published =
                            publishEphemeralPlaybackSource(
                                slot,
                                attachmentKey,
                                reference.ciphertextSha256,
                                "audio/*",
                                expectedStoreBgGen,
                                expectedPubBgGen,
                                allowWhileBackgrounded,
                                resolveSource,
                            )
                        EphemeralMaterializationResult(published, newlyPublished = true)
                    }
                }
            }.file
    }
}

internal fun cachedVoiceAttachmentFile(
    context: android.content.Context,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
): java.io.File? = EphemeralPlaybackStore.lookup(voiceEphemeralSlot(context, messageIdHex, attachmentIndex, reference))

@Composable
private fun rememberCachedVoiceAttachmentFileState(
    context: Context,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
): VoiceCachedFileState {
    val file =
        remember(messageIdHex, attachmentIndex, reference.sourceEpoch, reference.mediaType) {
            mutableStateOf<java.io.File?>(null)
        }
    val resolved =
        remember(messageIdHex, attachmentIndex, reference.sourceEpoch, reference.mediaType) {
            mutableStateOf(false)
        }
    LaunchedEffect(messageIdHex, attachmentIndex, reference.sourceEpoch, reference.mediaType) {
        val loaded =
            withContext(Dispatchers.IO) {
                cachedVoiceAttachmentFile(context, messageIdHex, attachmentIndex, reference)
            }
        if (file.value == null) file.value = loaded
        resolved.value = true
    }
    RetireEphemeralPlaybackFileOnDispose(file)
    return VoiceCachedFileState(file, resolved)
}

internal fun shouldStartVoiceAttachmentDownload(
    mine: Boolean,
    audioAutoDownload: Boolean,
    automaticDownloadsPaused: Boolean = false,
    hasCachedAttachment: Boolean,
    hasCachedFile: Boolean,
    hasRetainedPlaintext: Boolean = false,
): Boolean =
    shouldMaterializeAttachmentAutomatically(
        mine = mine,
        mediaAutoDownloadAllowed = audioAutoDownload,
        automaticDownloadsPaused = automaticDownloadsPaused,
        hasCachedAttachment = hasCachedAttachment,
        hasMaterializedFile = hasCachedFile,
        hasRetainedPlaintext = hasRetainedPlaintext,
    )

internal fun shouldInvalidateVoiceAttachmentCache(playbackResult: PlaybackStartResult): Boolean =
    playbackResult == VoicePlaybackController.PlaybackStartResult.PrepareFailed ||
        playbackResult == VoicePlaybackController.PlaybackStartResult.StartFailed

internal suspend fun clearVoiceAttachmentCacheAfterPlaybackFailure(
    context: android.content.Context,
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
) {
    val attachmentKey =
        AttachmentCachePublication.attachmentKey(
            messageIdHex = messageIdHex,
            attachmentIndex = attachmentIndex,
            sourceEpoch = reference.sourceEpoch,
        )
    val slot = voiceEphemeralSlot(context, messageIdHex, attachmentIndex, reference)
    val cacheFile =
        EphemeralPlaybackStore.detachForInvalidation(slot)
            ?: EphemeralPlaybackStore.allocateFile(context.cacheDir, MediaCacheDirs.VOICE)
    withContext(NonCancellable) {
        AttachmentCachePublication.invalidateAttachmentCache(
            attachmentKey = attachmentKey,
            finalFile = cacheFile,
            evictPlaintext = { controller.evictCachedAttachment(messageIdHex, attachmentIndex) },
        )
    }
}

/** In-memory ephemeral slot for one voice attachment; never serialized into a filename. */
private fun voiceEphemeralSlot(
    context: android.content.Context,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
): EphemeralPlaybackSlot =
    EphemeralPlaybackSlot(
        cacheRoot = context.cacheDir,
        directoryName = MediaCacheDirs.VOICE,
        messageIdHex = messageIdHex,
        attachmentIndex = attachmentIndex,
        sourceEpoch = reference.sourceEpoch,
        ciphertextSha256 = reference.ciphertextSha256,
    )

/** mm:ss formatter; durations cap below an hour for voice notes. */
internal fun formatVoiceTime(ms: Int): String {
    val totalSeconds = (ms / 1000).coerceAtLeast(0)
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return String.format(java.util.Locale.US, "%d:%02d", minutes, seconds)
}

/** Recording-review waveform whose bars double as a seek surface when [onSeek] is provided. */
@Suppress("FunctionNaming")
@Composable
internal fun VoiceWaveform(
    bars: FloatArray,
    progress: Float,
    playedColor: Color,
    remainingColor: Color,
    modifier: Modifier = Modifier,
    onSeek: ((fraction: Float) -> Unit)? = null,
) {
    var widthPx by remember { mutableFloatStateOf(0f) }
    val currentOnSeek by rememberUpdatedState(onSeek)
    val seekModifier =
        Modifier.voiceSeekGesture(enabled = onSeek != null, widthPx = { widthPx }) { fraction ->
            currentOnSeek?.invoke(fraction)
        }
    Canvas(
        modifier =
            modifier
                .then(seekModifier)
                .onSizeChanged { widthPx = it.width.toFloat() },
    ) {
        val barCount = bars.size
        if (barCount == 0) return@Canvas
        val totalWidth = size.width
        val totalHeight = size.height
        val barSlot = totalWidth / barCount
        val barWidth = barSlot * 0.55f
        val cornerRadius =
            androidx.compose.ui.geometry
                .CornerRadius(barWidth / 2f, barWidth / 2f)
        val playedBars = (progress * barCount).toInt()
        for (i in 0 until barCount) {
            val barHeight = totalHeight * bars[i]
            val x = i * barSlot + (barSlot - barWidth) / 2f
            val y = (totalHeight - barHeight) / 2f
            val color = if (i < playedBars) playedColor else remainingColor
            drawRoundRect(
                color = color,
                topLeft =
                    androidx.compose.ui.geometry
                        .Offset(x, y),
                size =
                    androidx.compose.ui.geometry
                        .Size(barWidth, barHeight),
                cornerRadius = cornerRadius,
            )
        }
    }
}
