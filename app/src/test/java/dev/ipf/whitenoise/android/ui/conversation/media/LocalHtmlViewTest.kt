package dev.ipf.whitenoise.android.ui.conversation.media

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Exercises the actual AndroidView boundary; Chromium networking still requires device evidence. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@Suppress("DEPRECATION")
class LocalHtmlViewTest {
    @get:Rule val compose = createComposeRule()

    /** The browser has no abilities beyond showing the page. */
    @Test
    fun capabilitiesNavigationAndDisposalFailClosed() {
        val document = runBlocking { LocalHtmlPolicy.sanitize("<a href=https://example.org/>Open</a>") }
        val shown = mutableStateOf(true)
        val links = mutableListOf<String>()
        var root: View? = null
        var unavailable = false
        compose.setContent {
            val view = LocalView.current
            SideEffect { root = view.rootView }
            if (shown.value) LocalHtmlView(document, onLink = links::add, onUnavailable = { unavailable = true })
        }
        val browser =
            compose.runOnIdle {
                assertFalse(unavailable)
                checkNotNull(findBrowser(checkNotNull(root)))
            }
        compose.runOnIdle {
            assertNoAbilities(browser.settings)
            val shadow = shadowOf(browser)
            assertNull(shadow.lastLoadDataWithBaseURL.baseUrl)
            assertEquals(document.html, shadow.lastLoadDataWithBaseURL.data)
            val client = shadow.webViewClient
            // Only the document itself, a single main-frame data: GET, is ever served.
            val subframe = request("data:text/html,x", mainFrame = false)
            assertEquals(403, client.shouldInterceptRequest(browser, subframe)!!.statusCode)
            val post = request("data:text/html,x", method = "POST")
            assertEquals(403, client.shouldInterceptRequest(browser, post)!!.statusCode)
            assertNull(client.shouldInterceptRequest(browser, request("DATA:text/html,x")))
            assertEquals(403, client.shouldInterceptRequest(browser, request("data:text/html,x"))!!.statusCode)
            for (url in listOf("https://example.org/", "file:///secret", "content://secret", "wn-document-link:0")) {
                val response = client.shouldInterceptRequest(browser, request(url))
                assertEquals(403, response!!.statusCode)
                assertEquals(-1, response.data.read())
                assertTrue(response.responseHeaders.isEmpty())
            }
            assertTrue(client.shouldOverrideUrlLoading(browser, request("https://example.org/")))
            assertTrue(client.shouldOverrideUrlLoading(browser, request("wn-document-link:0", gesture = false)))
            assertTrue(client.shouldOverrideUrlLoading(browser, request("wn-document-link:0", redirect = true)))
            assertTrue(client.shouldOverrideUrlLoading(browser, request("wn-document-link:0", mainFrame = false)))
            assertTrue(client.shouldOverrideUrlLoading(browser, request("wn-document-link:9")))
            assertTrue(links.isEmpty())
            assertTrue(client.shouldOverrideUrlLoading(browser, request("wn-document-link:0")))
            assertEquals(listOf("https://example.org/"), links)
            assertFalse(browser.isLongClickable)
            assertNull(browser.startActionMode(null))
            assertNull(browser.startActionMode(null, android.view.ActionMode.TYPE_FLOATING))
            assertFalse(shadow.webChromeClient.onCreateWindow(browser, true, true, null))
            shown.value = false
        }
        compose.waitForIdle()
        compose.runOnIdle { assertTrue(shadowOf(browser).wasDestroyCalled()) }
    }

