package dev.ipf.whitenoise.android.ui.conversation.media

import android.graphics.Bitmap
import android.webkit.WebView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.MessageAttachments
import dev.ipf.whitenoise.android.media.MediaThumbnail
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DisplayThumbnailRequest
import dev.ipf.whitenoise.android.state.PendingHtmlStill
import dev.ipf.whitenoise.android.state.cachePersistedThumbnail
import dev.ipf.whitenoise.android.state.displayAttachmentNativeState
import dev.ipf.whitenoise.android.state.displayThumbnailRequest
import dev.ipf.whitenoise.android.state.displayThumbnailRequestCurrent
import dev.ipf.whitenoise.android.state.hostHoldsOriginal
import dev.ipf.whitenoise.android.state.keepsDisplayThumbnail
import dev.ipf.whitenoise.android.state.mediaCacheKey
import dev.ipf.whitenoise.android.state.persistDisplayThumbnail
import dev.ipf.whitenoise.android.state.readDisplayThumbnail
import dev.ipf.whitenoise.android.state.removesDisplayThumbnail
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference

/** Tags the still on a file card. */
internal const val HTML_FILE_STILL_TEST_TAG = "html_file_still"

/** How soon a card asks again whether its still may be shown, and how far that wait grows. */
private const val FIRST_RETRY_MILLIS = 250L
private const val LONGEST_RETRY_MILLIS = 30_000L

/** What a card shows of an opened page: its still, or only the still's place while [bitmap] is read. */
internal data class HtmlStillFrame(
    val bitmap: Bitmap?,
    val aspect: Float = bitmap?.let { it.width.toFloat() / it.height } ?: HTML_STILL_ASPECT,
)

/**
 * The still on one HTML file's card. Chat only shows it: [capture] copies it from the reader once, when the user opens
 * the file.
 */
