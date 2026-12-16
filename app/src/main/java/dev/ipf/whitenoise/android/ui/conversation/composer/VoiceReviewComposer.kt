package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.Crossfade
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.updateTransition
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.AudioWaveformExtractor
import dev.ipf.whitenoise.android.audio.VoicePlaybackController
import dev.ipf.whitenoise.android.audio.VoiceRecordingController
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.ui.common.boundedIntrinsicWidth
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.conversation.media.VoiceWaveform
import dev.ipf.whitenoise.android.ui.conversation.media.formatVoiceTime
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** Waveform and time alpha while Send prepares, matching Material's disabled content. */
private const val VOICE_REVIEW_SENDING_ALPHA = 0.38f

/** Settled height threshold for the two-row playback+waveform and review-action layout. */
internal val VoiceReviewTwoRowMinHeight = 96.dp

/** Whether voice review uses its single-row compact layout for [settledAvailableHeight] (or [liveHeight]). */
internal fun voiceReviewUsesCompactLayout(
    liveHeight: Dp,
    settledAvailableHeight: Dp = Dp.Unspecified,
): Boolean {
    val layoutHeight = if (settledAvailableHeight.isSpecified) settledAvailableHeight else liveHeight
    return layoutHeight < VoiceReviewTwoRowMinHeight
}

/** Measures the two-row review layout at >=96dp and clips it bottom-anchored while the pill expands. */
private fun Modifier.voiceReviewTwoRowReveal(): Modifier =
    clipToBounds().layout { measurable, constraints ->
        val minTwoRowPx = VoiceReviewTwoRowMinHeight.roundToPx()
        val targetHeight =
            if (constraints.hasBoundedHeight) maxOf(constraints.maxHeight, minTwoRowPx) else minTwoRowPx
        val placeable = measurable.measure(constraints.copy(minHeight = targetHeight, maxHeight = targetHeight))
        val layoutHeight = if (constraints.hasBoundedHeight) constraints.maxHeight else placeable.height
        layout(placeable.width, layoutHeight) {
            placeable.placeRelative(0, layoutHeight - placeable.height)
        }
    }

/** Projects the current review onto the existing shared composer, using real native playback and decoded samples. */
@Composable
@Suppress("FunctionNaming")
internal fun VoiceReviewComposer(
    review: VoiceRecordingReview,
    clip: VoiceReviewClip,
    recorder: VoiceRecordingController?,
    settledAvailableHeight: Dp = Dp.Unspecified,
) {
    val playbackFlow =
        remember(clip.key) {
            VoicePlaybackController.state
                .map { state -> state.takeIf { it.key == clip.key } }
                .distinctUntilChanged()
        }
    val initialPlayback = remember(clip.key) { VoicePlaybackController.state.value.takeIf { it.key == clip.key } }
    val playback by playbackFlow.collectAsStateWithLifecycle(initialValue = initialPlayback)
    val context = LocalContext.current
    val waveform by produceState<FloatArray?>(null, clip.key) {
        value =
            AudioWaveformExtractor.decode(
                file = clip.file,
                ephemeralDir = java.io.File(context.cacheDir, MediaCacheDirs.VOICE),
                domain = review.waveformDomain,
            )
    }
    val ownsPlayback = playback != null
    var confirmDiscard by remember(clip.key) { mutableStateOf(false) }
    VoiceReviewComposerContent(
        durationMs = clip.durationMs,
        positionMs = playback?.positionMs ?: 0,
        playing = playback?.isPlaying == true,
        sending = review.isSending,
        waveform = waveform,
        onPlay = { review.togglePlayback(clip) },
        onDiscard = {
            if (clip.durationMs >= VOICE_DISCARD_CONFIRM_MS) confirmDiscard = true else review.discardByUser(clip)
        },
        onRecordAgain = {
            review.recordAgain(clip) {
                if (recorder?.start() == true) recorder.lock()
            }
        },
        onSend = { review.send(clip) },
        settledAvailableHeight = settledAvailableHeight,
        // Seeking needs the preview loaded, so the waveform becomes a scrubber once this take has played.
        onSeek = if (ownsPlayback) ({ fraction -> review.seek(clip, fraction) }) else null,
    )
    if (confirmDiscard) {
        VoiceDiscardConfirmation(
            onConfirm = {
                confirmDiscard = false
                review.discardByUser(clip)
            },
            onDismiss = { confirmDiscard = false },
        )
    }
}