    /** The browser gets exactly the picture this app encoded, for exactly its address. Other requests get nothing. */
    @Test
    fun onlyExactPictureRequestsAreAnswered() {
        val origin = newHtmlPictureOrigin()
        val picture = checkNotNull(ReencodedPicture.of(Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888), 10_000))
        val document =
            runBlocking {
                LocalHtmlPolicy
                    .sanitize("<img src='$origin/0'><img src='$origin/1'>", origin, lifted = 2)
                    .withPictures(mapOf("0" to picture), emptySet(), emptySet(), HtmlPictureLabels("a", "b", "c"))
            }
        var root: View? = null
        compose.setContent {
            val view = LocalView.current
            SideEffect { root = view.rootView }
            LocalHtmlView(document, onLink = {}, onUnavailable = {})
        }
        compose.runOnIdle {
            val browser = checkNotNull(findBrowser(checkNotNull(root)))
            val client = shadowOf(browser).webViewClient
            val answer = client.shouldInterceptRequest(browser, request("$origin/0", mainFrame = false))!!
            assertEquals(200, answer.statusCode)
            assertEquals(picture.mimeType, answer.mimeType)
            assertArrayEquals(picture.bytes, answer.data.readBytes())
            // A Link header could make the browser connect, so an answer never has more than these.
            val headers = mapOf("Cache-Control" to "no-store", "X-Content-Type-Options" to "nosniff")
            assertEquals(headers, answer.responseHeaders)
            for (refused in listOf(
                request("$origin/0"),
                request("$origin/0", mainFrame = false, method = "POST"),
                request("$origin/0", mainFrame = false, method = "HEAD"),
                request("$origin/1", mainFrame = false),
                request("$origin/0?x", mainFrame = false),
                request("$origin/", mainFrame = false),
                request("${origin.replace("https", "http")}/0", mainFrame = false),
                request("${newHtmlPictureOrigin()}/0", mainFrame = false),
                request("https://example.org/0", mainFrame = false),
            )) {
                val response = client.shouldInterceptRequest(browser, refused)!!
                assertEquals(refused.url.toString(), 403, response.statusCode)
                assertEquals(-1, response.data.read())
            }
            assertEquals(403, client.shouldInterceptRequest(browser, "$origin/0")!!.statusCode)
        }
    }

    /** Chromium can paint past the WebView until its first full frame, the controls above must stay visible. */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun pagePaintStaysInsideItsBounds() {
        val document = runBlocking { LocalHtmlPolicy.sanitize("<p>Short page</p>") }
        var root: View? = null
        compose.setContent {
            val view = LocalView.current
            SideEffect { root = view }
            Column(Modifier.size(100.dp)) {
                Spacer(Modifier.size(100.dp, 40.dp).background(Color.Blue))
                LocalHtmlView(document, Modifier.size(100.dp, 60.dp), onLink = {}, onUnavailable = {})
            }
        }
        compose.runOnIdle {
            val host = checkNotNull(root)
            checkNotNull(findBrowser(host)).foreground = OverflowingPaint
            val image = Bitmap.createBitmap(host.width, host.height, Bitmap.Config.ARGB_8888)
            host.draw(Canvas(image))
            val density = host.resources.displayMetrics.density
            assertEquals(android.graphics.Color.BLUE, image.getPixel((50 * density).toInt(), (20 * density).toInt()))
            assertEquals(android.graphics.Color.RED, image.getPixel((50 * density).toInt(), (70 * density).toInt()))
        }
    }

    /** Fills everything the canvas allows, as a WebView does before its first full frame. */
    private object OverflowingPaint : Drawable() {
        /** Paints the whole clip, not only the drawable's bounds. */
        override fun draw(canvas: Canvas) = canvas.drawColor(android.graphics.Color.RED)

        /** Unused, the paint is always opaque. */
        override fun setAlpha(alpha: Int) = Unit

        /** Unused, the test compares one exact colour. */
        override fun setColorFilter(colorFilter: ColorFilter?) = Unit

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.OPAQUE
    }

    private fun findBrowser(view: View): WebView? {
        if (view is WebView) return view
        return findChildBrowser(view)
    }

    private fun findChildBrowser(view: View): WebView? {
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) findBrowser(view.getChildAt(index))?.let { return it }
        }
        return null
    }

    /** Settings that leave the browser with nothing but the page it was given. */
    private fun assertNoAbilities(settings: WebSettings) {
        assertFalse(settings.javaScriptEnabled)
        assertFalse(settings.domStorageEnabled)
        assertFalse(settings.allowFileAccess)
        assertFalse(settings.allowContentAccess)
        assertFalse(settings.allowFileAccessFromFileURLs)
        assertFalse(settings.allowUniversalAccessFromFileURLs)
        assertTrue(settings.blockNetworkLoads)
        // Pictures may paint, but only from answers of this app: blockNetworkLoads keeps the network closed.
        assertFalse(settings.blockNetworkImage)
        assertTrue(settings.loadsImagesAutomatically)
        assertEquals(WebSettings.LOAD_NO_CACHE, settings.cacheMode)
        assertFalse(settings.safeBrowsingEnabled)
    }

    private fun request(
        value: String,
        gesture: Boolean = true,
        redirect: Boolean = false,
        mainFrame: Boolean = true,
        method: String = "GET",
    ) = object : WebResourceRequest {
        override fun getUrl(): Uri = Uri.parse(value)

        override fun isForMainFrame(): Boolean = mainFrame

        override fun isRedirect(): Boolean = redirect

        override fun hasGesture(): Boolean = gesture

        override fun getMethod(): String = method

        override fun getRequestHeaders(): Map<String, String> = emptyMap()
    }
}
