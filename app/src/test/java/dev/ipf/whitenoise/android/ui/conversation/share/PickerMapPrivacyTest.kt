package dev.ipf.whitenoise.android.ui.conversation.share

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The picker's map talks only to its tile host, never below the zoom cap, and stores nothing. */
class PickerMapPrivacyTest {
    private val palette = PickerMapPalette(1, 2, 3, 4, 5, 6, 7, 8, 9)

    /** Tiles at or above the cap's resolution pass; deeper tiles and other hosts never leave the app. */
    @Test
    fun onlyCappedTilesOnTheTileHostAreAllowed() {
        assertTrue(allowed("https://$PICKER_MAP_HOST/planet"))
        assertTrue(allowed("https://$PICKER_MAP_HOST/planet/20261201_001001_pt/14/8800/5373.pbf"))
        assertTrue(allowed("https://$PICKER_MAP_HOST/fonts/Noto%20Sans%20Regular/0-255.pbf"))
        assertFalse(allowed("https://$PICKER_MAP_HOST/planet/20261201_001001_pt/15/17600/10746.pbf"))
        assertFalse(allowed("http://$PICKER_MAP_HOST/planet"))
        assertFalse(allowed("https://$PICKER_MAP_HOST:8443/planet"))
        assertFalse(allowed("https://tile.openstreetmap.org/14/8800/5373.png"))
        assertFalse(allowed("https://evil.$PICKER_MAP_HOST.example/planet"))
        assertFalse(allowed("https://$PICKER_MAP_HOST/custom/15/17600/10746.pbf"))
        assertFalse(allowed("https://$PICKER_MAP_HOST/planet/20261201_001001_pt/15/17600/10746.mvt"))
        assertFalse(allowed("https://$PICKER_MAP_HOST/styles/liberty"))
        assertFalse(allowed("https://$PICKER_MAP_HOST/"))
    }

    /** A TileJSON template could move finer tile coordinates into the query, so any query is refused. */
    @Test
    fun queryOrFragmentCannotCarryFinerTiles() {
        assertFalse(allowed("https://$PICKER_MAP_HOST/planet/v/14/0/0.pbf?z=18&x=140821&y=85975"))
        assertFalse(allowed("https://$PICKER_MAP_HOST/planet/v/14/0/0.pbf?"))
        assertFalse(allowed("https://$PICKER_MAP_HOST/planet?z=18"))
        assertFalse(allowed("https://$PICKER_MAP_HOST/fonts/Noto%20Sans%20Regular/0-255.pbf?x=1"))
        assertFalse(allowed("https://$PICKER_MAP_HOST/planet/v/14/0/0.pbf#18/140821/85975"))
    }

    /** A blocked request is answered locally, and an allowed one carries no identifying headers. */
    @Test
    fun policyAnswersBlockedRequestsLocallyAndStripsIdentifyingHeaders() {
        var sent: Request? = null
        val client =
            OkHttpClient
                .Builder()
                .addInterceptor(PickerMapRequestPolicy())
                .addInterceptor { chain ->
                    sent = chain.request()
                    Response
                        .Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(ByteArray(0).toResponseBody())
                        .build()
                }.build()

        val blocked = client.newCall(request("https://$PICKER_MAP_HOST/planet/v/16/1/1.pbf")).execute()
        assertEquals(403, blocked.code)
        assertNull("a blocked request never reaches the network", sent)

        client.newCall(request("https://$PICKER_MAP_HOST/planet/v/14/1/1.pbf")).execute().close()
        val headers = checkNotNull(sent).headers
        assertEquals("MapLibre", headers["User-Agent"])
        assertNull(headers["Referer"])
        assertNull(headers["Cookie"])
    }

    /** The in-app style names one vector source and one font source on the tile host, nothing else. */
    @Test
    fun onlineStyleUsesOnlyTheTileHost() {
        val style = JSONObject(pickerMapStyleJson(palette, online = true))
        assertFalse("no sprite sheet is fetched", style.has("sprite"))
        assertTrue(style.getString("glyphs").startsWith("https://$PICKER_MAP_HOST/"))
        val sources = style.getJSONObject("sources")
        assertEquals(1, sources.length())
        val source = sources.getJSONObject(sources.keys().next())
        assertEquals("vector", source.getString("type"))
        assertTrue(source.getString("url").toHttpUrl().let(::isAllowedPickerMapRequest))
        assertEquals("the style caps the source zoom", PICKER_MAX_TILE_ZOOM, source.getInt("maxzoom"))
    }

    /** Without a data connection the style has no sources, so the map makes no requests. */
    @Test
    fun offlineStyleHasNoSources() {
        val style = JSONObject(pickerMapStyleJson(palette, online = false))
        assertEquals(0, style.getJSONObject("sources").length())
        assertFalse(style.has("glyphs"))
        assertFalse(style.has("sprite"))
    }

    /** Theme colors keep their alpha channel and use a locale-independent decimal point. */
    @Test
    fun cssColorKeepsAlpha() {
        assertEquals("rgba(18, 52, 86, 0.502)", cssColor(0x80123456.toInt()))
        assertEquals("rgba(255, 255, 255, 1.000)", cssColor(-1))
    }

    /** The client handed to MapLibre keeps no HTTP cache, follows no redirect and applies the policy. */
    @Test
    fun mapClientCachesNothingAndRefusesRedirects() {
        val client = pickerMapHttpClient()
        assertNull(client.cache)
        assertFalse(client.followRedirects)
        assertFalse(client.followSslRedirects)
        assertTrue(client.interceptors.any { it is PickerMapRequestPolicy })
    }

    private fun allowed(url: String) = isAllowedPickerMapRequest(url.toHttpUrl())

    private fun request(url: String) =
        Request
            .Builder()
            .url(url)
            .header("Referer", "https://example.invalid/")
            .header("Cookie", "session=1")
            .header("User-Agent", "WhiteNoise/1.0")
            .build()
}