/** The review pane's title and state. While Send prepares there is no [discardLabel]: Discard would be a dead end. */
private fun Modifier.voiceReviewSemantics(
    reviewTitle: String,
    stateLabel: String,
    discardLabel: String?,
    onDiscard: () -> Unit,
): Modifier =
    semantics {
        paneTitle = reviewTitle
        stateDescription = stateLabel
        if (discardLabel != null) {
            customActions =
                listOf(
                    CustomAccessibilityAction(discardLabel) {
                        onDiscard()
                        true
                    },
                )
        }
    }

/** The prototype's 48dp playback row and 48dp review action row; all actions use the captured clip owner. */
@Composable
@Suppress("FunctionNaming", "LongMethod", "LongParameterList")
internal fun VoiceReviewComposerContent(
    durationMs: Long,
    positionMs: Int,
    playing: Boolean,
    waveform: FloatArray?,
    onPlay: () -> Unit,
    onDiscard: () -> Unit,
    onRecordAgain: () -> Unit,
    onSend: () -> Unit,
    modifier: Modifier = Modifier,
    sending: Boolean = false,
    settledAvailableHeight: Dp = Dp.Unspecified,
    onSeek: ((Float) -> Unit)? = null,
) {
    val reviewTitle = stringResource(R.string.voice_review_title)
    val discardLabel = stringResource(R.string.discard)
    val sendingLabel = stringResource(R.string.sending)
    val progress = (positionMs.toFloat() / durationMs.coerceAtLeast(1L)).coerceIn(0f, 1f)
    val enter by rememberVoiceEnterProgress()
    val playAction: @Composable () -> Unit = { VoiceReviewPlayAction(playing, sending, onPlay) }
    val discardAction: @Composable () -> Unit = { VoiceReviewDiscardAction(sending, onDiscard) }
    val recordAgainAction: @Composable () -> Unit = { VoiceReviewRecordAgainAction(sending, onRecordAgain) }
    val sendAction: @Composable () -> Unit = { VoiceReviewSendAction(sending, onSend) }
    val stateLabel =
        if (sending) sendingLabel else formatVoiceTime(durationMs.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt())
    BoxWithConstraints(
        modifier
            .fillMaxSize()
            .voiceEnterLayer { enter }
            .voiceReviewSemantics(reviewTitle, stateLabel, discardLabel.takeUnless { sending }, onDiscard)
            .testTag("conversation.voice.review")
            .voiceEnterInputGuard { enter },
    ) {
        if (voiceReviewUsesCompactLayout(maxHeight, settledAvailableHeight)) {
            Row(Modifier.align(Alignment.Center).fillMaxWidth().height(48.dp), Arrangement.SpaceBetween) {
                playAction()
                discardAction()
                recordAgainAction()
                sendAction()
            }
        } else {
            Box(Modifier.fillMaxSize().voiceReviewTwoRowReveal()) {
                Row(
                    Modifier.align(Alignment.TopCenter).fillMaxWidth().height(48.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    playAction()
                    VoiceReviewTrack(waveform, progress, sending, grow = { enter }, onSeek = onSeek)
                    VoiceReviewTime(remainingMs(durationMs, positionMs), sending)
                }
                Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(48.dp), Arrangement.SpaceBetween) {
                    discardAction()
                    recordAgainAction()
                    sendAction()
                }
            }
        }
    }
}

