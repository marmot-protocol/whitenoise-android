package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.audio.VoiceRecordingController
import dev.ipf.whitenoise.android.state.ComposerShortcut
import dev.ipf.whitenoise.android.state.ComposerToolbarSettings
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled

/** What the previous composition showed for the recording strip, read to tell a cancel from a hand-off. */
private class VoiceSlotMemory(
    var phase: VoiceComposerPhase,
) {
    var inputAlpha: State<Float>? = null

    /** Whether the recording strip sat above the actions, kept while Stop closes a locked take or a cancel exits. */
    var aboveActions = false
    var takeGeneration = 0
    var actionsWidth: Dp = 0.dp
    var atStart = false
    var expandedControlLayout = false

    @Suppress("LongParameterList")
    fun recordStripState(
        phase: VoiceComposerPhase,
        aboveActions: Boolean,
        takeGeneration: Int,
        actionsWidth: Dp,
        atStart: Boolean,
        expandedControlLayout: Boolean,
    ) {
        this.phase = phase
        this.aboveActions = aboveActions
        this.takeGeneration = takeGeneration
        if (phase.showsStrip) {
            this.actionsWidth = actionsWidth
            this.atStart = atStart
            this.expandedControlLayout = expandedControlLayout
        }
    }
}

/** One strip exit's identity and whether it slides toward cancel or crossfades in place into review. */
private class RecordingSlotExitToken(
    val slide: Boolean,
) {
    // Toggling animations may replace the clocks, but it cannot revive a retired pointer shield.
    var retired by mutableStateOf(false)
}

/**
 * Play the discard handoff backwards on entry. If the take ends early, freeze the entry and start
 * the exit from the opacities and slide position already on screen.
 */
internal class VoiceStripMotion(
    initialInput: Float,
    animateEntry: Boolean,
) {
    val enter = Animatable(if (animateEntry) 0f else 1f)
    val exit = Animatable(0f)
    val stripEntry = derivedStateOf { 1f - voiceCancelStripExit(1f - enter.value) }
    val inputAlpha =
        derivedStateOf {
            val remaining = initialInput * voiceCancelInputAlpha(1f - enter.value)
            remaining + (1f - remaining) * voiceCancelInputAlpha(exit.value)
        }
}

/** A lock, pause or stop retains the entry clock. Only a new take can replace it during discard. */
@Composable
private fun rememberVoiceStripMotion(
    phase: VoiceComposerPhase,
    memory: VoiceSlotMemory,
    takeGeneration: Int,
    exit: RecordingSlotExitToken?,
): VoiceStripMotion? {
    if (!phase.showsStrip && exit == null) return null
    val animate = rememberSystemAnimationsEnabled()
    val motion =
        remember(memory, takeGeneration, animate) {
            val input = if (memory.phase == VoiceComposerPhase.Idle) memory.inputAlpha?.value ?: 1f else 0f
            VoiceStripMotion(input, animateEntry = animate && !memory.phase.showsStrip)
        }
    val spec =
        when {
            exit == null -> voiceTween<Float>(open = true)
            exit.slide -> voiceTween<Float>(open = false, easing = LinearEasing)
            else -> voiceTween<Float>(open = false)
        }
    LaunchedEffect(motion, exit) {
        if (exit == null) {
            motion.enter.animateTo(1f, spec)
        } else {
            if (animate && !exit.retired) motion.exit.animateTo(1f, spec)
            exit.retired = true
        }
    }
    return motion.takeIf { exit == null || (animate && !exit.retired) }
}

/** One discarded voice review clip's exit animation session; once retired, it can never replay. */
internal class DepartingVoiceReview(
    val clip: VoiceReviewClip,
) {
    val progress = Animatable(0f)
    var retired by mutableStateOf(false)
}

/** Tracks one-shot departing voice review sessions so discarded takes never resurrect on later cancels. */
internal class VoiceReviewDepartureMemory {
    private var lastClip: VoiceReviewClip? = null
    private var lastSending: Boolean = false
    private var currentDeparture: DepartingVoiceReview? = null

