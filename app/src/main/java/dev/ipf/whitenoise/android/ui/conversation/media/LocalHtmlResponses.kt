package dev.ipf.whitenoise.android.ui.conversation.media

import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection.HTTP_FORBIDDEN
import java.net.HttpURLConnection.HTTP_OK

/** The answer to every request that is not the page itself or one of its pictures. */
internal fun deniedHtmlResponse() =
    WebResourceResponse(
        "text/plain",
        "UTF-8",
        HTTP_FORBIDDEN,
        "Forbidden",
        emptyMap(),
        ByteArrayInputStream(byteArrayOf()),
    )

/** One of this page's re-encoded pictures for a GET of its exact address inside the page, and a refusal otherwise. */
internal fun LocalHtmlDocument.pictureResponse(request: WebResourceRequest?): WebResourceResponse {
    val picture =
        request
            ?.takeIf { !it.isForMainFrame && it.method == "GET" }
            ?.let { pictures[it.url.toString()] }
            ?: return deniedHtmlResponse()
    return WebResourceResponse(
        picture.mimeType,
        null,
        HTTP_OK,
        "OK",
        mapOf("Cache-Control" to "no-store", "X-Content-Type-Options" to "nosniff"),
        ByteArrayInputStream(picture.bytes),
    )
}
