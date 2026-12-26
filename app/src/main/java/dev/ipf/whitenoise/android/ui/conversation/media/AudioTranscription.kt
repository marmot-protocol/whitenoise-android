@file:Suppress("FunctionNaming") // Jetpack Compose functions use UpperCamelCase.

package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.AttachmentSpeechException
import dev.ipf.whitenoise.android.audio.AttachmentSpeechFailure
import dev.ipf.whitenoise.android.audio.OFFLINE_SPEECH_TO_TEXT_PACKAGE
import dev.ipf.whitenoise.android.audio.transcribeAttachment
import dev.ipf.whitenoise.android.core.IndexedAttachment
import dev.ipf.whitenoise.android.media.AttachmentBodyFence
import dev.ipf.whitenoise.android.media.MediaReferenceSupport
import dev.ipf.whitenoise.android.translation.MessageSideDisc
import dev.ipf.whitenoise.android.translation.MessageSideDiscProgress
import dev.ipf.whitenoise.android.ui.common.APP_MOTION_CLOSE_MILLIS
import dev.ipf.whitenoise.android.ui.common.APP_MOTION_OPEN_MILLIS
import dev.ipf.whitenoise.android.ui.common.AppMotionCloseEasing
import dev.ipf.whitenoise.android.ui.common.AppMotionOpenEasing
import dev.ipf.whitenoise.android.ui.conversation.composer.openSpeechProviderSetup
import dev.ipf.whitenoise.android.ui.conversation.messages.BubbleFooterLayout
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMessageMetrics
import dev.ipf.whitenoise.android.ui.conversation.messages.bubbleFooterLastLineWidth
import dev.ipf.whitenoise.android.ui.conversation.rememberConversationMotionEnabled
import dev.ipf.whitenoise.android.ui.settings.openOfflineSpeechToTextListing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import java.io.File
import kotlin.coroutines.coroutineContext

internal const val AUDIO_TRANSCRIBE_TEST_TAG = "audio.transcribe"
internal const val AUDIO_TRANSCRIPT_TEST_TAG = "audio.transcription.body"

internal enum class AudioTranscriptPhase { WORKING, COMPLETE, FAILED }

/** One recording's result. [translated] marks a finished text that was translated for display and is never cached. */
internal data class AudioTranscriptUi(
    val phase: AudioTranscriptPhase,
    val text: String = "",
    val failure: AttachmentSpeechFailure = AttachmentSpeechFailure.RECOGNITION_FAILED,
    val translated: Boolean = false,
    /** Marks an automatic attempt until its recognition really starts. */
    val queued: Boolean = false,
)

/** One attachment's contribution to its message's transcribe disc. */
private data class AudioTranscriptSlot(
    val attachmentKey: String,
    val ready: Boolean,
    val working: Boolean,
    val failedAutomatically: Boolean,
    val waiting: () -> Boolean,
)

/**
 * The per-message switch behind the side transcribe disc. Each received recording registers whether its file is
 * ready and whether work is in flight; the disc shows when any recording is registered and drives them all.
 * The conversation's [VoiceTranscriptionScope] retains the visible choice while scrolling. Outside a
 * conversation the toggle keeps its own scope.
 */
