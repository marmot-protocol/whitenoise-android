package dev.ipf.whitenoise.android.ui.conversation.media

import android.view.MotionEvent
import android.view.View
import android.webkit.WebView
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.ui.common.formatFileSize
import dev.ipf.whitenoise.android.ui.openMarkdownLink
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Lends the HTML file to the reader for as long as `use` runs. */
internal typealias HtmlReaderSource = suspend (use: suspend (HtmlReaderBytes) -> Unit) -> Unit

/**
 * What the HTML reader's body and its dialogs share. The dialogs keep the app theme that the body overrides.
 *
 * [waitForCopyTimeout] suspends until the opening page's copy budget has elapsed.
 */
internal class HtmlReaderSession(
    val state: HtmlDocumentState,
    val waitForCopyTimeout: suspend (Long) -> Unit = { delay(it) },
) {
    var pendingLink by mutableStateOf<String?>(null)
    var namingWebsites by mutableStateOf(false)
    var requests by mutableIntStateOf(0)

    /** The opening page that needs no more copying, also after a look at the source. */
    var copiedPage by mutableStateOf<LocalHtmlDocument?>(null)

    /** The page as the file opened, while its copy is still wanted. */
    val pageToCopy: LocalHtmlDocument?
        get() = if (state.page == null) null else state.openingPage?.takeUnless { it === copiedPage }
}

/** One session per opened file, ended with the reader. */
@Composable
internal fun rememberHtmlReaderSession(
    account: String,
    source: String,
    actions: TextAttachmentNativeActions,
): HtmlReaderSession {
    val context = LocalContext.current
    val resources = LocalResources.current
    val labels =
        HtmlPictureLabels(
            download = stringResource(R.string.document_picture_download),
            retry = stringResource(R.string.retry),
        )
    return remember(actions) {
        HtmlReaderSession(
            HtmlDocumentState(
                account = account,
                file = source,
                labels = labels,
                isCurrent = actions::isCurrent,
                sourcePicture = { resources.getString(R.string.document_source_picture, formatFileSize(context, it)) },
            ),
        )
    }
}

/** Gets the browser that has drawn a page, and calls the function it is given once it needs the page no more. */
internal typealias HtmlPageDrawn = (WebView, () -> Unit) -> Unit

/** The longest time that a page which never draws keeps the reader from its download buttons and its pictures. */
private const val COVER_MILLIS = 3_000L

/** The Rendered and Source bodies of an HTML file. [onPageDrawn] gets the page as the file opened, once it is drawn. */
@Composable
@Suppress("FunctionNaming")
internal fun HtmlDocumentReader(
    session: HtmlReaderSession,
    name: String,
    sourceTab: Boolean,
    actions: TextAttachmentNativeActions,
    withHtmlBytes: HtmlReaderSource,
    retryLoad: ReaderLoadRetry,
    locked: () -> Boolean,
    onOpenExternal: (() -> Unit)?,
    onPageDrawn: HtmlPageDrawn? = null,
) {
    val state = session.state
    var generation by remember(session) { mutableIntStateOf(0) }
    LaunchedEffect(session, generation) {
        state.reset()
        runCatchingCancellable { withHtmlBytes(state::open) }.onFailure { state.fail(htmlReaderError(it)) }
        if (state.canDownload) session.requests++
    }
    val pageToCopy = if (onPageDrawn == null) null else session.pageToCopy
    LaunchedEffect(pageToCopy) {
        if (pageToCopy == null) return@LaunchedEffect
        session.waitForCopyTimeout(COVER_MILLIS)
        session.copiedPage = pageToCopy
    }
    HtmlPictureDownloads(session, actions, locked, copying = pageToCopy != null)
    val error = state.error
    val page = state.page
    val source = state.source
    when {
        sourceTab && source != null -> DocumentSource(source, name)
        error != null ->
            DocumentViewerError(
                error.message,
                if (error.retryable) ({ retryLoad { generation++ } }) else null,
                onOpenExternal,
            )
        page == null -> DocumentLoading()
        else -> RenderedHtml(session, page, actions, onPageDrawn)
    }
}

/**
 * The [page] in its browser. While [onPageDrawn] copies the page as the file opened, that page covers this one if it
 * differs: it has no download buttons, which chat could not offer. The cover only supplies pixels. The reader's
 * browser receives gestures so a swipe can stay in the same page, including inside a scrolling panel.
 */