@Stable
internal class HtmlFileStill(
    private val target: FileCardTarget,
    private val scope: CoroutineScope,
    private val capture: suspend (WebView) -> Bitmap? = ::captureHtmlStill,
) {
    private val controller = target.controller
    private val appState = controller.appState
    private val presentation = controller.attachmentPresentation
    private var saving: Job? = null
    private var copying: WebView? = null
    private val removed = target.stillRequest()?.let { appState.displayThumbnails.watchRemoval(it.source) } ?: { true }

    /** What the card shows of the page, or null for the plain card, which stays until the chat is opened again. */
    var frame by mutableStateOf(initialFrame())
        private set

    /**
     * A still already in memory shows on the card's first frame. A stored one gets its place then, in its own shape.
     * One saved since the chat was opened, or stored without its shape, is not shown, so nothing on screen moves.
     */
    private fun initialFrame(): HtmlStillFrame? {
        val key = key()?.takeUnless { it in presentation.plainHtmlCards } ?: return null
        val shape = appState.displayThumbnails.shapeOf(key)
        val pending = target.pendingStill(key)?.takeUnless { it.visit === presentation.visit }
        val first = (inMemory() ?: pending?.bitmap)?.let(::HtmlStillFrame) ?: shape?.let { HtmlStillFrame(null, it) }
        if (first == null) presentation.plainHtmlCards += key
        return first
    }

    /** The name of this file's still in memory and in the store, or null without an account. */
    private fun key() =
        controller.boundAccountRef?.let {
            mediaCacheKey(it, controller.group.groupIdHex, target.messageIdHex, target.attachmentIndex)
        }

    /** The still that memory has now. */
    private fun inMemory() = controller.thumbnailEntryFor(target.messageIdHex, target.attachmentIndex)?.bitmap

    /**
     * Reads a stored still into its place. As with a photo, what the card shows then stays, also when memory lets go of
     * it or its old file is cleaned up. Clear cache, expiry, deletion and leaving the account end it. A place that is
     * still empty asks again, ever more rarely, for as long as the card is shown.
     */
    suspend fun follow() =
        coroutineScope {
            val store = appState.displayThumbnails
            val retries = MutableStateFlow(0)
            var retryPending = false
            var wait = FIRST_RETRY_MILLIS
            val changes =
                combine(appState.mediaThumbnailRevision, appState.mediaCacheRevision, store.removals) { _, _, _ -> }
            combine(changes, retries) { _, _ -> }
                .conflate()
                .collect {
                    if (frame == null) return@collect
                    val next = if (removed()) null else currentFrame()
                    frame = if (removed()) forgotten() else next
                    if (frame?.bitmap != null || frame == null || retryPending) return@collect
                    retryPending = true
                    launch {
                        delay(wait)
                        wait = (wait * 2).coerceAtMost(LONGEST_RETRY_MILLIS)
                        retryPending = false
                        retries.value++
                    }
                }
        }

    /** Memory is cleared before the store is, so a card can read its still back in between. That copy goes here. */
    private fun forgotten(): HtmlStillFrame? {
        key()?.let { key ->
            presentation.plainHtmlCards += key
            if (inMemory() != null && !target.hasStoredStill()) appState.removeMediaMemoryCacheEntry(key)
        }
        return null
    }

    /** The still, or its place for as long as nobody can tell yet whether the file may still be shown. */
    @Suppress("ReturnCount") // Exit at each cache and ownership boundary.
    private suspend fun currentFrame(): HtmlStillFrame? {
        val request = target.stillRequest() ?: return null
        (frame?.bitmap ?: inMemory())?.let { return HtmlStillFrame(it) }
        awaitInFlightDisplayThumbnailWarm(controller, target.messageIdHex, target.attachmentIndex)
        inMemory()?.let { return HtmlStillFrame(it) }
        val state = target.phase() ?: return frame
        if (!appState.displayThumbnailRequestCurrent(request)) return frame
        if (state.removesDisplayThumbnail()) return forgotten()
        val still = appState.readDisplayThumbnail(request, 0, state)
        if (!appState.displayThumbnailRequestCurrent(request)) return frame
        if (still != null) {
            target.publishStill(still, request)
            return HtmlStillFrame(still.bitmap)
        }
        if (!target.hasStoredStill()) return forgotten()
        val backed =
            withContext(Dispatchers.IO) {
                runCatchingCancellable {
                    state.keepsDisplayThumbnail { appState.hostHoldsOriginal(request.source.attachmentKey) }
                }.getOrNull()
            }
        return if (backed == false && appState.displayThumbnailRequestCurrent(request)) forgotten() else frame
    }

    /** What the reader does with the page it has drawn, or null when no still is needed. */
    fun saver(current: () -> Boolean): HtmlPageDrawn? {
        val key = key() ?: return null
        if (target.hasStoredStill() || target.pendingStill(key) != null) return null
        return { page, copied -> save(page, current, copied) }
    }

    /**
     * Keeps the top of the page the reader has just drawn, unless there already is a still or the file is no longer
     * [current]. A page of one colour shows nothing, so its card stays plain. The card owns the work: once [copied],
     * the still is saved even if the reader closes. Without one, the next opening tries again.
     */
    fun save(
        page: WebView,
        current: () -> Boolean,
        copied: () -> Unit = {},
    ) {
        val key = key() ?: return copied()
        val request = if (current() && !target.hasStoredStill()) target.stillRequest() else null
        if (request == null || target.pendingStill(key) != null || !beginCopy(page)) return copied()
        val visit = presentation.visit
        saving =
            scope.launch {
                val still = copy(page, copied)?.takeIf { current() } ?: return@launch
                appState.mutationsScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    saveFinished(still, key, PendingHtmlStill(request, visit))
                }
            }
    }

    /** A new view takes over a detached view's copy. Once pixels are copied, the save keeps its spot. */
    private fun beginCopy(page: WebView): Boolean {
        if (saving?.isActive == true) {
            val predecessor = copying
            if (predecessor == null || predecessor === page || predecessor.isAttachedToWindow) return false
            saving?.cancel()
        }
        copying = page
        return true
    }

    /** Gives the reader its view back as soon as the copy ends or is cancelled. */
    private suspend fun copy(
        page: WebView,
        copied: () -> Unit,
    ): Bitmap? =
        try {
            capture(page)
        } finally {
            if (copying === page) copying = null
            copied()
        }

    /** Saves the finished still. Memory follows the store and stays scoped to the current account. */
    private suspend fun saveFinished(
        still: Bitmap,
        key: String,
        pending: PendingHtmlStill,
    ) {
        val request = pending.request
        if (!appState.displayThumbnailRequestCurrent(request) || target.pendingStill(key) != null) return
        appState.displayThumbnailWrites.pendingHtmlStills[key] = pending
        try {
            val finished =
                withContext(Dispatchers.Default) { still.takeUnless { it.isOneColour() }?.finished() } ?: return
            if (!appState.displayThumbnailRequestCurrent(request)) return
            pending.bitmap = finished
            appState.persistDisplayThumbnail(request, WeakReference(finished), HTML_STILL_EDGE_PX)
            if (target.hasStoredStill() && appState.displayThumbnailRequestCurrent(request)) {
                target.publishStill(MediaThumbnail(finished, HTML_STILL_EDGE_PX), request)
            }
        } finally {
            appState.displayThumbnailWrites.pendingHtmlStills.remove(key, pending)
        }
    }
}