@Stable
internal class AudioTranscriptionToggleState(
    private val messageIdHex: String = "",
) {
    private val ownScope by lazy {
        VoiceTranscriptionScope(ReceivedVoiceTranscripts(capacity = OWN_SCOPE_CAPACITY), "", automatic = false)
    }
    private val slots = mutableStateMapOf<Any, AudioTranscriptSlot>()

    /** The translations its bubble shows instead of finished transcripts, by attachment key. */
    var translations by mutableStateOf(emptyMap<String, String>())

    val present: Boolean get() = slots.isNotEmpty()
    val enabled: Boolean get() = slots.values.any { it.ready }
    val working: Boolean get() = slots.values.any { it.working && !it.waiting() }

    /** A recording waits for dictation to end and no other is in work, so a tap asks for the transcript now. */
    val waitsForDictation: Boolean get() = !working && slots.values.any { it.waiting() }
    val automaticFailed: Boolean get() = enabled && slots.values.none { it.ready && !it.failedAutomatically }

    fun scope(provided: VoiceTranscriptionScope?): VoiceTranscriptionScope = provided ?: ownScope

    fun requested(provided: VoiceTranscriptionScope?): Boolean = scope(provided).shown(messageIdHex)

    fun explicitlyRequested(provided: VoiceTranscriptionScope?) = scope(provided).requestedExplicitly(messageIdHex)

    /** Shows or hides the transcript. Asking for it again also lets each recording that failed run once more. */
    fun setRequested(
        provided: VoiceTranscriptionScope?,
        value: Boolean,
    ) {
        val target = scope(provided)
        if (value) slots.values.forEach { target.forgetFailure(it.attachmentKey) }
        target.setShown(messageIdHex, value)
    }

    /** The finished transcripts shown now, by attachment key and as recognized, which is what a translation reads. */
    fun shownTranscripts(
        provided: VoiceTranscriptionScope?,
        attachments: List<IndexedAttachment>,
    ): Map<String, String> {
        if (attachments.isEmpty() || !requested(provided)) return emptyMap()
        return buildMap {
            attachments.filter { MediaReferenceSupport.isAudioMedia(it.value) }.forEach { (index, reference) ->
                val key = voicePlaybackKey(messageIdHex, index, reference.sourceEpoch)
                scope(provided).result(key)?.takeIf { it.phase == AudioTranscriptPhase.COMPLETE }?.let {
                    put(key, it.text)
                }
            }
        }
    }

    /** This recording's finished transcript as its bubble shows it now, or null while there is none to show. */
    fun completedTranscript(
        provided: VoiceTranscriptionScope?,
        index: Int,
        epoch: ULong,
    ): AudioTranscriptUi? {
        val key = voicePlaybackKey(messageIdHex, index, epoch)
        val finished = scope(provided).result(key)?.takeIf { it.phase == AudioTranscriptPhase.COMPLETE }
        return displayed(key, finished?.takeIf { requested(provided) })
    }

    /** Replaces a finished [state] with its translation while the bubble shows one for [attachmentKey]. */
    fun displayed(
        attachmentKey: String,
        state: AudioTranscriptUi?,
    ): AudioTranscriptUi? {
        val translation = translations[attachmentKey]?.takeIf { state?.phase == AudioTranscriptPhase.COMPLETE }
        return if (translation == null) state else state?.copy(text = translation, translated = true)
    }

    /** Offers the menu action once a recording is ready, using the same request as the side disc. */
    fun menuAction(provided: VoiceTranscriptionScope?): (() -> Unit)? {
        if (!enabled) return null
        return { setRequested(provided, true) }
    }

    /** Adds or updates one recording. [waiting] is read live, so the disc never shows an outdated answer. */
    fun register(
        key: Any,
        attachmentKey: String,
        ready: Boolean,
        working: Boolean,
        failedAutomatically: Boolean,
        waiting: () -> Boolean = { false },
    ) {
        slots[key] = AudioTranscriptSlot(attachmentKey, ready, working, failedAutomatically, waiting)
    }

    fun unregister(key: Any) {
        slots.remove(key)
    }
}

/** A received voice message has one transcription control shared by its recordings. */
@Composable
internal fun rememberReceivedAudioTranscription(
    messageIdHex: String,
    mine: Boolean,
): AudioTranscriptionToggleState? {
    if (mine) return null
    return remember(messageIdHex) { AudioTranscriptionToggleState(messageIdHex) }
}

