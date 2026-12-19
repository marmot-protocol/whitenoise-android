package dev.ipf.whitenoise.android.ui.conversation.share

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.nativePageBody
import dev.ipf.whitenoise.android.ui.common.nativePageFooter
import dev.ipf.whitenoise.android.ui.common.nativePageHeader
import dev.ipf.whitenoise.android.ui.conversation.MeasuredPlaybackDialog
import dev.ipf.whitenoise.android.ui.icons.Icons
import dev.ipf.whitenoise.android.ui.icons.filled.MyLocation
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseElevation

/** Required credit for the map data, shown beside the controls. */
internal const val PICKER_MAP_ATTRIBUTION = "OpenFreeMap © OpenMapTiles © OpenStreetMap contributors"

/**
 * Stages a location selection without hiding active playback; source navigation cancels the picker through its
 * owner.
 */
@Composable
internal fun LocationPickerScreen(
    hasFineGrant: Boolean,
    onDismiss: () -> Unit,
    origin: Rect? = null,
    onPick: (SharedLocation) -> Unit,
    useDataConnection: Boolean = true,
    locationLookup: suspend (Context, Boolean) -> SharedLocation? = ::fetchCurrentLocation,
) {
    MeasuredPlaybackDialog(
        origin = origin,
        onDismissRequest = onDismiss,
        properties =
            DialogProperties(
                usePlatformDefaultWidth = false,
                decorFitsSystemWindows = false,
            ),
    ) {
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        // The picker looks up the device location as soon as it opens, so it starts in progress.
        val lookups = remember(scope) { LocationLookupOwner(scope, initiallyLocating = true) }
        var selectedCenter by remember { mutableStateOf<SharedLocation?>(null) }
        val pickLatch = remember { LocationPickLatch() }
        val camera = remember { PickerMapController() }

        fun onGestureStart() {
            // A manual selection wins over any lookup still in flight, from the first touch.
            lookups.retire()
        }

        fun onUserPan(center: SharedLocation) {
            // Mouse-wheel zoom moves the camera without a touch, so a reported pan retires the lookup too.
            lookups.retire()
            selectedCenter = center
        }

        fun centerOnCurrent() {
            // Finish any fling or earlier animation first so it cannot retire this explicit request.
            camera.stopMotion()
            lookups.start(lookup = { locationLookup(context, hasFineGrant) }) { current ->
                selectedCenter = current
                camera.moveTo(current)
            }
        }
        LaunchedEffect(Unit) { centerOnCurrent() }

        Box(modifier = Modifier.fillMaxSize().nativePageBody()) {
            PickerMap(
                controller = camera,
                online = useDataConnection,
                onGestureStart = ::onGestureStart,
                onUserPan = ::onUserPan,
                modifier = Modifier.fillMaxSize(),
            )

            // Fixed center pin — the map pans beneath it, and its map coordinate
            // at send time is the picked point (standard map-picker pattern).
            Icon(
                painterResource(R.drawable.ic_location_on),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
                modifier =
                    Modifier
                        .align(Alignment.Center)
                        .padding(bottom = 36.dp)
                        .size(44.dp),
            )

            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .nativePageHeader()
                        .statusBarsPadding()
                        .padding(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surface,
                    shadowElevation = WhiteNoiseElevation.FloatingControl,
                ) {
                    IconButton(onClick = dismiss) {
                        Icon(painterResource(R.drawable.ic_close), contentDescription = stringResource(R.string.close))
                    }
                }
                Spacer(Modifier.width(12.dp))
                Text(
                    stringResource(R.string.share_location_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }

            Column(
                modifier =
                    Modifier
                        .align(Alignment.BottomCenter)
                        .nativePageFooter()
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(16.dp),
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // Keep the required attribution in the same bottom-control
                // stack so the full-width send button can never cover it.
                Surface(
                    modifier = Modifier.align(Alignment.Start),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
                    shape = CircleShape,
                ) {
                    Text(
                        PICKER_MAP_ATTRIBUTION,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                    )
                }
                FilledIconButton(onClick = { centerOnCurrent() }) {
                    if (lookups.locating) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary,
                        )
                    } else {
                        Icon(Icons.Default.MyLocation, contentDescription = stringResource(R.string.location_use_current))
                    }
                }
                selectedCenter?.let { location ->
                    Text(
                        "${formatCoordinate(location.latitude)}, ${formatCoordinate(location.longitude)}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.align(Alignment.Start),
                    )
                }
                Button(
                    onClick = { pickLatch.dispatch(camera, selectedCenter, onPick, dismiss) },
                    enabled = selectedCenter != null && !pickLatch.dispatched,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(
                        painterResource(R.drawable.ic_arrow_upward),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.location_send_this))
                }
            }
        }
    }
}

/** Ensures a picked location fires [onPick] immediately alongside [dismiss] at most once. */
private class LocationPickLatch {
    var dispatched by mutableStateOf(false)
        private set

    /** Resolves the current map center, invokes [onPick] once, and triggers [dismiss] immediately. */
    fun dispatch(
        camera: PickerMapController,
        selectedCenter: SharedLocation?,
        onPick: (SharedLocation) -> Unit,
        dismiss: () -> Unit,
    ) {
        val picked = camera.center() ?: selectedCenter
        if (picked != null && !dispatched) {
            dispatched = true
            onPick(picked)
            dismiss()
        }
    }
}
