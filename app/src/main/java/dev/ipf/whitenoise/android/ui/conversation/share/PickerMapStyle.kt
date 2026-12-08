package dev.ipf.whitenoise.android.ui.conversation.share

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** The only host the location picker may contact: OpenFreeMap's vector tiles and fonts. */
internal const val PICKER_MAP_HOST = "tiles.openfreemap.org"

/**
 * The highest tile zoom the picker ever requests. One zoom-14 tile spans about 2.4 km at the
 * equator and 1.5 km at 50° latitude; the renderer overzooms these tiles for street-level views, so
 * the tile server learns which of these tiles are on screen, never the picked point. A view across a
 * tile edge fetches two or four tiles, which narrows the viewed area to about one screen.
 */
internal const val PICKER_MAX_TILE_ZOOM = 14

private const val TILEJSON_URL = "https://$PICKER_MAP_HOST/planet"
private const val GLYPHS_URL = "https://$PICKER_MAP_HOST/fonts/{fontstack}/{range}.pbf"
internal const val PICKER_MAP_SOURCE = "openmaptiles"
private const val STYLE_SPEC_VERSION = 8

private const val ALPHA_SHIFT = 24
private const val RED_SHIFT = 16
private const val GREEN_SHIFT = 8
private const val CHANNEL_MASK = 0xFF
private const val CHANNEL_MAX = 255.0

/** Map colors taken from the app theme, as ARGB integers. */
internal data class PickerMapPalette(
    val background: Int,
    val water: Int,
    val park: Int,
    val building: Int,
    val minorRoad: Int,
    val majorRoad: Int,
    val boundary: Int,
    val label: Int,
    val labelHalo: Int,
)

/**
 * Builds the picker's map style. It is written here rather than downloaded so the endpoint set is
 * fixed in the app: one vector source and one font source, both on [PICKER_MAP_HOST], with no
 * sprites, raster imagery or style URL. With [online] false the style has no sources at all and
 * makes no requests.
 */
internal fun pickerMapStyleJson(
    palette: PickerMapPalette,
    online: Boolean,
): String {
    val background = mapLayer("background", "background").put("paint", mapPaint("background-color", palette.background))
    val style = JSONObject().put("version", STYLE_SPEC_VERSION)
    if (!online) {
        return style
            .put("sources", JSONObject())
            .put("layers", JSONArray().put(background))
            .toString()
    }
    // The style cap overrides the TileJSON, so server metadata cannot raise the requested zoom.
    val vectorSource =
        JSONObject()
            .put("type", "vector")
            .put("url", TILEJSON_URL)
            .put("maxzoom", PICKER_MAX_TILE_ZOOM)
    return style
        .put("glyphs", GLYPHS_URL)
        .put("sources", JSONObject().put(PICKER_MAP_SOURCE, vectorSource))
        .put("layers", addPickerMapDataLayers(JSONArray().put(background), palette))
        .toString()
}

/** A style layer with [id] and [type] and no source. */
internal fun mapLayer(
    id: String,
    type: String,
): JSONObject = JSONObject().put("id", id).put("type", type)

/** A paint object setting one color [property]. */
internal fun mapPaint(
    property: String,
    color: Int,
): JSONObject = JSONObject().put(property, cssColor(color))

/** Formats an ARGB color as a CSS `rgba()` value the style specification accepts. */
internal fun cssColor(argb: Int): String {
    val alpha = "%.3f".format(Locale.ROOT, (argb ushr ALPHA_SHIFT and CHANNEL_MASK) / CHANNEL_MAX)
    val red = argb shr RED_SHIFT and CHANNEL_MASK
    val green = argb shr GREEN_SHIFT and CHANNEL_MASK
    return "rgba($red, $green, ${argb and CHANNEL_MASK}, $alpha)"
}
