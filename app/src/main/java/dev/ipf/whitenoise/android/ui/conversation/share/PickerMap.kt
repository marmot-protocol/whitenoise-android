package dev.ipf.whitenoise.android.ui.conversation.share

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapLibreMapOptions
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style

private const val PICKER_ZOOM = 16.0

// The start view before a fix: the widest practical world view, around the neutral point 0,0. It lets the user
// find any city by hand and never opens on a misleading real place.
private const val START_ZOOM = 1.0
private val START_CENTER = LatLng(0.0, 0.0)

/** Camera access for the picker. MapLibre types stay inside this file and [PickerMap]. */
internal class PickerMapController {
    private var map: MapLibreMap? = null
    private var pending: LatLng? = null

    /** The point under the fixed center pin, or null before the map is ready. */
    fun center(): SharedLocation? = map?.cameraPosition?.target?.toSharedLocation()

    /** Ends any fling or camera animation so its frames cannot count as a manual pan. */
    fun stopMotion() {
        map?.cancelTransitions()
        map?.cancelAllVelocityAnimations()
    }

    /**
     * Moves the camera to [location] at once, or once the map is ready if it is still loading. The
     * move is instant so no animation can stop partway and leave the pin away from [location].
     */
    fun moveTo(location: SharedLocation) {
        val target = LatLng(location.latitude, location.longitude)
        val ready = map
        if (ready == null) {
            pending = target
        } else {
            ready.moveCamera(CameraUpdateFactory.newLatLngZoom(target, PICKER_ZOOM))
        }
    }

    fun attach(ready: MapLibreMap) {
        map = ready
        pending?.let { ready.moveCamera(CameraUpdateFactory.newLatLngZoom(it, PICKER_ZOOM)) }
        pending = null
    }

    fun detach() {
        map = null
        pending = null
    }
}

/**
 * Calls [onTouch] when a finger first touches this element, before any child view receives the
 * event. Every map gesture, including double-tap zoom, starts with that touch.
 */
internal fun Modifier.onTouchStart(onTouch: () -> Unit): Modifier =
    pointerInput(Unit) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            onTouch()
        }
    }

private fun LatLng.toSharedLocation() = SharedLocation(latitude, longitude, null)

@Composable
private fun pickerMapPalette(): PickerMapPalette {
    val colors = MaterialTheme.colorScheme
    return PickerMapPalette(
        background = colors.surfaceContainerLow.toArgb(),
        water = colors.surfaceContainerHighest.toArgb(),
        park = colors.surfaceContainer.toArgb(),
        building = colors.surfaceContainerHigh.toArgb(),
        minorRoad = colors.outlineVariant.toArgb(),
        majorRoad = colors.outline.toArgb(),
        boundary = colors.outline.toArgb(),
        label = colors.onSurfaceVariant.toArgb(),
        labelHalo = colors.surface.toArgb(),
    )
}

/** Opens on the start view and allows only pan and zoom gestures. */
internal fun pickerMapOptions(context: Context): MapLibreMapOptions =
    MapLibreMapOptions
        .createFromAttributes(context)
        // A TextureView composes correctly inside the picker's dialog window.
        .textureMode(true)
        .camera(
            CameraPosition
                .Builder()
                .target(START_CENTER)
                .zoom(START_ZOOM)
                .build(),
        ).attributionEnabled(false)
        .logoEnabled(false)
        .compassEnabled(false)
        .rotateGesturesEnabled(false)
        .tiltGesturesEnabled(false)

/** Creates the picker's native map view. */
private fun createPickerMapView(context: Context): MapView {
    ensurePickerMapRuntime(context)
    return MapView(context, pickerMapOptions(context)).apply { onCreate(null) }
}

/**
 * The picker's map. It requests only the tiles and fonts allowed by [PickerMapRequestPolicy], keeps
 * no tile cache on disk, and makes no request at all when [online] is false or the disk cache
 * could not be turned off. [onGestureStart] runs when a finger touches the map, before MapLibre
 * sees the touch or the camera reports any movement. [onUserPan] receives the new center while the user moves the map;
 * camera moves made by the app do not count.
 */
@Suppress("FunctionNaming")
@Composable
internal fun PickerMap(
    controller: PickerMapController,
    online: Boolean,
    onGestureStart: () -> Unit,
    onUserPan: (SharedLocation) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val palette = pickerMapPalette()
    val mapViewState = rememberDeferredPickerMapView(context)
    val tileCacheDisabled by pickerMapTileCacheDisabled.collectAsState()
    val loadsMapData = online && tileCacheDisabled
    val styleJson = remember(palette, loadsMapData) { pickerMapStyleJson(palette, loadsMapData) }
    val currentOnGestureStart by rememberUpdatedState(onGestureStart)
    val currentOnUserPan by rememberUpdatedState(onUserPan)
    var map by remember { mutableStateOf<MapLibreMap?>(null) }

    val mounted = mapViewState.value
    if (mounted == null) {
        Box(modifier = modifier.background(MaterialTheme.colorScheme.surfaceContainerLow))
        return
    }

    DisposableEffect(mounted, lifecycleOwner) {
        var disposed = false
        var userGesture = false
        mounted.getMapAsync { ready ->
            if (disposed) return@getMapAsync
            ready.addOnCameraMoveStartedListener { reason ->
                userGesture = reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE
            }
            ready.addOnCameraMoveListener {
                if (userGesture) ready.cameraPosition.target?.let { currentOnUserPan(it.toSharedLocation()) }
            }
            controller.attach(ready)
            map = ready
        }
        val lifecycle = PickerMapLifecycle(mounted.lifecycleTarget())
        lifecycleOwner.lifecycle.addObserver(lifecycle)
        lifecycle.moveTo(lifecycleOwner.lifecycle.currentState)
        val memory =
            object : ComponentCallbacks2 {
                override fun onConfigurationChanged(newConfig: Configuration) = Unit

                /** Forwards system low-memory pressure to the mounted MapLibre view. */
                @Deprecated("Deprecated in Java")
                override fun onLowMemory() = mounted.onLowMemory()

                override fun onTrimMemory(level: Int) = Unit
            }
        context.registerComponentCallbacks(memory)
        onDispose {
            disposed = true
            context.unregisterComponentCallbacks(memory)
            lifecycleOwner.lifecycle.removeObserver(lifecycle)
            controller.detach()
            map = null
            if (mapViewState.value === mounted) mapViewState.value = null
            lifecycle.moveTo(Lifecycle.State.CREATED)
            mounted.onDestroy()
        }
    }
    LaunchedEffect(map, styleJson) { map?.setStyle(Style.Builder().fromJson(styleJson)) }

    AndroidView(factory = { mounted }, modifier = modifier.onTouchStart { currentOnGestureStart() })
}

/**
 * Defers native [MapView] creation until after the dialog's first frame and destroys the created
 * instance if composition leaves before the mount [DisposableEffect] takes ownership.
 */
@Composable
private fun rememberDeferredPickerMapView(context: Context): MutableState<MapView?> {
    val mapView = remember(context) { mutableStateOf<MapView?>(null) }
    LaunchedEffect(context) {
        withFrameNanos { }
        mapView.value = createPickerMapView(context)
    }
    DisposableEffect(context) {
        onDispose {
            mapView.value?.let { unmounted ->
                mapView.value = null
                unmounted.onDestroy()
            }
        }
    }
    return mapView
}