    /** Resolves the active departure for the next frame without mutating committed memory. */
    fun nextDeparture(
        clip: VoiceReviewClip?,
        recording: Boolean,
        animationsEnabled: Boolean,
    ): DepartingVoiceReview? =
        when {
            clip != null || recording || !animationsEnabled -> null
            lastClip != null && !lastSending -> DepartingVoiceReview(checkNotNull(lastClip))
            else -> currentDeparture?.takeIf { !it.retired }
        }

    /** Commits the frame's live clip and departure, permanently retiring any superseded departure. */
    fun commit(
        clip: VoiceReviewClip?,
        sending: Boolean,
        departure: DepartingVoiceReview?,
    ) {
        if (currentDeparture !== departure) currentDeparture?.retired = true
        currentDeparture = departure
        lastClip = clip
        lastSending = sending
    }

    /** Permanently retires [departure] once its exit finishes or is interrupted. */
    fun retire(departure: DepartingVoiceReview) {
        departure.retired = true
        if (currentDeparture === departure) currentDeparture = null
    }
}

/**
 * The review overlay slot for the composer pill, bound to the clip that was reviewed. A take the user discarded fades
 * and slides toward the cancel side as a one-shot departing session; a take handed to its bubble at seed leaves in the
 * same frame, and starting a new recording permanently retires any prior discarded take.
 */
@Composable
internal fun rememberVoiceReviewSlot(
    review: VoiceRecordingReview?,
    clip: VoiceReviewClip?,
    recorder: VoiceRecordingController?,
): (@Composable (Dp) -> Unit)? {
    val animationsEnabled = rememberSystemAnimationsEnabled()
    val recording = recorder?.isRecording == true
    val hasReview = review != null
    val memory = remember { VoiceReviewDepartureMemory() }
    val departing =
        remember(clip, recording, animationsEnabled, hasReview) {
            memory.nextDeparture(
                clip = clip,
                recording = recording,
                animationsEnabled = animationsEnabled && hasReview,
            )
        }
    SideEffect {
        memory.commit(clip = clip, sending = review?.isSending == true, departure = departing)
    }
    val exitSpec = voiceTween<Float>(open = false)
    LaunchedEffect(departing) {
        if (departing != null && !departing.retired) {
            try {
                departing.progress.animateTo(1f, exitSpec)
            } finally {
                memory.retire(departing)
            }
        }
    }
    val shown = if (hasReview) clip ?: departing?.takeIf { !it.retired }?.clip else null
    val side = cancelSide()
    return shown?.let { reviewedClip ->
        { settledAvailableHeight ->
            Box(
                Modifier
                    .graphicsLayer {
                        val leaving = if (clip == null) departing?.progress?.value ?: 1f else 0f
                        alpha = 1f - leaving
                        translationX = leaving * side * VoiceExitSlide.toPx()
                    }.then(if (clip == null) Modifier.swallowPointers(reviewedClip) else Modifier),
            ) {
                VoiceReviewComposer(
                    review = checkNotNull(review),
                    clip = reviewedClip,
                    recorder = recorder,
                    settledAvailableHeight = settledAvailableHeight,
                )
            }
        }
    }
}

/** The editor and toolbar follow the strip on entry and discard. Stop stays visible throughout a hold. */
internal class VoiceRecordingSlot(
    val inputAlpha: State<Float>?,
    val returning: Boolean,
    val content: @Composable BoxScope.() -> Unit,
)

/** Bring the standalone waveform back with the toolbar and keep it out of hit testing while invisible. */
@Composable
@Suppress("FunctionNaming")
internal fun VoiceLauncher(
    slot: VoiceRecordingSlot?,
    content: @Composable BoxScope.() -> Unit,
) {
    val returning = slot?.takeIf { it.returning }?.inputAlpha
    if (returning != null) {
        val hidden by remember(returning) { derivedStateOf { returning.value == 0f } }
        if (hidden) return
    }
    val modifier = if (returning == null) Modifier else Modifier.graphicsLayer { alpha = returning.value }
    Box(modifier, contentAlignment = Alignment.BottomCenter, content = content)
}