/** A write with a current account and cache token can supply the frame for a new visit. */
private fun FileCardTarget.pendingStill(key: String) =
    controller.appState.displayThumbnailWrites.pendingHtmlStills[key]?.takeIf {
        controller.appState.displayThumbnailRequestCurrent(it.request)
    }

/** What is known of the file itself, or null while that is unknown. */
private suspend fun FileCardTarget.phase() = controller.displayAttachmentNativeState(messageIdHex, attachmentIndex)

/** Puts [still] into memory, where every card of this file finds it. */
private fun FileCardTarget.publishStill(
    still: MediaThumbnail,
    request: DisplayThumbnailRequest,
) = controller.cachePersistedThumbnail(messageIdHex, attachmentIndex, still, request)

/** Names this file's entry in the encrypted store, or null when it has none to offer. */
private fun FileCardTarget.stillRequest() = controller.displayThumbnailRequest(messageIdHex, attachmentIndex, reference)

/** True when the store has a still, with its shape, for the card of this HTML file. Reads no disk. */
internal fun ConversationController.hasStoredStill(
    messageIdHex: String,
    attachmentIndex: Int,
): Boolean =
    boundAccountRef?.let { account ->
        appState.displayThumbnails.shapeOf(mediaCacheKey(account, group.groupIdHex, messageIdHex, attachmentIndex))
    } != null

/** See [ConversationController.hasStoredStill]. */
private fun FileCardTarget.hasStoredStill() = controller.hasStoredStill(messageIdHex, attachmentIndex)

/** The HTML files of [record], whose cards show a still once they were opened. */
internal fun htmlFileFrames(record: TimelineMessageRecordFfi) =
    MessageAttachments.accepted(record.media).asSequence().filter { (_, reference) ->
        attachmentReaderTarget(reference.mediaType, reference.fileName)?.documentKind == DocumentAttachmentKind.Html
    }

/** The still of [target] when it is an HTML file, otherwise null, which keeps today's card. */
@Composable
internal fun rememberHtmlFileStill(
    target: FileCardTarget,
    kind: DocumentAttachmentKind?,
): HtmlFileStill? {
    if (kind != DocumentAttachmentKind.Html) return null
    val scope = rememberCoroutineScope()
    val still = remember(target, target.controller.attachmentPresentation.visit) { HtmlFileStill(target, scope) }
    LaunchedEffect(still) { still.follow() }
    return still
}
