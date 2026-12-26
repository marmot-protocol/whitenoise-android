package dev.ipf.whitenoise.android.ui.conversation.media

import android.graphics.drawable.Drawable
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.media.decodeOwnedMedia
import dev.ipf.whitenoise.android.media.sandbox.InlineAnimationAdmission
import dev.ipf.whitenoise.android.media.sandbox.processAnimationAdmission
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.isConversationReadVisible
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** Only one timeline row may request the single isolated animation worker; waiters keep their still. */
private val inlineAnimationSlot = Semaphore(1)

/**
 * Admitted starts that may fail before a row keeps its still. Busy refusals never count, so a row outlasts any
 * sequence of higher-priority owners; the bound keeps a source the worker cannot start from retrying forever.
 */
private const val INLINE_ANIMATION_ATTEMPTS = 3

/** How one slot-held attempt ended. */
private enum class InlineAttempt { Stopped, Deferred, Failed }

/** Timeline cards never need the full viewer's 1080-pixel animation output. */
internal const val INLINE_ANIMATION_MAX_EDGE_PX = 512

/** A partially clipped row keeps its grant only while at least one percent remains visible. */
private const val INLINE_ANIMATION_VISIBLE_FRACTION = 0.01f

/** Tracks a row's file state. The row keeps this state across compositions that each build a new source. */
internal class InlineFileState {
    var missing by mutableStateOf(false)
    var started by mutableStateOf(false)
    var lostAgain by mutableStateOf(false)
    var autoReloadEpoch by mutableIntStateOf(0)

    /** Whether the file was present after playback last missed it. */
    var arrived by mutableStateOf(false)
}

/** A row-owned, local-only source. Holding this capability never grants permission to download bytes. */
internal class InlineAnimationSource(
    val identity: Any,
    val enabled: Boolean,
    val motionAllowed: Boolean = enabled,
    private val file: InlineFileState = InlineFileState(),
    val readLocalBytes: suspend () -> ByteArray?,
) {
    /**
     * Whether playback found no local bytes. The row then loads its file once more, under its own consent rules. It
     * stays set for the life of the row, so a file that keeps disappearing is not fetched in a loop.
     */
    val fileMissing: Boolean get() = file.missing

    /** Whether the file was loaded after playback last missed it. */
    val fileArrived: Boolean get() = file.arrived

    /** Whether playback missed the file again after the row reloaded it. When true, only a tap loads the file. */
    val lostAgain: Boolean get() = file.lostAgain

    /** Increments only on the first missing-file discovery, so repeated evictions never restart automatic loads. */
    val autoReloadEpoch: Int get() = file.autoReloadEpoch

    /**
     * Whether playback has started and found its file every time since. The row's own load may have failed all the
     * same, because the viewer can bring the file.
     */
    val playbackStarted: Boolean get() = file.started

    /** Whether [shown] is a picture of an animated file that is not playing. */
    fun keepsStill(shown: DecodedAttachmentPresentation?): Boolean =
        !playbackStarted && (shown as? DecodedAttachmentPresentation.Static)?.animationDeferred == true

    /** Tells the row that the file it believed to be on this device could not be read. */
    fun reportMissingFile() {
        val firstMiss = !file.missing
        if (file.missing && file.arrived) file.lostAgain = true
        file.missing = true
        file.arrived = false
        file.started = false
        if (firstMiss && !file.lostAgain) file.autoReloadEpoch++
    }

    /** Clears missing-file and repeat-eviction holds after verified bytes return on this device. */
    fun fileRestored() {
        file.missing = false
        file.lostAgain = false
        file.arrived = true
    }

    /** Lets a tap load the file for the [shown] picture immediately, even if playback has not looked for it yet. */
    fun requestFile(shown: DecodedAttachmentPresentation?) {
        if (keepsStill(shown)) file.missing = true
        file.lostAgain = false
    }

    /** Records that the row loaded the file and returns the [picture] decoded from it. */
    fun loaded(
        picture: DecodedAttachmentPresentation,
        replacedMissingStill: Boolean = false,
    ): DecodedAttachmentPresentation {
        if (replacedMissingStill) file.missing = true
        file.arrived = true
        file.lostAgain = false
        return picture
    }

    /** Tells the row that its picture moves. */
    fun reportStarted() {
        file.started = true
        file.arrived = true
    }

    /** Tells the row that its inline drawable stopped playing and the static picture is shown again. */
    fun reportStopped() {
        file.started = false
    }
}