/**
 * The recording strip slot. It leaves [actionsWidth] free for the trailing actions beside it, on the start side when
 * a locked take's actions sit there, and swallows every pointer so nothing under the strip reacts. Once a take is
 * locked and a whole action row fits between any accessory, such as a reply preview, and [actionRow], the strip spans
 * the pill's width there instead.
 * After a cancel the strip slides out toward the cancel side before the composer controls return.
 */
@Composable
internal fun rememberVoiceRecordingSlot(
    recorder: VoiceRecordingController?,
    phase: VoiceComposerPhase,
    actionsWidth: Dp,
    actionRow: ComposerActionRowAlignment,
    expandedControlLayout: Boolean,
): VoiceRecordingSlot? {
    val memory = remember(recorder) { VoiceSlotMemory(phase) }
    // A fresh token per cancel or review hand-off so each outgoing strip animates cleanly.
    val exitToken = remember(memory, phase) { recordingStripExitToken(phase, memory.phase) }
    val takeGeneration =
        remember(memory, phase.capturing) {
            if (phase.capturing && !memory.phase.capturing) memory.takeGeneration + 1 else memory.takeGeneration
        }
    // While a hold lasts, the lock hint floats above the microphone, so the strip keeps to the side of it.
    val aboveActions = recordingStripAboveActions(phase, recorder, memory.aboveActions)
    val liveAtStart = actionRow.horizontal == Alignment.Start
    val compactEndGap = aboveActions || (if (phase.showsStrip) expandedControlLayout else memory.expandedControlLayout)
    val (reservedStart, reservedEnd) =
        recordingStripInsets(phase, actionsWidth, liveAtStart, compactEndGap, memory)
    val motion = rememberVoiceStripMotion(phase, memory, takeGeneration, exitToken)
    SideEffect {
        memory.recordStripState(phase, aboveActions, takeGeneration, actionsWidth, liveAtStart, expandedControlLayout)
        memory.inputAlpha = motion?.inputAlpha
    }
    if (motion == null) return null
    val slideOnExit = exitToken?.slide != false
    val blockPointers = !phase.showsReview
    return recorder?.let { recordingController ->
        VoiceRecordingSlot(motion.inputAlpha.takeIf { blockPointers }, returning = exitToken?.slide == true) {
            val pointerShield = if (blockPointers) Modifier.swallowPointers(recordingController) else Modifier
            RecordingStripPlacement(
                reservedStart = reservedStart,
                reservedEnd = reservedEnd,
                actionRow = actionRow.takeIf { aboveActions },
                shield = pointerShield,
            ) {
                key(takeGeneration) {
                    RecordingStripLeading(
                        controller = recordingController,
                        motion = motion,
                        slideOnExit = slideOnExit,
                        settled = aboveActions,
                        modifier = pointerShield,
                    )
                }
            }
        }
    }
}

private fun recordingStripExitToken(
    phase: VoiceComposerPhase,
    previous: VoiceComposerPhase,
): RecordingSlotExitToken? =
    when {
        phase == VoiceComposerPhase.Idle && previous.showsStrip -> RecordingSlotExitToken(slide = true)
        phase.showsReview && previous.showsStrip -> RecordingSlotExitToken(slide = false)
        else -> null
    }

private fun recordingStripAboveActions(
    phase: VoiceComposerPhase,
    recorder: VoiceRecordingController?,
    previous: Boolean,
): Boolean =
    when (phase) {
        VoiceComposerPhase.Locked -> true
        VoiceComposerPhase.Holding -> false
        VoiceComposerPhase.Paused -> recorder?.locked == true
        else -> previous
    }

