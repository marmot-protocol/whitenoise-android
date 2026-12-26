@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.medialibrary

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.VoicePlaybackController
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.media.EphemeralPlaybackStore
import dev.ipf.whitenoise.android.media.isEphemeralPlaybackFileName
import dev.ipf.whitenoise.android.state.AttachmentTransferCancelledByUserException
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.automaticAttachmentDownloadSuppressed
import dev.ipf.whitenoise.android.state.automaticMediaBlockedFor
import dev.ipf.whitenoise.android.state.presentFailure
import dev.ipf.whitenoise.android.state.retryAttachmentTransfer
import dev.ipf.whitenoise.android.state.voicePlaybackSource
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.common.pressFeedbackInsideClip
import dev.ipf.whitenoise.android.ui.common.rememberGroupTitleCopy
import dev.ipf.whitenoise.android.ui.conversation.media.RetireEphemeralPlaybackFileOnDispose
import dev.ipf.whitenoise.android.ui.conversation.media.TileTransfer
import dev.ipf.whitenoise.android.ui.conversation.media.TileTransferGlyph
import dev.ipf.whitenoise.android.ui.conversation.media.materializeVoiceAttachment
import dev.ipf.whitenoise.android.ui.conversation.media.rememberTileTransfer
import dev.ipf.whitenoise.android.ui.conversation.media.tileTransferDescription
import dev.ipf.whitenoise.android.ui.conversation.media.validatedAttachmentCacheFile
import dev.ipf.whitenoise.android.ui.conversation.media.voicePlaybackKey
import dev.ipf.whitenoise.android.ui.icons.Icons
import dev.ipf.whitenoise.android.ui.icons.filled.ArrowDownward
import dev.ipf.whitenoise.android.ui.theme.amoledSurfaceBorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.ZoneId

/** Voice tab of the library. */
@Composable
internal fun VoiceLibraryTab(
    tiles: SharedMediaTiles,
    listState: androidx.compose.foundation.lazy.LazyListState,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    onJumpToMessage: (String) -> Unit,
) {
    MonthSectionedColumn(
        sections = tiles.voiceSections,
        listState = listState,
        emptyLabel = stringResource(R.string.shared_media_empty_voice),
        keyOf = { "${it.messageIdHex}#${it.attachmentIndex}" },
        messageIdOf = { it.messageIdHex },
        onJumpToMessage = onJumpToMessage,
    ) { row, zone ->
        VoiceLibraryRow(
            row = row,
            controller = controller,
            appState = appState,
            onJumpToMessage = onJumpToMessage,
            zone = zone,
        )
    }
}

/**
 * The Shared media voice control's glyph: progress while loading, Download until the clip is on the device, then Play
 * or Pause, so the control never announces an action its tap does not perform.
 */
@Composable
@Suppress("FunctionNaming") // Jetpack Compose functions use UpperCamelCase.
private fun VoiceLibraryActionIcon(
    loading: Boolean,
    playable: Boolean,
    playing: Boolean,
    transfer: TileTransfer? = null,
) {
    Box(contentAlignment = Alignment.Center) {
        if (transfer != null && transfer.visible && !playable) {
            TileTransferGlyph(
                transfer = transfer,
                ringSize = 40.dp,
                color = MaterialTheme.colorScheme.onSurface,
                glyphSize = 20.dp,
            )
        } else if (loading) {
            CircularProgressIndicator(
                modifier = Modifier.size(20.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.onSurface,
            )
        } else if (!playable) {
            Icon(
                imageVector = Icons.Default.ArrowDownward,
                contentDescription = stringResource(R.string.media_tap_to_download),
                tint = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(24.dp),
            )
        } else {
            Icon(
                painter = painterResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play_arrow),
                contentDescription =
                    stringResource(
                        if (playing) R.string.voice_message_pause else R.string.voice_message_play,
                    ),
                tint = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(24.dp),
            )
        }
    }
}

/**
 * Whether a Shared media clip is on the device, or null until the cache probe answers. The reader's own clip still
 * held in memory for its upload counts at once, as it does for a file row.
 */
@Composable
private fun rememberLibraryClipOnDevice(
    controller: ConversationController,
    row: SharedMediaRow,
    pillKey: String,
): Boolean? {
    val retainedOwnClip =
        remember(pillKey, row.mine) {
            row.mine &&
                controller
                    .pendingAttachmentsList(row.messageIdHex)
                    .getOrNull(row.attachmentIndex)
                    ?.inMemoryBytes != null
        }
    val onDevice by produceState<Boolean?>(initialValue = true.takeIf { retainedOwnClip }, pillKey, retainedOwnClip) {
        value = retainedOwnClip || controller.hasCachedAttachmentAfterHydration(row.messageIdHex, row.attachmentIndex)
    }
    return onDevice
}

/**
 * Checks a Shared media clip at tap time, off the main thread. Returns the file the cache still holds, or null once
 * it was evicted, and whether the clip is on the device: an evicted file also outdates the earlier cache probe, so
 * that probe counts only while nothing had been loaded yet.
 */
