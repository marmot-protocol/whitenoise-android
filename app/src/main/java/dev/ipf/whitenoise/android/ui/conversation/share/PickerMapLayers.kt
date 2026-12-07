package dev.ipf.whitenoise.android.ui.conversation.share

import org.json.JSONArray
import org.json.JSONObject

private const val FONT = "Noto Sans Regular"

private const val BUILDING_MIN_ZOOM = 14
private const val MINOR_ROAD_MIN_ZOOM = 12
private const val MAJOR_ROAD_MIN_ZOOM = 5
private const val ROAD_NAME_MIN_ZOOM = 13

private const val WIDTH_LOW_ZOOM = 5
private const val WIDTH_HIGH_ZOOM = 18
private const val WIDTH_CURVE_BASE = 1.5
private const val MINOR_ROAD_WIDTH_LOW = 0.5
private const val MINOR_ROAD_WIDTH_HIGH = 10.0
private const val MAJOR_ROAD_WIDTH_LOW = 0.8
private const val MAJOR_ROAD_WIDTH_HIGH = 14.0

private const val COUNTRY_ADMIN_LEVEL = 2
private const val BOUNDARY_DASH = 3
private const val BOUNDARY_GAP = 2
private const val LABEL_HALO_WIDTH = 1.5
private const val ROAD_LABEL_SIZE = 12
private const val TOWN_LABEL_SIZE = 15
private const val PLACE_LABEL_SIZE = 12

private val MINOR_CLASSES = listOf("minor", "service", "track", "path")
private val MAJOR_CLASSES = listOf("motorway", "trunk", "primary", "secondary", "tertiary")

/** Appends the picker's OpenMapTiles layers to [layers], drawn in order above the background. */
internal fun addPickerMapDataLayers(
    layers: JSONArray,
    palette: PickerMapPalette,
): JSONArray =
    layers
        .put(fill("park", "park", palette.park))
        .put(fill("water", "water", palette.water))
        .put(fill("building", "building", palette.building).put("minzoom", BUILDING_MIN_ZOOM))
        .put(
            road("road-minor", MINOR_CLASSES, palette.minorRoad, byZoom(MINOR_ROAD_WIDTH_LOW, MINOR_ROAD_WIDTH_HIGH))
                .put("minzoom", MINOR_ROAD_MIN_ZOOM),
        ).put(
            road("road-major", MAJOR_CLASSES, palette.majorRoad, byZoom(MAJOR_ROAD_WIDTH_LOW, MAJOR_ROAD_WIDTH_HIGH))
                .put("minzoom", MAJOR_ROAD_MIN_ZOOM),
        ).put(boundary(palette.boundary))
        .put(roadNames(palette))
        .put(placeNames(palette))

private fun sourced(
    id: String,
    type: String,
    sourceLayer: String,
): JSONObject = mapLayer(id, type).put("source", PICKER_MAP_SOURCE).put("source-layer", sourceLayer)

private fun fill(
    id: String,
    sourceLayer: String,
    color: Int,
): JSONObject = sourced(id, "fill", sourceLayer).put("paint", mapPaint("fill-color", color))

private fun classFilter(classes: List<String>): JSONArray =
    JSONArray()
        .put("in")
        .put(JSONArray().put("get").put("class"))
        .put(JSONArray().put("literal").put(JSONArray(classes)))

/** Interpolates a line width exponentially from [low] at zoom 5 to [high] at zoom 18. */
private fun byZoom(
    low: Double,
    high: Double,
): JSONArray =
    JSONArray()
        .put("interpolate")
        .put(JSONArray().put("exponential").put(WIDTH_CURVE_BASE))
        .put(JSONArray().put("zoom"))
        .put(WIDTH_LOW_ZOOM)
        .put(low)
        .put(WIDTH_HIGH_ZOOM)
        .put(high)

private fun road(
    id: String,
    classes: List<String>,
    color: Int,
    width: JSONArray,
): JSONObject =
    sourced(id, "line", "transportation")
        .put("filter", classFilter(classes))
        .put("layout", JSONObject().put("line-cap", "round").put("line-join", "round"))
        .put("paint", mapPaint("line-color", color).put("line-width", width))

private fun boundary(color: Int): JSONObject =
    sourced("boundary", "line", "boundary")
        .put("filter", JSONArray().put("==").put(JSONArray().put("get").put("admin_level")).put(COUNTRY_ADMIN_LEVEL))
        .put(
            "paint",
            mapPaint("line-color", color)
                .put("line-width", 1)
                .put("line-dasharray", JSONArray(listOf(BOUNDARY_DASH, BOUNDARY_GAP))),
        )

private fun label(
    id: String,
    sourceLayer: String,
    size: Any,
    palette: PickerMapPalette,
): JSONObject =
    sourced(id, "symbol", sourceLayer)
        .put(
            "layout",
            JSONObject()
                .put("text-field", JSONArray().put("get").put("name"))
                .put("text-font", JSONArray().put(FONT))
                .put("text-size", size),
        ).put(
            "paint",
            mapPaint("text-color", palette.label)
                .put("text-halo-color", cssColor(palette.labelHalo))
                .put("text-halo-width", LABEL_HALO_WIDTH),
        )

private fun roadNames(palette: PickerMapPalette): JSONObject =
    label("road-name", "transportation_name", ROAD_LABEL_SIZE, palette)
        .put("minzoom", ROAD_NAME_MIN_ZOOM)
        .also { it.getJSONObject("layout").put("symbol-placement", "line") }

private fun placeNames(palette: PickerMapPalette): JSONObject =
    label(
        "place-name",
        "place",
        JSONArray()
            .put("match")
            .put(JSONArray().put("get").put("class"))
            .put(JSONArray().put("city").put("town"))
            .put(TOWN_LABEL_SIZE)
            .put(PLACE_LABEL_SIZE),
        palette,
    )