/** The seekable waveform; bars grow from the centre line as review or async decode completes, and dim while sending. */
@Composable
@Suppress("FunctionNaming")
private fun androidx.compose.foundation.layout.RowScope.VoiceReviewTrack(
    waveform: FloatArray?,
    progress: Float,
    sending: Boolean,
    grow: () -> Float,
    onSeek: ((Float) -> Unit)?,
) {
    val alpha by animateFloatAsState(
        targetValue = if (sending) VOICE_REVIEW_SENDING_ALPHA else 1f,
        animationSpec = voiceTween(open = false),
        label = "voice-review-sending-alpha",
    )
    val hasWaveform = waveform != null && waveform.isNotEmpty()
    val animationsEnabled = rememberSystemAnimationsEnabled()
    val decodeGrow =
        remember(hasWaveform, animationsEnabled) {
            Animatable(if (hasWaveform && animationsEnabled) 0f else 1f)
        }
    val growSpec = voiceTween<Float>(open = true)
    LaunchedEffect(decodeGrow, hasWaveform) {
        if (hasWaveform && decodeGrow.value < 1f) decodeGrow.animateTo(1f, growSpec)
    }
    Box(
        Modifier
            .weight(1f)
            .height(32.dp)
            .graphicsLayer { this.alpha = alpha },
        contentAlignment = Alignment.Center,
    ) {
        Crossfade(
            targetState = hasWaveform,
            animationSpec = voiceTween(open = true),
            label = "voice-review-waveform-ready",
        ) { ready ->
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                if (ready && waveform != null) {
                    VoiceWaveform(
                        bars = waveform,
                        progress = progress,
                        playedColor = MaterialTheme.colorScheme.primary,
                        remainingColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f),
                        modifier =
                            Modifier
                                .fillMaxSize()
                                .testTag("conversation.voice.review.waveform")
                                .graphicsLayer { scaleY = minOf(grow(), decodeGrow.value) },
                        onSeek = onSeek.takeUnless { sending },
                    )
                } else {
                    LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                }
            }
        }
    }
}

/** Both labels share the trailing edge. Only one can paint there, even when a rejection reverses Send. */
internal fun voiceReviewLabelAlpha(
    sendingProgress: Float,
    sendingLabel: Boolean,
): Float {
    val progress = if (sendingLabel) sendingProgress else 1f - sendingProgress
    return (2f * progress - 1f).coerceIn(0f, 1f)
}

/** Remaining time as LTR digits, or "Sending" in the reading direction while Send prepares, on one line. */
@Composable
@Suppress("FunctionNaming")
internal fun VoiceReviewTime(
    remainingMs: Int,
    sending: Boolean,
) {
    val label = MaterialTheme.typography.labelLarge
    val fadeSpec = voiceTween<Float>(open = false)
    val sizeSpec = voiceTween<IntSize>(open = false)
    val handoff = updateTransition(targetState = sending, label = "voice-review-time")
    val progress =
        handoff.animateFloat(transitionSpec = { fadeSpec }, label = "voice-review-label") { if (it) 1f else 0f }
    handoff.AnimatedContent(
        contentAlignment = Alignment.CenterEnd,
        transitionSpec = {
            (EnterTransition.None togetherWith ExitTransition.KeepUntilTransitionsFinished)
                .using(SizeTransform { _, _ -> sizeSpec })
        },
    ) { isSending ->
        Text(
            if (isSending) stringResource(R.string.sending) else formatVoiceTime(remainingMs),
            // Hug the digits: an LTR run inside an RTL row is otherwise laid out across the whole
            // remaining width to be aligned, which reads as visual overflow at large type.
            modifier =
                Modifier
                    .graphicsLayer { alpha = voiceReviewLabelAlpha(progress.value, isSending) }
                    .then(if (isSending == sending) Modifier else Modifier.clearAndSetSemantics {})
                    .padding(start = 12.dp, end = 8.dp)
                    .boundedIntrinsicWidth(IntrinsicSize.Max),
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            style =
                if (isSending) {
                    label
                } else {
                    label.copy(fontFamily = FontFamily.Monospace, textDirection = TextDirection.Ltr)
                },
        )
    }
}

private fun remainingMs(
    durationMs: Long,
    positionMs: Int,
): Int = (durationMs - positionMs).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