/**
 * Transcribes the received recording on this device while its message's transcript is shown, either because the
 * automatic setting is on or because the person turned the side disc on, and reveals the text beneath the voice
 * row once it is ready. Turning the disc off hides it and cancels pending work. Leaving the foreground clears
 * the conversation cache and cancels work. A failed attempt stays in that cache, so the row does not run again when
 * it scrolls back; asking for the transcript, Retry or a new audio copy clears the failure and starts one attempt.
 * A new copy does so only while the row stays on screen, since a returning row does not know which copy failed.
 * An automatic failure stays quiet and a requested one shows guidance. An automatic attempt waits for in-app
 * dictation to end with the disc off, also while its recording still downloads, so a tap requests it at once. One the
 * provider was too busy for is not cached, so the row tries again when it returns.
 * Transcripts never enter the message store or composer. [file] is read when recognition starts, so a copy prepared
 * or retired for playback leaves a running recognition alone.
 */
@Composable
internal fun ReceivedAudioTranscription(
    file: File?,
    attachmentKey: String,
    toggle: AudioTranscriptionToggleState,
    completedInFooter: Boolean = false,
    fallbackScope: VoiceTranscriptionScope? = null,
    locallyAvailable: Boolean = false,
    rematerializeForTranscription: (suspend () -> EphemeralMaterializationResult?)? = null,
) {
    val context = LocalContext.current
    val provided = LocalVoiceTranscription.current ?: fallbackScope
    val scope = toggle.scope(provided)
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val started = lifecycleState.isAtLeast(Lifecycle.State.STARTED)
    val slotKey = remember { Any() }
    val shown = toggle.requested(provided)
    val explicit = toggle.explicitlyRequested(provided)
    val cached = scope.result(attachmentKey)
    val pending = remember(scope, attachmentKey) { PendingTranscript() }
    val tried = remember(scope, attachmentKey) { TriedAudioCopy() }
    var listingFailed by remember { mutableStateOf(false) }
    val failedAutomatically = shown && !explicit && pending.failed(cached)
    val ui = toggle.displayed(attachmentKey, cached ?: pending.state).takeIf { shown && !failedAutomatically }
    val working = ui?.phase == AudioTranscriptPhase.WORKING

    val hasAudioSource = hasTranscriptAudioSource(file, locallyAvailable)
    val ready = scope.active && (hasAudioSource || cached?.phase == AudioTranscriptPhase.COMPLETE)
    LaunchedEffect(toggle, attachmentKey, ready, working, failedAutomatically, explicit, pending) {
        val waiting = { scope.holdsBack(pending.state, downloading = !ready && !explicit) }
        toggle.register(slotKey, attachmentKey, ready, working, failedAutomatically, waiting)
    }
    DisposableEffect(toggle) { onDispose { toggle.unregister(slotKey) } }

    val reconciliationChange by AttachmentBodyFence.reconciliationChanges.collectAsState()
    val canRecognize = shown && cached == null && hasAudioSource && started
    val currentFile by rememberUpdatedState(file)
    val currentRematerialize by rememberUpdatedState(rematerializeForTranscription)
    // A failure stored and forgotten between two compositions leaves canRecognize as it was, so the retry is counted.
    var copyRetries by remember(scope, attachmentKey) { mutableIntStateOf(0) }
    LaunchedEffect(file) {
        tried.retryWith(file) {
            scope.forgetFailure(attachmentKey)
            copyRetries++
        }
    }
    LaunchedEffect(scope, attachmentKey, canRecognize, explicit, reconciliationChange, copyRetries) {
        listingFailed = false
        if (canRecognize) {
            val source = currentFile
            tried.start(source)
            val result =
                runRecognizedTranscriptEffect(
                    file = source,
                    attachmentKey = attachmentKey,
                    scope = scope,
                    onPending = pending.newAttempt(),
                    explicit = explicit,
                    load = { loadAudioTranscript(context, source, scope, explicit, currentRematerialize, it) },
                )
            tried.finish(result)
        }
        pending.clear()
    }

    AudioTranscriptBody(
        state = ui.takeUnless { completedInFooter && it?.phase == AudioTranscriptPhase.COMPLETE },
        listingError = if (listingFailed) stringResource(R.string.dictation_ostt_recommendation_open_failed) else null,
        onRetry = { scope.forgetFailure(attachmentKey) },
        onGetProvider = { listingFailed = !openOfflineSpeechToTextListing(context) },
        onOpenProvider = { openSpeechProviderSetup(context, OFFLINE_SPEECH_TO_TEXT_PACKAGE) },
    )
}

