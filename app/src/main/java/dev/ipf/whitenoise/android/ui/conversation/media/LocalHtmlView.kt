package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.graphics.Color
import android.net.http.SslError
import android.os.Message
import android.view.ActionMode
import android.view.KeyEvent
import android.view.MotionEvent
import android.webkit.ClientCertRequest
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.HttpAuthHandler
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.doOnLayout
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The only browser entry point: receives a fresh-tree projection, never sender HTML. [onDrawn] gets the browser once it
 * can draw the page, still at the top, before an earlier reading position is restored. [onBrowser] attaches the
 * optional capture cover after the browser is created.
 */
@Suppress("DEPRECATION", "FunctionNaming")
@Composable
internal fun LocalHtmlView(
    document: LocalHtmlDocument,
    modifier: Modifier = Modifier,
    onLink: (String) -> Unit,
    onUnavailable: () -> Unit,
    onBrowser: ((HtmlPageBrowser) -> Unit)? = null,
    onDrawn: ((WebView) -> Unit)? = null,
) {
    val context = LocalContext.current
    val fontScale = LocalDensity.current.fontScale
    val drawn by rememberUpdatedState(onDrawn)
    val reading = remember { ReadingPosition() }
    val view =
        remember(document, fontScale) {
            var created: WebView? = null
            // loadDataWithBaseURL arrives as one main-frame data: request. Later ones get a picture or are refused.
            val documentPending = AtomicBoolean(true)
            runCatching {
                HtmlPageBrowser(context).also { created = it }.apply {
                    setBackgroundColor(Color.BLACK)
                    settings.apply {
                        javaScriptEnabled = false
                        javaScriptCanOpenWindowsAutomatically = false
                        domStorageEnabled = false
                        databaseEnabled = false
                        allowFileAccess = false
                        allowContentAccess = false
                        allowFileAccessFromFileURLs = false
                        allowUniversalAccessFromFileURLs = false
                        blockNetworkLoads = true
                        // Both only let the pictures answered below paint. blockNetworkLoads still stops the network.
                        blockNetworkImage = false
                        loadsImagesAutomatically = true
                        cacheMode = WebSettings.LOAD_NO_CACHE
                        safeBrowsingEnabled = false
                        setGeolocationEnabled(false)
                        setSupportMultipleWindows(false)
                        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                        mediaPlaybackRequiresUserGesture = true
                        builtInZoomControls = true
                        displayZoomControls = false
                        textZoom = (fontScale * 100).toInt()
                    }
                    CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
                    // Suppress browser selection/action mode, whose Open actions can bypass confirmation.
                    setOnLongClickListener { true }
                    isLongClickable = false
                    setDownloadListener { _, _, _, _, _ -> }
                    webChromeClient = LocalHtmlChromeClient()
                    webViewClient =
                        object : WebViewClient() {
                            /** Offers the page for its still, then returns to the last reading position. */
                            override fun onPageFinished(
                                view: WebView,
                                url: String?,
                            ) {
                                drawn?.let(view::afterDrawing)
                                reading.restore(view)
                            }

                            override fun shouldInterceptRequest(
                                view: WebView?,
                                request: WebResourceRequest?,
                            ): WebResourceResponse? =
                                document.pictureResponse(request).takeUnless {
                                    request != null &&
                                        request.isForMainFrame &&
                                        request.method == "GET" &&
                                        request.url.scheme.equals("data", ignoreCase = true) &&
                                        documentPending.compareAndSet(true, false)
                                }

                            override fun shouldInterceptRequest(
                                view: WebView?,
                                url: String?,
                            ): WebResourceResponse = deniedHtmlResponse()

                            override fun shouldOverrideUrlLoading(
                                view: WebView?,
                                request: WebResourceRequest,
                            ): Boolean {
                                if (request.isForMainFrame && request.hasGesture() && !request.isRedirect) {
                                    document.destination(request.url.toString())?.let(onLink)
                                }
                                return true
                            }

                            override fun shouldOverrideUrlLoading(
                                view: WebView?,
                                url: String?,
                            ): Boolean = true

                            override fun onReceivedSslError(
                                view: WebView?,
                                handler: SslErrorHandler,
                                error: SslError?,
                            ) = handler.cancel()

                            override fun onReceivedHttpAuthRequest(
                                view: WebView?,
                                handler: HttpAuthHandler,
                                host: String?,
                                realm: String?,
                            ) = handler.cancel()

                            override fun onReceivedClientCertRequest(
                                view: WebView?,
                                request: ClientCertRequest,
                            ) = request.cancel()

                            override fun onRenderProcessGone(
                                view: WebView?,
                                detail: RenderProcessGoneDetail?,
                            ): Boolean {
                                onUnavailable()
                                return true
                            }
                        }
                    loadDataWithBaseURL(null, document.html, "text/html", "UTF-8", null)
                }
            }.onFailure { created?.destroy() }.getOrNull()
        }
    DisposableEffect(view) {
        if (view == null) onUnavailable()
        onDispose {
            view?.let(reading::save)
            view?.release()
        }
    }
    // A replacement WebView needs a new host: AndroidView never reruns its factory.
    // A WebView can paint past its bounds until its first full frame, which would cover the viewer's controls.
    if (view != null) {
        key(view) {
            AndroidView(factory = { view.also { onBrowser?.invoke(it) } }, modifier = modifier.clipToBounds())
        }
    }
}