/** Captures the row's original account/runtime, so a retained row cannot restart in a replacement session. */
@Composable
internal fun rememberInlineAnimationSource(
    identity: Any,
    appState: WhiteNoiseAppState,
    accountRef: String?,
    groupIdHex: String,
    readLocalBytes: suspend () -> ByteArray?,
): InlineAnimationSource {
    val account = remember(identity) { accountRef }
    val runtime = remember(identity) { appState.runtimeGeneration }
    val file = remember(identity) { InlineFileState() }
    val sameOwner = account != null && account == appState.activeAccountRef && runtime == appState.runtimeGeneration
    val visibleOwner =
        account?.let { appState.isConversationReadVisible(it, groupIdHex) } == true &&
            appState.pendingProfileNpub == null
    val motionAllowed = rememberSystemAnimationsEnabled() && !appState.automaticAttachmentDownloadsPaused()
    return InlineAnimationSource(
        identity = identity,
        enabled = sameOwner && visibleOwner && motionAllowed,
        motionAllowed = motionAllowed,
        file = file,
        readLocalBytes = readLocalBytes,
    )
}

/** Opens admitted bytes only through the permissionless frame worker, with thumbnail-sized output. */
internal suspend fun decodeInlineAttachmentAnimation(bytes: ByteArray): Drawable? =
    decodeOwnedMedia(
        decode = { MediaPipeline.decodeAnimatedDrawable(bytes, INLINE_ANIMATION_MAX_EDGE_PX, decorative = true) },
        discard = { (it as? java.io.Closeable)?.close() },
    )

/** Motion never overrides a missing source, global pause, visibility, lifecycle, or window focus. */
@Suppress("LongParameterList") // Independent host signals must all agree before requesting a grant.
internal fun inlineAnimationEligible(
    sourceEnabled: Boolean,
    animationDeferred: Boolean,
    visible: Boolean,
    foreground: Boolean,
    focused: Boolean,
    motionEnabled: Boolean,
): Boolean = sourceEnabled && animationDeferred && visible && foreground && focused && motionEnabled

/**
 * Keeps the borrowed still visible while queued or refused. A grant lasts until this row loses eligibility;
 * FIFO waiters then take over. The isolated worker independently retains admission until confirmed death, so a
 * row waits outside the slot until inline admission is open, and a refusal by busier owners only waits again.
 * Cancelling a decode or replacing the row closes even a result returned late by a non-cooperative source.
 */
@Composable
@Suppress(
    "FunctionNaming",
    "LongParameterList",
    "LongMethod",
) // One effect owns every result and its retry budget.
internal fun InlineAttachmentImage(
    still: DecodedAttachmentPresentation.Static,
    source: InlineAnimationSource?,
    contentDescription: String?,
    contentScale: ContentScale,
    modifier: Modifier = Modifier,
    decode: suspend (ByteArray) -> Drawable? = ::decodeInlineAttachmentAnimation,
    admission: InlineAnimationAdmission = processAnimationAdmission,
) {
    if (!still.animationDeferred || source == null) {
        Image(still.toImageBitmap(), contentDescription, modifier, contentScale = contentScale)
        return
    }
    // Visibility belongs to the layout node, which need not report again when its row source changes.
    var visible by remember { mutableStateOf(false) }
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow
        .collectAsState()
    val eligible =
        inlineAnimationEligible(
            sourceEnabled = source.enabled,
            animationDeferred = still.animationDeferred,
            visible = visible,
            foreground = lifecycle.isAtLeast(Lifecycle.State.RESUMED),
            focused = LocalWindowInfo.current.isWindowFocused,
            motionEnabled = rememberSystemAnimationsEnabled(),
        )
    val drawableState = remember(source.identity, still, eligible) { mutableStateOf<Drawable?>(null) }
    val latestSource by rememberUpdatedState(source)
    LaunchedEffect(drawableState) {
        if (!eligible) return@LaunchedEffect
        var failures = 0
        while (true) {
            // Waiting outside the slot lets other rows try while this one keeps its still.
            admission.availabilityGeneration.first { admission.inlineOpen() }
            val generation = admission.availabilityGeneration.value
            val outcome =
                inlineAnimationSlot.withPermit {
                    attemptInlineAnimation(admission, latestSource, decode, drawableState)
                }
            when (outcome) {
                InlineAttempt.Stopped -> return@LaunchedEffect
                InlineAttempt.Deferred -> Unit
                InlineAttempt.Failed -> {
                    if (++failures == INLINE_ANIMATION_ATTEMPTS) return@LaunchedEffect
                    // A failed start retries only after admission changes, never in a tight loop.
                    admission.availabilityGeneration.first { it != generation }
                }
            }
        }
    }
    val visibilityModifier =
        modifier.onVisibilityChanged(minFractionVisible = INLINE_ANIMATION_VISIBLE_FRACTION) { visible = it }
    val drawable = drawableState.value
    Box(visibilityModifier.clipToBounds()) {
        if (drawable == null) {
            Image(still.toImageBitmap(), contentDescription, Modifier.fillMaxSize(), contentScale = contentScale)
        } else {
            AnimatedDrawableAttachmentImage(drawable, contentDescription, contentScale, Modifier.fillMaxSize())
        }
    }
}