/** The progress of the latest recognition. A cancelled one can end after its replacement has started. */
private class PendingTranscript {
    private var latest = 0

    private var refused by mutableStateOf(false)

    var state by mutableStateOf<AudioTranscriptUi?>(null)
        private set

    /** Starts an attempt whose updates count only until another one starts. A failure reported here is not cached. */
    fun newAttempt(): (AudioTranscriptUi?) -> Unit {
        val attempt = ++latest
        refused = false
        return { update ->
            if (attempt == latest) {
                refused = update?.phase == AudioTranscriptPhase.FAILED
                state = update.takeUnless { refused }
            }
        }
    }

    /** Whether the recording failed, from the [cached] result or an uncached refusal of the latest attempt. */
    fun failed(cached: AudioTranscriptUi?): Boolean = cached?.let { it.phase == AudioTranscriptPhase.FAILED } ?: refused

    /** Shows nothing pending, and ignores whatever an earlier attempt still reports. */
    fun clear() {
        latest++
        state = null
    }
}

/** The copy the latest recognition read. A failure may lie with it, so a different one earns one new attempt. */
private class TriedAudioCopy {
    private var file: File? = null
    private var failed = false

    /** Records the copy an attempt reads. */
    fun start(source: File?) {
        file = source
        failed = false
    }

    /** A cancellation or fenced result leaves the retry available for a restarted effect. */
    fun finish(result: AudioTranscriptUi?) {
        failed = result?.phase == AudioTranscriptPhase.FAILED
    }

    /** Calls [retry] when [next] is a different copy and the last attempt failed. */
    fun retryWith(
        next: File?,
        retry: () -> Unit,
    ) {
        if (next != null && next != file && failed) retry()
    }
}

/**
 * Acquires a transcription-specific audio lease (revalidating [file] or rematerializing locally available audio when
 * normal playback completion retired it), covers decoding and recognition, and retires any transcription-created copy
 * on completion, failure, or cancellation. The lease begins once the recognizer is this attempt's own, and an
 * automatic attempt that must yield again ends it before it waits. [onRecognizing] runs when recognition starts.
 */
