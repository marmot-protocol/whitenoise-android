package dev.ipf.whitenoise.android.ui.conversation.share

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** The only host the location picker may contact: OpenFreeMap's vector tiles and fonts. */
internal const val PICKER_MAP_HOST = "tiles.openfreemap.org"

/**
 * The highest tile zoom the picker ever requests. One zoom-14 tile spans about 2.4 km at the
 * equator and 1.5 km at 50° latitude; the renderer overzooms these tiles for street-level views, so
 * the tile server learns only which squares of that size are on screen, never the picked point.
 */
internal const val PICKER_MAX_TILE_ZOOM = 14

private const val TILEJSON_URL = "https://$PICKER_MAP_HOST/planet"
private const val GLYPHS_URL = "https://$PICKER_MAP_HOST/fonts/{fontstack}/{range}.pbf"
private const val SOURCE = "openmaptiles"
private const val FONT = "Noto Sans Regular"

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
    val background = layer("background", "background").put("paint", paint("background-color", palette.background))
    val layers = JSONArray().put(background)
    if (!online) {
        return JSONObject()
            .put("version", 8)
            .put("sources", JSONObject())
            .put("layers", layers)
            .toString()
    }
    layers
        .put(fill("park", "park", palette.park))
        .put(fill("water", "water", palette.water))
        .put(fill("building", "building", palette.building).put("minzoom", 14))
        .put(road("road-minor", MINOR_CLASSES, palette.minorRoad, width = 0.5 to 10.0).put("minzoom", 12))
        .put(road("road-major", MAJOR_CLASSES, palette.majorRoad, width = 0.8 to 14.0).put("minzoom", 5))
        .put(boundary(palette.boundary))
        .put(roadNames(palette))
        .put(placeNames(palette))
    return JSONObject()
        .put("version", 8)
        .put("glyphs", GLYPHS_URL)
        .put("sources", JSONObject().put(SOURCE, JSONObject().put("type", "vector").put("url", TILEJSON_URL)))
        .put("layers", layers)
        .toString()
}

private val MINOR_CLASSES = listOf("minor", "service", "track", "path")
private val MAJOR_CLASSES = listOf("motorway", "trunk", "primary", "secondary", "tertiary")

private fun layer(
    id: String,
    type: String,
): JSONObject = JSONObject().put("id", id).put("type", type)

private fun sourced(
    id: String,
    type: String,
    sourceLayer: String,
): JSONObject = layer(id, type).put("source", SOURCE).put("source-layer", sourceLayer)

private fun paint(
    property: String,
    color: Int,
): JSONObject = JSONObject().put(property, cssColor(color))

private fun fill(
    id: String,
    sourceLayer: String,
    color: Int,
): JSONObject = sourced(id, "fill", sourceLayer).put("paint", paint("fill-color", color))

private fun classFilter(classes: List<String>): JSONArray =
    JSONArray()
        .put("in")
        .put(JSONArray().put("get").put("class"))
        .put(JSONArray().put("literal").put(JSONArray(classes)))

/** Interpolates exponentially between [atZoom5] and [atZoom18] as the camera zooms. */
private fun byZoom(
    atZoom5: Double,
    atZoom18: Double,
): JSONArray =
    JSONArray()
        .put("interpolate")
        .put(JSONArray().put("exponential").put(1.5))
        .put(JSONArray().put("zoom"))
        .put(5)
        .put(atZoom5)
        .put(18)
        .put(atZoom18)

private fun road(
    id: String,
    classes: List<String>,
    color: Int,
    width: Pair<Double, Double>,
): JSONObject =
    sourced(id, "line", "transportation")
        .put("filter", classFilter(classes))
        .put("layout", JSONObject().put("line-cap", "round").put("line-join", "round"))
        .put("paint", paint("line-color", color).put("line-width", byZoom(width.first, width.second)))

private fun boundary(color: Int): JSONObject =
    sourced("boundary", "line", "boundary")
        .put("filter", JSONArray().put("==").put(JSONArray().put("get").put("admin_level")).put(2))
        .put("paint", paint("line-color", color).put("line-width", 1).put("line-dasharray", JSONArray(listOf(3, 2))))

private fun labelPaint(palette: PickerMapPalette): JSONObject =
    paint("text-color", palette.label)
        .put("text-halo-color", cssColor(palette.labelHalo))
        .put("text-halo-width", 1.5)

private fun labelLayout(size: Any): JSONObject =
    JSONObject()
        .put("text-field", JSONArray().put("get").put("name"))
        .put("text-font", JSONArray().put(FONT))
        .put("text-size", size)

private fun roadNames(palette: PickerMapPalette): JSONObject =
    sourced("road-name", "symbol", "transportation_name")
        .put("minzoom", 13)
        .put("layout", labelLayout(12).put("symbol-placement", "line"))
        .put("paint", labelPaint(palette))

private fun placeNames(palette: PickerMapPalette): JSONObject =
    sourced("place-name", "symbol", "place")
        .put(
            "layout",
            labelLayout(
                JSONArray()
                    .put("match")
                    .put(JSONArray().put("get").put("class"))
                    .put(JSONArray().put("city").put("town"))
                    .put(15)
                    .put(12),
            ),
        ).put("paint", labelPaint(palette))

/** Formats an ARGB color as a CSS `rgba()` value the style specification accepts. */
internal fun cssColor(argb: Int): String {
    val alpha = "%.3f".format(Locale.ROOT, (argb ushr 24 and 0xFF) / 255.0)
    return "rgba(${argb shr 16 and 0xFF}, ${argb shr 8 and 0xFF}, ${argb and 0xFF}, $alpha)"
}