/** Reads the local bytes and reports a file that is gone or unreadable, so that the row can load it again. */
private suspend fun InlineAnimationSource.readOrReport(): ByteArray? {
    val bytes = runCatchingCancellable { readLocalBytes() }.getOrNull()
    if (bytes == null) reportMissingFile()
    return bytes
}

/** Renders a decoded still or animated attachment presentation with a shared crop and modifier chain. */
@Suppress("FunctionNaming")
@Composable
internal fun DecodedInlineAttachmentImage(
    presentation: DecodedAttachmentPresentation,
    source: InlineAnimationSource,
    contentDescription: String,
    modifier: Modifier = Modifier,
) {
    when (presentation) {
        is DecodedAttachmentPresentation.Static ->
            InlineAttachmentImage(
                still = presentation,
                source = source,
                contentDescription = contentDescription,
                contentScale = ContentScale.Crop,
                modifier = modifier,
            )
        is DecodedAttachmentPresentation.Animated ->
            AnimatedDrawableAttachmentImage(
                drawable = presentation.drawable,
                contentDescription = contentDescription,
                contentScale = ContentScale.Crop,
                modifier = modifier,
            )
    }
}

/** Paints a blurred thumbhash behind a pending attachment surface before decoded pixels arrive. */
@Suppress("FunctionNaming")
@Composable
internal fun ThumbhashBackdrop(thumbhash: String?) {
    rememberThumbhashImage(thumbhash)?.let { placeholder ->
        Image(
            bitmap = placeholder,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

/**
 * One slot-held start. A played drawable stays published until cancellation; a null start is deferred when busier
 * admission refused or displaced it, and failed otherwise. Missing local bytes stop it and keep the still.
 */
@Suppress("TooGenericExceptionCaught")
private suspend fun attemptInlineAnimation(
    admission: InlineAnimationAdmission,
    source: InlineAnimationSource,
    decode: suspend (ByteArray) -> Drawable?,
    drawableState: MutableState<Drawable?>,
): InlineAttempt {
    val deferrals = admission.inlineDeferrals
    var owned: Drawable? = null
    return try {
        val bytes = source.readOrReport() ?: return InlineAttempt.Stopped
        currentCoroutineContext().ensureActive()
        owned = decode(bytes)
        currentCoroutineContext().ensureActive()
        // staleness-exempt: row/eligibility owns this state; cancellation fences publication.
        drawableState.value = owned
        if (owned != null) {
            source.reportStarted()
            awaitCancellation()
        }
        if (admission.inlineDeferrals != deferrals) InlineAttempt.Deferred else InlineAttempt.Failed
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // The worker may fail, and the admitted still remains usable.
        InlineAttempt.Stopped
    } finally {
        if (owned != null) source.reportStopped()
        drawableState.value = null
        (owned as? java.io.Closeable)?.close()
    }
}