private suspend fun libraryClipAtTap(
    controller: ConversationController,
    row: SharedMediaRow,
    loaded: java.io.File?,
    probedOnDevice: Boolean,
): Pair<java.io.File?, Boolean> {
    val current =
        loaded?.let { file ->
            if (isEphemeralPlaybackFileName(file.name) && !EphemeralPlaybackStore.isTrackedFile(file)) {
                null
            } else {
                withContext(Dispatchers.IO) { validatedAttachmentCacheFile(file) }
            }
        }
    val onDevice =
        when {
            current != null -> true
            loaded == null -> probedOnDevice
            else ->
                (
                    row.mine &&
                        controller
                            .pendingAttachmentsList(row.messageIdHex)
                            .getOrNull(row.attachmentIndex)
                            ?.inMemoryBytes != null
                ) ||
                    controller.hasCachedAttachmentAfterHydration(row.messageIdHex, row.attachmentIndex)
        }
    return current to onDevice
}

/** One voice row with playback, dated in [zone]. */
@Composable
@Suppress("LongMethod")
internal fun VoiceLibraryRow(
    row: SharedMediaRow,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    onJumpToMessage: (String) -> Unit,
    zone: ZoneId = rememberSharedMediaZone(),
) {
    val playbackTitleCopy = rememberGroupTitleCopy()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val pillKey = voicePlaybackKey(row.messageIdHex, row.attachmentIndex, row.reference.sourceEpoch)
    val localFileState = remember(pillKey) { mutableStateOf<java.io.File?>(null) }
    var localFile by localFileState
    RetireEphemeralPlaybackFileOnDispose(localFileState)
    var loading by remember(pillKey) { mutableStateOf(false) }
    // The control stays hidden and inert until the cache probe answers, so a cached clip never flashes Download; it
    // then offers Download until the clip is local, and Play after.
    val onDevice = rememberLibraryClipOnDevice(controller, row, pillKey)
    val playable = onDevice == true || localFile != null
    val actionReady = onDevice != null || localFile != null
    val cancelledByReader = controller.automaticAttachmentDownloadSuppressed(row.messageIdHex, row.attachmentIndex)
    val transfer =
        rememberTileTransfer(
            controller = controller,
            messageIdHex = row.messageIdHex,
            attachmentIndex = row.attachmentIndex,
            reference = row.reference,
            mine = row.mine,
            suppressed = cancelledByReader,
            observeNative = loading,
        )
    val transferCancelLabel = stringResource(R.string.media_cancel_download)
    val transferDescription = if (transfer.visible && !playable) tileTransferDescription(transfer) else null

    val isPlayingThis by remember(pillKey) {
        VoicePlaybackController.state
            .map { playback -> playback.key == pillKey && playback.isPlaying }
            .distinctUntilChanged()
    }.collectAsState(false)
    val recordedAtLabel = rememberRelativeTimestamp(row.recordedAt, zone)

    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .then(rememberMediaLibraryRowSurface())
                .clip(MaterialTheme.shapes.large)
                .background(MaterialTheme.colorScheme.surfaceContainer)
                .amoledSurfaceBorder(MaterialTheme.shapes.large)
                .clickable { onJumpToMessage(row.messageIdHex) }
                .padding(8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        VoiceLibraryActionButton(
            actionReady = actionReady,
            loading = loading,
            playable = playable,
            isPlayingThis = isPlayingThis,
            transfer = transfer,
            transferCancelLabel = transferCancelLabel,
            transferDescription = transferDescription,
            onClick = {
                handleVoiceLibraryAction(
                    playable = playable,
                    isPlayingThis = isPlayingThis,
                    transfer = transfer,
                    controller = controller,
                    row = row,
                    onStartLoadOrPlay = startLoadOrPlay@{
                        // The first tap marks loading before it suspends, so a tap that lands before the button
                        // recomposes as disabled is ignored.
                        if (loading) return@startLoadOrPlay
                        // Undispatched, so loading is marked within this tap.
                        scope.launch(start = CoroutineStart.UNDISPATCHED) {
                            val nextFile =
                                loadOrPlayVoiceLibraryClip(
                                    context = context,
                                    controller = controller,
                                    appState = appState,
                                    row = row,
                                    pillKey = pillKey,
                                    playbackTitleCopy = playbackTitleCopy,
                                    currentFile = localFile,
                                    probedOnDevice = onDevice == true,
                                    onLoadingChanged = { loading = it },
                                )
                            if (nextFile != null) localFile = nextFile
                        }
                    },
                )
            },
        )
        SenderAvatar(sender = row.sender, controller = controller, appState = appState)
        Column(modifier = Modifier.weight(1f)) {
            EmojiLabel(
                appState.displayName(row.sender),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            // Voice duration isn't carried on the imeta reference and probing it
            // requires decoding the clip, which would force an auto-download
            // here; the send timestamp stands in until playback materializes the
            // file. follow-up: surface duration once the file is local.
            Text(
                recordedAtLabel,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
@Suppress("LongParameterList")
private fun VoiceLibraryActionButton(
    actionReady: Boolean,
    loading: Boolean,
    playable: Boolean,
    isPlayingThis: Boolean,
    transfer: TileTransfer,
    transferCancelLabel: String,
    transferDescription: String?,
    onClick: () -> Unit,
) {
    // Play/pause control. Reuses the process-wide VoicePlaybackController so
    // starting a clip here pauses any clip playing elsewhere (single
    // playback). The tap target is isolated from the row's jump-to-message
    // click so the two affordances don't collide.
    val playPress = remember { MutableInteractionSource() }
    val semanticsModifier =
        if (transferDescription != null) {
            Modifier.semantics(mergeDescendants = true) { contentDescription = transferDescription }
        } else {
            Modifier
        }
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = CircleShape,
        modifier =
            Modifier
                .size(48.dp)
                .then(semanticsModifier)
                // The highlight is drawn inside the Surface's circle, not on the square around it.
                .clickable(
                    interactionSource = playPress,
                    indication = null,
                    enabled = actionReady && (!loading || transfer.active) && !transfer.cancelling,
                    onClickLabel = transferCancelLabel.takeIf { !playable && transfer.active },
                    onClick = onClick,
                ),
    ) {
        Box(Modifier.pressFeedbackInsideClip(playPress), propagateMinConstraints = true) {
            if (actionReady) {
                VoiceLibraryActionIcon(
                    loading = loading,
                    playable = playable,
                    playing = isPlayingThis,
                    transfer = transfer,
                )
            }
        }
    }
}

/**
 * Routes a Shared media voice button tap: cancels an active download, pauses playing audio, routes a cancelled,
 * failed, or locally removed transfer through deliberate retry, or starts loading/playing an available clip.
 */
@Suppress("LongParameterList")
private fun handleVoiceLibraryAction(
    playable: Boolean,
    isPlayingThis: Boolean,
    transfer: TileTransfer,
    controller: ConversationController,
    row: SharedMediaRow,
    onStartLoadOrPlay: () -> Unit,
) {
    when {
        !playable && transfer.active -> transfer.onCancel()
        isPlayingThis -> VoicePlaybackController.pause()
        !playable && (transfer.needsDeliberateRetry || transfer.suppressed) ->
            controller.retryAttachmentTransfer(
                messageIdHex = row.messageIdHex,
                attachmentIndex = row.attachmentIndex,
                onAccepted = onStartLoadOrPlay,
                onFailure = {},
            )
        else -> onStartLoadOrPlay()
    }
}

/**
 * Materializes a voice clip on first tap (never auto-playing) or plays an already-local clip on subsequent taps.
 * Returns the latest validated local file, or null if loading failed or was cancelled.
 */
@Suppress("LongParameterList")
private suspend fun loadOrPlayVoiceLibraryClip(
    context: android.content.Context,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    row: SharedMediaRow,
    pillKey: String,
    playbackTitleCopy: dev.ipf.whitenoise.android.core.GroupTitleCopy,
    currentFile: java.io.File?,
    probedOnDevice: Boolean,
    onLoadingChanged: (Boolean) -> Unit,
): java.io.File? {
    // Loading covers the cache check too, so a second tap on an evicted clip cannot start a second load.
    onLoadingChanged(true)
    var downloaded = false
    val file =
        try {
            val (current, onDevice) = libraryClipAtTap(controller, row, currentFile, probedOnDevice)
            downloaded = onDevice
            current ?: runCatching {
                materializeVoiceAttachment(
                    context = context,
                    controller = controller,
                    messageIdHex = row.messageIdHex,
                    attachmentIndex = row.attachmentIndex,
                    reference = row.reference,
                    mine = row.mine,
                )
            }.onFailure { error ->
                if (error is CancellationException) {
                    currentCoroutineContext().ensureActive()
                    val cancelledByUser =
                        generateSequence<Throwable>(error) { it.cause }
                            .any { it is AttachmentTransferCancelledByUserException }
                    if (!cancelledByUser) throw error
                } else {
                    appState.presentFailure(
                        R.string.shared_media_voice_failed,
                        "MEDIA_LIBRARY_VOICE_LOAD",
                        error,
                    )
                }
            }.getOrNull()
        } finally {
            onLoadingChanged(false)
        }
    if (file != null && downloaded) {
        val source = controller.voicePlaybackSource(appState, row.messageIdHex, playbackTitleCopy)
        if (source != null) {
            VoicePlaybackController.play(pillKey, file, source = source)
        } else {
            EphemeralPlaybackStore.retireIfTracked(file)
        }
    }
    return file
}

/**
 * Displays a media sender through the active viewer's local contact-picture choice, which is all that shows until the
 * chat's invite is accepted (#6279).
 */
@Composable
private fun SenderAvatar(
    sender: String,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
) {
    Avatar(
        title = appState.displayName(sender),
        seed = sender,
        size = 36.dp,
        pictureUrl = appState.contactAvatarSource(sender),
        pictureDomain = AvatarImageLoader.publicProfiles(),
        followedAccount = sender,
        allowRemoteFetch = !controller.automaticMediaBlockedFor(sender),
    )
}
