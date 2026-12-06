package dev.ipf.whitenoise.android.ui.conversation.share

import android.content.Context
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.maplibre.android.MapLibre
import org.maplibre.android.module.http.HttpRequestUtil
import org.maplibre.android.offline.OfflineManager

/** A generic agent so tile requests do not name the app or its version. */
private const val PICKER_MAP_USER_AGENT = "MapLibre"
private const val HTTP_FORBIDDEN = 403

private val TILE_PATH = Regex("""^/planet/[^/]+/(\d+)/\d+/\d+\.pbf$""")

/**
 * Whether the picker may send [url]. Only HTTPS requests to [PICKER_MAP_HOST] pass, and a vector
 * tile passes only at or below [PICKER_MAX_TILE_ZOOM], so a deeper zoom can never narrow the area
 * the server sees.
 */
internal fun isAllowedPickerMapRequest(url: HttpUrl): Boolean {
    if (!url.isHttps || url.host != PICKER_MAP_HOST || url.port != HTTPS_PORT) return false
    val tileZoom = TILE_PATH.matchEntire(url.encodedPath)?.groupValues?.get(1)
    return tileZoom == null || (tileZoom.toIntOrNull() ?: Int.MAX_VALUE) <= PICKER_MAX_TILE_ZOOM
}

private const val HTTPS_PORT = 443

/** Refuses requests outside the picker's endpoint set locally and strips identifying headers. */
internal class PickerMapRequestPolicy : Interceptor {
    @Suppress("MissingUseCall") // OkHttp hands the returned response, and its body, to the caller to close.
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (!isAllowedPickerMapRequest(request.url)) {
            return Response
                .Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(HTTP_FORBIDDEN)
                .message("Blocked by the location picker")
                .body(ByteArray(0).toResponseBody())
                .build()
        }
        return chain.proceed(
            request
                .newBuilder()
                .removeHeader("Referer")
                .removeHeader("Cookie")
                .header("User-Agent", PICKER_MAP_USER_AGENT)
                .build(),
        )
    }
}

private object PickerMapRuntime {
    @Volatile private var initialized = false

    @Synchronized
    fun ensure(context: Context) {
        if (initialized) return
        val app = context.applicationContext
        MapLibre.getInstance(app)
        HttpRequestUtil.setLogEnabled(false)
        HttpRequestUtil.setPrintRequestUrlOnFailure(false)
        HttpRequestUtil.setOkHttpClient(
            OkHttpClient
                .Builder()
                .cache(null)
                .addInterceptor(PickerMapRequestPolicy())
                .build(),
        )
        // No map data is kept on the device: a zero-size ambient cache holds tiles only in memory.
        OfflineManager.getInstance(app).setMaximumAmbientCacheSize(0, IgnoreFileSourceResult)
        initialized = true
    }
}

private object IgnoreFileSourceResult : OfflineManager.FileSourceCallback {
    override fun onSuccess() = Unit

    // The cache limit is best effort: a failure leaves at most MapLibre's default cache in place.
    override fun onError(message: String) = Unit
}

/** Prepares the map renderer once per process with the picker's network policy and no tile cache. */
internal fun ensurePickerMapRuntime(context: Context) = PickerMapRuntime.ensure(context)