/** Refuses every permission, location, window and file that a page asks for. */
private class LocalHtmlChromeClient : WebChromeClient() {
    /** Denies camera, microphone and every other device access. */
    override fun onPermissionRequest(request: PermissionRequest) = request.deny()

    override fun onGeolocationPermissionsShowPrompt(
        origin: String,
        callback: GeolocationPermissions.Callback,
    ) = callback.invoke(origin, false, false)

    override fun onCreateWindow(
        view: WebView?,
        isDialog: Boolean,
        isUserGesture: Boolean,
        resultMsg: Message?,
    ): Boolean = false

    override fun onShowFileChooser(
        webView: WebView?,
        filePathCallback: android.webkit.ValueCallback<Array<android.net.Uri>>?,
        fileChooserParams: FileChooserParams?,
    ): Boolean {
        filePathCallback?.onReceiveValue(null)
        return true
    }
}

/** The browser of one page, without the actions that text selection offers. */
internal class HtmlPageBrowser(
    context: Context,
) : WebView(context) {
    /**
     * True once the page receives input that can move it. A part of the page can scroll without changing the
     * browser's own position.
     */
    var touched = false
        private set

    /** A capture-only page sends the gesture to the interactive browser underneath it. */
    var forwardTouch: ((MotionEvent) -> Unit)? = null

    /** A capture-only page sends wheel and trackpad scrolls to the interactive browser. */
    var forwardScroll: ((MotionEvent) -> Unit)? = null

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        touched = true
        val forward = forwardTouch ?: return super.dispatchTouchEvent(event)
        forward(event)
        return true
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.actionMasked != MotionEvent.ACTION_SCROLL) return super.dispatchGenericMotionEvent(event)
        touched = true
        val forward = forwardScroll ?: return super.dispatchGenericMotionEvent(event)
        forward(event)
        return true
    }

    /** A key can scroll or focus content inside the page before the browser updates its scroll position. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) touched = true
        return super.dispatchKeyEvent(event)
    }

    override fun startActionMode(callback: ActionMode.Callback?): ActionMode? = null

    override fun startActionMode(
        callback: ActionMode.Callback?,
        type: Int,
    ): ActionMode? = null
}

/** Calls [action] once this browser has a size and can draw the page it finished loading. */
private fun WebView.afterDrawing(action: (WebView) -> Unit) =
    doOnLayout {
        postVisualStateCallback(
            0,
            object : WebView.VisualStateCallback() {
                override fun onComplete(requestId: Long) = action(this@afterDrawing)
            },
        )
    }

/** Ends this browser, which cannot be used again. */
private fun WebView.release() {
    stopLoading()
    removeAllViews()
    destroy()
}

/** Where the reader was in a page, so that the same page with its downloaded pictures opens there. Best effort only. */
@Suppress("DEPRECATION")
private class ReadingPosition {
    private var top = 0f
    private var left = 0f

    /** Remembers the position of [view], which is about to be replaced. */
    fun save(view: WebView) {
        top = view.scrollY / view.scale
        left = view.scrollX / view.scale
    }

    /** Scrolls [view] once its page is laid out. */
    fun restore(view: WebView) {
        if (top == 0f && left == 0f) return
        view.postVisualStateCallback(
            0,
            object : WebView.VisualStateCallback() {
                override fun onComplete(requestId: Long) = scroll(view)
            },
        )
    }

    private fun scroll(view: WebView) {
        // The browser does not limit this itself. Its page height can still be missing here.
        val end = view.contentHeight * view.scale - view.height
        val y = if (end > 0) minOf(top * view.scale, end) else top * view.scale
        view.scrollTo((left * view.scale).toInt(), y.toInt())
    }
}
