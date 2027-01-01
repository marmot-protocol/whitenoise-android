package dev.ipf.whitenoise.android.ui.conversation.share

import android.content.Context
import dev.ipf.whitenoise.android.core.applyAppNetworkPolicy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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

private const val TILEJSON_PATH = "/planet"
private val TILE_PATH = Regex("""^/planet/[^/]+/(\d+)/\d+/\d+\.pbf$""")
private val GLYPH_PATH = Regex("""^/fonts/[^/]+/\d+-\d+\.pbf$""")

/**
 * Whether the picker may send [url]. Only HTTPS requests to [PICKER_MAP_HOST] for the TileJSON, a
 * font range or a vector tile pass, and a tile passes only at or below [PICKER_MAX_TILE_ZOOM], so
 * no request can narrow the area the server sees. A query or fragment is refused because it could
 * carry finer tile coordinates than the path shows.
 */
internal fun isAllowedPickerMapRequest(url: HttpUrl): Boolean {
    val plainHttps = url.isHttps && url.host == PICKER_MAP_HOST && url.port == HTTPS_PORT
    if (!plainHttps || url.encodedQuery != null || url.encodedFragment != null) return false
    val path = url.encodedPath
    val tileZoom =
        TILE_PATH
            .matchEntire(path)
            ?.groupValues
            ?.get(1)
            ?.toIntOrNull()
    return path == TILEJSON_PATH || GLYPH_PATH.matches(path) || (tileZoom != null && tileZoom <= PICKER_MAX_TILE_ZOOM)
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

/** The client MapLibre uses for every map request: no HTTP cache, no redirects, the picker's policy. */
internal fun pickerMapHttpClient(): OkHttpClient =
    OkHttpClient
        .Builder()
        .applyAppNetworkPolicy()
        .cache(null)
        // A redirect would skip the request policy, so it fails instead.
        .followRedirects(false)
        .followSslRedirects(false)
        .addInterceptor(PickerMapRequestPolicy())
        .build()

private object PickerMapRuntime : OfflineManager.FileSourceCallback {
    private var initialized = false
    private var limitPending = false
    private val diskCacheOff = MutableStateFlow(false)

    /** True once MapLibre confirmed a zero-size ambient cache, so tiles stay only in memory. */
    val tileCacheDisabled: StateFlow<Boolean> = diskCacheOff.asStateFlow()

    @Synchronized
    fun ensure(context: Context) {
        val app = context.applicationContext
        if (!initialized) {
            MapLibre.getInstance(app)
            HttpRequestUtil.setLogEnabled(false)
            HttpRequestUtil.setPrintRequestUrlOnFailure(false)
            HttpRequestUtil.setOkHttpClient(pickerMapHttpClient())
            initialized = true
        }
        if (diskCacheOff.value || limitPending) return
        // The map stays offline until this succeeds; a failure is retried the next time the picker opens.
        limitPending = true
        OfflineManager.getInstance(app).setMaximumAmbientCacheSize(0, this)
    }

    @Synchronized
    override fun onSuccess() {
        limitPending = false
        diskCacheOff.value = true
    }

    @Synchronized
    override fun onError(message: String) {
        limitPending = false
    }
}

/**
 * Prepares the map renderer with the picker's network policy and requests a zero-size tile cache.
 * Until [pickerMapTileCacheDisabled] is true the picker must not load map data.
 */
internal fun ensurePickerMapRuntime(context: Context) = PickerMapRuntime.ensure(context)

internal val pickerMapTileCacheDisabled: StateFlow<Boolean> get() = PickerMapRuntime.tileCacheDisabled