private suspend fun loadAudioTranscript(
    context: Context,
    file: File?,
    scope: VoiceTranscriptionScope,
    explicit: Boolean,
    rematerializeForTranscription: (suspend () -> EphemeralMaterializationResult?)?,
    onRecognizing: () -> Unit = {},
): AudioTranscriptUi? =
    try {
        scope.transcripts.prioritizeRecognition(explicit) {
            scope.transcripts.withRecognition(explicit) { yields ->
                if (!scope.active) return@withRecognition null
                withTranscriptionAudioLease(file, rematerializeForTranscription) { leased ->
                    if (leased == null) throw AttachmentSpeechException(AttachmentSpeechFailure.AUDIO_REJECTED)
                    if (!scope.active || yields()) return@withTranscriptionAudioLease null
                    onRecognizing()
                    AudioTranscriptUi(
                        AudioTranscriptPhase.COMPLETE,
                        transcribeAttachment(context, leased, scope.preferredWords),
                    )
                }
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: AttachmentSpeechException) {
        coroutineContext.ensureActive()
        AudioTranscriptUi(AudioTranscriptPhase.FAILED, failure = error.failure)
    } catch (_: Exception) {
        coroutineContext.ensureActive()
        AudioTranscriptUi(AudioTranscriptPhase.FAILED, failure = AttachmentSpeechFailure.AUDIO_REJECTED)
    }

/** The message's side transcribe disc, once a recording registers with [toggle]. It is off while a tap starts work. */
@Composable
internal fun AudioTranscriptionToggle(
    toggle: AudioTranscriptionToggleState?,
    modifier: Modifier = Modifier,
) {
    if (toggle == null || !toggle.present) return
    val provided = LocalVoiceTranscription.current
    val on = toggle.requested(provided) && !toggle.automaticFailed && !toggle.waitsForDictation
    AudioTranscribeDisc(
        on = on,
        working = on && toggle.working,
        // A requested switch stays tappable so it can cancel a request whose recording became unavailable.
        enabled = on || toggle.enabled,
        onToggle = { toggle.setRequested(provided, it) },
        modifier = modifier,
    )
}

/** Stateless transcribe disc: the translate disc's shape and colors, with a spinner while work is in flight. */
@Composable
internal fun AudioTranscribeDisc(
    on: Boolean,
    working: Boolean,
    enabled: Boolean,
    onToggle: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    MessageSideDisc(
        on = on,
        description = stringResource(R.string.transcribe_audio),
        onToggle = onToggle,
        enabled = enabled,
        stateDescription = if (working) stringResource(R.string.audio_transcription_working) else null,
        modifier = modifier.heightIn(min = 28.dp).testTag(AUDIO_TRANSCRIBE_TEST_TAG),
        discSize = 24.dp,
    ) {
        if (working) {
            MessageSideDiscProgress()
        } else {
            Icon(
                painter = painterResource(R.drawable.ic_mic),
                contentDescription = null,
                modifier = Modifier.size(14.dp),
            )
        }
    }
}

/**
 * Stateless in-bubble result showing plain body text or compact failure guidance. Nothing renders while the
 * disc is off or work is in flight, so the voice row stays as tight as before;
 * a result that arrives while the bubble is on screen expands into place instead of jumping in.
 */
@Composable
internal fun AudioTranscriptBody(
    state: AudioTranscriptUi?,
    onRetry: () -> Unit,
    onGetProvider: () -> Unit,
    modifier: Modifier = Modifier,
    listingError: String? = null,
    onOpenProvider: () -> Unit = {},
) {
    val actions = AudioTranscriptActions(onRetry, onGetProvider, onOpenProvider)
    val visible = state?.takeIf { it.phase != AudioTranscriptPhase.WORKING }
    val motionEnabled = rememberConversationMotionEnabled()
    // The last result stays composed while the body collapses away, and no longer than that.
    val retained = remember { arrayOfNulls<AudioTranscriptUi>(1) }
    if (visible != null || !motionEnabled) retained[0] = visible
    if (motionEnabled) {
        AnimatedVisibility(
            visible = visible != null,
            enter =
                expandVertically(
                    animationSpec = tween(APP_MOTION_OPEN_MILLIS, easing = AppMotionOpenEasing),
                    expandFrom = Alignment.Top,
                ) + fadeIn(tween(APP_MOTION_OPEN_MILLIS, easing = AppMotionOpenEasing)),
            exit =
                shrinkVertically(
                    animationSpec = tween(APP_MOTION_CLOSE_MILLIS, easing = AppMotionCloseEasing),
                    shrinkTowards = Alignment.Top,
                ) + fadeOut(tween(APP_MOTION_CLOSE_MILLIS, easing = AppMotionCloseEasing)),
        ) {
            DisposableEffect(Unit) { onDispose { retained[0] = null } }
            val shown = retained[0] ?: return@AnimatedVisibility
            AudioTranscriptBodyContent(shown, listingError, actions, modifier)
        }
    } else if (visible != null) {
        AudioTranscriptBodyContent(visible, listingError, actions, modifier)
    }
}

/** The shown result with the spacing and announcements shared by a transcript and a failure. */
@Composable
private fun AudioTranscriptBodyContent(
    shown: AudioTranscriptUi,
    listingError: String?,
    actions: AudioTranscriptActions,
    modifier: Modifier,
) {
    val origin = transcriptOrigin(shown)
    Column(
        modifier =
            modifier
                .widthIn(max = ConversationMessageMetrics.RichContentCanvasWidth)
                .padding(
                    start = ConversationMessageMetrics.RichTextHorizontalAdjustment,
                    end = ConversationMessageMetrics.RichTextHorizontalAdjustment,
                    top = ConversationMessageMetrics.RichContentSpacing,
                    bottom = ConversationMessageMetrics.RichTextBottomAdjustment,
                ).semantics {
                    liveRegion = LiveRegionMode.Polite
                    if (shown.phase == AudioTranscriptPhase.COMPLETE) stateDescription = origin
                }.testTag(AUDIO_TRANSCRIPT_TEST_TAG),
    ) {
        AudioTranscriptResult(shown, listingError, actions)
    }
}

/** Tells a screen reader that the text was generated or translated on this device, not written by the sender. */
@Composable
private fun transcriptOrigin(transcript: AudioTranscriptUi): String =
    stringResource(
        if (transcript.translated) R.string.audio_transcription_translated else R.string.audio_transcription_generated,
    )

/** Keeps the timestamp and transcript in one animated content area. */
@Composable
internal fun Modifier.animateTranscriptFooter(enabled: Boolean): Modifier {
    if (!enabled || !rememberConversationMotionEnabled()) return this
    return animateContentSize(
        animationSpec = tween(APP_MOTION_OPEN_MILLIS, easing = AppMotionOpenEasing),
        alignment = Alignment.TopStart,
    )
}

/** Uses the same last-line footer placement as a regular message caption. */
@Composable
internal fun AudioTranscriptWithFooter(
    transcript: AudioTranscriptUi,
    footer: @Composable () -> Unit,
) {
    val origin = transcriptOrigin(transcript)
    val direction = LocalLayoutDirection.current
    var layout by remember(transcript.text) { mutableStateOf<TextLayoutResult?>(null) }

    BubbleFooterLayout(
        footer = footer,
        modifier =
            Modifier
                .fillMaxWidth()
                .semantics {
                    liveRegion = LiveRegionMode.Polite
                    stateDescription = origin
                }.testTag(AUDIO_TRANSCRIPT_TEST_TAG),
        lastLineWidth = { layout?.bubbleFooterLastLineWidth(direction) },
        lastLineBaseline = {
            layout?.takeIf { it.lineCount > 0 }?.let { it.getLineBaseline(it.lineCount - 1).toInt() }
        },
    ) {
        SelectionContainer {
            Text(transcript.text, style = MaterialTheme.typography.bodyLarge, onTextLayout = { layout = it })
        }
    }
}

private const val OWN_SCOPE_CAPACITY = 8

/** Shows the transcript, or why there is none together with the one action that can change that. */
@Composable
private fun AudioTranscriptResult(
    state: AudioTranscriptUi,
    listingError: String?,
    actions: AudioTranscriptActions,
) {
    when (state.phase) {
        AudioTranscriptPhase.COMPLETE -> {
            SelectionContainer { Text(state.text, style = MaterialTheme.typography.bodyLarge) }
        }
        AudioTranscriptPhase.FAILED -> {
            Text(
                stringResource(transcriptionFailureText(state.failure)),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
            actions.recoveryFor(state.failure)?.let { (label, onClick) ->
                TextButton(
                    onClick = onClick,
                    contentPadding = PaddingValues(horizontal = 0.dp),
                    // A pill clips wrapped labels that start flush with the transcript text.
                    shape = MaterialTheme.shapes.extraSmall,
                    modifier = Modifier.heightIn(min = 40.dp),
                ) { Text(stringResource(label)) }
            }
            if (listingError != null) {
                Text(listingError, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        }
        AudioTranscriptPhase.WORKING -> Unit
    }
}
