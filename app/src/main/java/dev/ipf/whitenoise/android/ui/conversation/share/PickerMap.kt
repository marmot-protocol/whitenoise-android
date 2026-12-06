package dev.ipf.whitenoise.android.ui.conversation.share

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.gestures.MoveGestureDetector
import org.maplibre.android.gestures.StandardScaleGestureDetector
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapLibreMapOptions
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style

internal const val PICKER_ZOOM = 16.0

// Null Island, a neutral mid-ocean fallback when no fix is available yet, so
// the map is never centered on a misleading real place before a locate.
private val FALLBACK_CENTER = LatLng(0.0, 0.0)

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

/** Reports only the start of a drag or pinch. */
private class PickerGestureStart(
    private val onStart: () -> Unit,
) : MapLibreMap.OnMoveListener,
    MapLibreMap.OnScaleListener {
    override fun onMoveBegin(detector: MoveGestureDetector) = onStart()

    override fun onMove(detector: MoveGestureDetector) = Unit

    override fun onMoveEnd(detector: MoveGestureDetector) = Unit

    override fun onScaleBegin(detector: StandardScaleGestureDetector) = onStart()

    override fun onScale(detector: StandardScaleGestureDetector) = Unit

    override fun onScaleEnd(detector: StandardScaleGestureDetector) = Unit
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

private fun createPickerMapView(context: Context): MapView {
    ensurePickerMapRuntime(context)
    val options =
        MapLibreMapOptions
            .createFromAttributes(context)
            // A TextureView composes correctly inside the picker's dialog window.
            .textureMode(true)
            .camera(
                CameraPosition
                    .Builder()
                    .target(FALLBACK_CENTER)
                    .zoom(PICKER_ZOOM)
                    .build(),
            ).attributionEnabled(false)
            .logoEnabled(false)
            .compassEnabled(false)
            .rotateGesturesEnabled(false)
            .tiltGesturesEnabled(false)
    return MapView(context, options).apply { onCreate(null) }
}

/** Forwards lifecycle transitions to [mapView], keeping it in step with the host's current state. */
private class PickerMapLifecycle(
    private val mapView: MapView,
) : LifecycleEventObserver {
    private var started = false
    private var resumed = false

    override fun onStateChanged(
        source: androidx.lifecycle.LifecycleOwner,
        event: Lifecycle.Event,
    ) = moveTo(source.lifecycle.currentState)

    fun moveTo(state: Lifecycle.State) {
        val wantStarted = state.isAtLeast(Lifecycle.State.STARTED)
        val wantResumed = state.isAtLeast(Lifecycle.State.RESUMED)
        if (wantStarted && !started) mapView.onStart().also { started = true }
        if (wantResumed && !resumed) mapView.onResume().also { resumed = true }
        if (!wantResumed && resumed) mapView.onPause().also { resumed = false }
        if (!wantStarted && started) mapView.onStop().also { started = false }
    }
}

/**
 * The picker's map. It requests only the tiles and fonts allowed by [PickerMapRequestPolicy], keeps
 * no tile cache on disk, and makes no request at all when [online] is false or the disk cache
 * could not be turned off. [onGestureStart] runs as soon as a drag or pinch begins, before the
 * camera reports any movement. [onUserPan] receives the new center while the user moves the map;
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
    val mapView = remember { createPickerMapView(context) }
    val tileCacheDisabled by pickerMapTileCacheDisabled.collectAsState()
    val loadsMapData = online && tileCacheDisabled
    val styleJson = remember(palette, loadsMapData) { pickerMapStyleJson(palette, loadsMapData) }
    val currentOnGestureStart by rememberUpdatedState(onGestureStart)
    val currentOnUserPan by rememberUpdatedState(onUserPan)
    var map by remember { mutableStateOf<MapLibreMap?>(null) }

    DisposableEffect(mapView, lifecycleOwner) {
        var disposed = false
        var userGesture = false
        mapView.getMapAsync { ready ->
            if (disposed) return@getMapAsync
            // Gesture listeners run synchronously from the touch handler; camera callbacks arrive later.
            ready.addOnMoveListener(PickerGestureStart { currentOnGestureStart() })
            ready.addOnScaleListener(PickerGestureStart { currentOnGestureStart() })
            ready.addOnCameraMoveStartedListener { reason ->
                userGesture = reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE
            }
            ready.addOnCameraMoveListener {
                if (userGesture) ready.cameraPosition.target?.let { currentOnUserPan(it.toSharedLocation()) }
            }
            controller.attach(ready)
            map = ready
        }
        val lifecycle = PickerMapLifecycle(mapView)
        lifecycleOwner.lifecycle.addObserver(lifecycle)
        lifecycle.moveTo(lifecycleOwner.lifecycle.currentState)
        val memory =
            object : ComponentCallbacks2 {
                override fun onConfigurationChanged(newConfig: Configuration) = Unit

                @Deprecated("Deprecated in Java")
                override fun onLowMemory() = mapView.onLowMemory()

                override fun onTrimMemory(level: Int) = Unit
            }
        context.registerComponentCallbacks(memory)
        onDispose {
            disposed = true
            context.unregisterComponentCallbacks(memory)
            lifecycleOwner.lifecycle.removeObserver(lifecycle)
            controller.detach()
            map = null
            lifecycle.moveTo(Lifecycle.State.CREATED)
            mapView.onDestroy()
        }
    }
    LaunchedEffect(map, styleJson) { map?.setStyle(Style.Builder().fromJson(styleJson)) }

    AndroidView(factory = { mapView }, modifier = modifier)
}