private fun recordingStripInsets(
    phase: VoiceComposerPhase,
    actionsWidth: Dp,
    liveAtStart: Boolean,
    compactEndGap: Boolean,
    memory: VoiceSlotMemory,
): Pair<Dp, Dp> {
    val width = if (phase.showsStrip) actionsWidth else memory.actionsWidth
    val atStart = if (phase.showsStrip) liveAtStart else memory.atStart
    val start = if (atStart) width + 4.dp else 0.dp
    val end = if (atStart) 0.dp else width + if (compactEndGap) 4.dp else 12.dp
    return start to end
}

/**
 * Lays the strip over the pill. A shield beside the actions keeps every pointer there from reaching the hidden
 * composer. The strip shares the actions' row and leaves their width free, unless [actionRow] is given and a whole
 * action row fits between the accessory above the editor and the actions: then the strip spans the full width there,
 * so the timer, Lock and Pause keep their room on a narrow screen or with large text, and the accessory stays clear
 * and pressable.
 */
@Composable
@Suppress("FunctionNaming")
private fun BoxScope.RecordingStripPlacement(
    reservedStart: Dp,
    reservedEnd: Dp,
    actionRow: ComposerActionRowAlignment?,
    shield: Modifier,
    strip: @Composable () -> Unit,
) {
    Layout(
        content = {
            Box(shield)
            strip()
        },
        modifier = Modifier.matchParentSize(),
    ) { measurables, constraints ->
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val start = reservedStart.roundToPx()
        val besideWidth = (width - start - reservedEnd.roundToPx()).coerceAtLeast(0)
        val rowHeight = ComposerActionRowHeight.roundToPx()
        // The same alignment places the actions, so this is the top of their row in the pill.
        val actionsTop = actionRow?.align(IntSize(0, rowHeight), IntSize(width, height), layoutDirection)?.y ?: 0
        val accessory = actionRow?.accessoryInset(height, rowHeight) ?: 0
        val above = actionsTop - accessory >= rowHeight
        // Above the actions, the shield starts below the accessory too, so its controls keep taking presses.
        val shieldTop = if (above) accessory else 0
        val shieldPlaceable = measurables[0].measure(Constraints.fixed(besideWidth, height - shieldTop))
        val stripPlaceable =
            measurables[1].measure(
                if (above) Constraints.fixed(width, actionsTop - accessory) else Constraints.fixed(besideWidth, height),
            )
        layout(width, height) {
            shieldPlaceable.placeRelative(start, shieldTop)
            if (above) stripPlaceable.placeRelative(0, accessory) else stripPlaceable.placeRelative(start, 0)
        }
    }
}

/** How far review content slides toward the cancel side as a discard leaves. */
private val VoiceExitSlide = 12.dp

/** The physical side of cancel for review: the start edge, as for the default microphone placement. */
@Composable
private fun cancelSide(): Float = if (LocalLayoutDirection.current == LayoutDirection.Rtl) 1f else -1f

/** Consumes every pointer so nothing under a voice overlay reacts. */
private fun Modifier.swallowPointers(key: Any): Modifier =
    pointerInput(key) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent()
                event.changes.forEach { it.consume() }
            }
        }
    }

/**
 * Adds the Plus menu's Voice note row while voice is unpinned, the mic is offered and no take is running.
 * A tap starts a locked take. The menu runs it after its exit animation, so it rechecks that [draft] is
 * still blank, and text typed meanwhile is never hidden behind a recording.
 */
internal fun Map<ComposerShortcut, () -> Unit>.withUnpinnedVoiceNote(
    recorder: VoiceRecordingController?,
    micShown: Boolean,
    settings: ComposerToolbarSettings,
    draft: ComposerTextState,
): Map<ComposerShortcut, () -> Unit> {
    val idle = micShown && recorder?.isRecording == false
    if (recorder == null || !idle || settings.voiceEnabled) return this
    val start = {
        val draftBlank =
            draft.valueState.value.text
                .isBlank()
        if (draftBlank && recorder.start()) recorder.lock()
    }
    return this + (ComposerShortcut.VoiceNote to start)
}