@Composable
@Suppress("FunctionNaming")
private fun RenderedHtml(
    session: HtmlReaderSession,
    page: LocalHtmlDocument,
    actions: TextAttachmentNativeActions,
    onPageDrawn: HtmlPageDrawn?,
) {
    val state = session.state
    val opening = state.openingPage
    val drawn: ((WebView) -> Unit)? =
        onPageDrawn?.let { copy ->
            { view -> copy(view) { if (view.isAttachedToWindow) session.copiedPage = opening } }
        }
    val touch = remember(opening) { HtmlCoverTouch { session.copiedPage = opening } }
    val shown = touch.heldPage ?: page
    val needsCover = drawn != null && (session.pageToCopy != null || touch.heldPage != null)
    val cover = opening.takeIf { needsCover && it !== shown }
    Box(Modifier.fillMaxSize()) {
        LocalHtmlView(
            shown,
            Modifier.fillMaxSize(),
            onLink = { if (actions.isCurrent()) session.follow(it) },
            onUnavailable = { state.fail(HtmlReaderError.Unavailable) },
            onBrowser = { touch.attachReader(it, shown) },
            onDrawn = drawn.takeIf { shown === opening },
        )
        if (cover != null) {
            LocalHtmlView(
                cover,
                Modifier.fillMaxSize(),
                onLink = {},
                onUnavailable = { session.copiedPage = opening },
                onBrowser = touch::attachCover,
                onDrawn = drawn,
            )
        } else if (state.downloading) {
            HtmlPictureProgress(Modifier.align(Alignment.Center))
        }
    }
}

/** Hides the cover on first touch and keeps the browser it forwards to until the whole gesture ends. */
private class HtmlCoverTouch(
    private val stopCopy: () -> Unit,
) {
    var heldPage by mutableStateOf<LocalHtmlDocument?>(null)
        private set
    private var reader: WebView? = null
    private var readerPage: LocalHtmlDocument? = null
    private var receiving: WebView? = null

    /** The interactive page remains the touch target after the cover is removed. */
    fun attachReader(
        view: WebView,
        page: LocalHtmlDocument,
    ) {
        reader = view
        readerPage = page
    }

    /** Forward touch coordinates from the cover without exposing a second page to accessibility services. */
    fun attachCover(view: HtmlPageBrowser) {
        view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        view.isFocusable = false
        view.forwardScroll = { event ->
            view.alpha = 0f
            stopCopy()
            reader?.takeIf { it.isAttachedToWindow }?.dispatchGenericMotionEvent(event)
        }
        view.forwardTouch = { event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                receiving = reader?.takeIf { it.isAttachedToWindow }
                heldPage = readerPage
                view.alpha = 0f
                stopCopy()
            }
            // Both browsers fill the same box, so the cover's local coordinates are also the reader's.
            receiving?.takeIf { it.isAttachedToWindow }?.dispatchTouchEvent(event)
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                receiving = null
                heldPage = null
            }
        }
    }
}

/**
 * Asks before anything leaves the app: for a link its address, for a picture each website that was not allowed yet. A
 * picture whose own website is allowed needs no answer about the others.
 */
private fun HtmlReaderSession.follow(link: String) {
    if (!link.startsWith(HTML_PICTURES_LINK)) {
        pendingLink = link
    } else if (!state.downloading) {
        val picture = state.waiting.find { link == HTML_PICTURES_LINK + it.name } ?: return
        if (picture.website in state.websitesToAllow) namingWebsites = true else requests++
    }
}

/**
 * Runs each requested download only while the reader is open, on screen, unlocked and current. Losing any of those
 * cancels it, and coming back never restarts it. It waits for as long as the opening page is still [copying].
 */
@Composable
@Suppress("FunctionNaming")
private fun HtmlPictureDownloads(
    session: HtmlReaderSession,
    actions: TextAttachmentNativeActions,
    locked: () -> Boolean,
    copying: Boolean,
) {
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val waits by rememberUpdatedState(copying)
    LaunchedEffect(session, session.requests) {
        fun canDownload() = actions.isCurrent() && !locked() && lifecycle.isAtLeast(Lifecycle.State.STARTED)

        if (session.requests == 0) return@LaunchedEffect
        runWhile(::canDownload) {
            snapshotFlow { waits }.first { !it }
            if (canDownload()) session.state.download()
        }
    }
}

/** Runs [work] until it ends or [allowed], which reads snapshot state, turns false. */
internal suspend fun runWhile(
    allowed: () -> Boolean,
    work: suspend () -> Unit,
) = coroutineScope {
    if (!allowed()) return@coroutineScope
    val running = launch { work() }
    val guard =
        launch {
            snapshotFlow(allowed).first { !it }
            running.cancel()
        }
    running.join()
    guard.cancel()
}

/** Confirms a link, or the websites that pictures will be downloaded from. */
@Composable
@Suppress("FunctionNaming")
internal fun HtmlReaderDialogs(
    session: HtmlReaderSession,
    actions: TextAttachmentNativeActions,
) {
    val context = LocalContext.current
    session.pendingLink?.let { url ->
        DocumentLinkConfirmation(url, onDismiss = { session.pendingLink = null }, onConfirm = {
            session.pendingLink = null
            if (actions.isCurrent()) openMarkdownLink(context, url, null)
        })
    }
    if (session.namingWebsites) {
        HtmlPictureWebsites(
            websites = session.state.websitesToAllow,
            onDismiss = { session.namingWebsites = false },
            onConfirm = {
                session.namingWebsites = false
                session.state.allowWebsites()
                session.requests++
            },
        )
    }
}
