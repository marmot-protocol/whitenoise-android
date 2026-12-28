package dev.ipf.whitenoise.android.ui.conversation.share

import android.content.Context
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedIconButton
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
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButtonDefaults
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseCompactButton
import dev.ipf.whitenoise.android.ui.common.nativePageBody
import dev.ipf.whitenoise.android.ui.common.nativePageFooter
import dev.ipf.whitenoise.android.ui.common.nativePageHeader
import dev.ipf.whitenoise.android.ui.conversation.MeasuredPlaybackDialog
import dev.ipf.whitenoise.android.ui.icons.Icons
import dev.ipf.whitenoise.android.ui.icons.filled.MyLocation
import dev.ipf.whitenoise.android.ui.theme.Radii
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseElevation
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder
import dev.ipf.whitenoise.android.ui.theme.isAmoledSurfaceTheme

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

            LocationPickerHeader(onClose = dismiss, modifier = Modifier.nativePageHeader().statusBarsPadding())
            LocationPickerFooter(
                selectedCenter = selectedCenter,
                lookup = lookups.state,
                onRecenter = ::centerOnCurrent,
                onSend = { pickLatch.dispatch(camera, selectedCenter, onPick, dismiss) },
                sending = pickLatch.dispatched,
                modifier = Modifier.align(Alignment.BottomCenter).nativePageFooter().navigationBarsPadding(),
            )
        }
    }
}

/** Draws the picker title and close action above the map. */
@Suppress("FunctionNaming")
@Composable
internal fun LocationPickerHeader(
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth().padding(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surface,
            border = amoledOutlineBorder(),
            shadowElevation = WhiteNoiseElevation.FloatingControl,
        ) {
            IconButton(onClick = onClose) {
                Icon(painterResource(R.drawable.ic_close), contentDescription = stringResource(R.string.close))
            }
        }
        Spacer(Modifier.width(4.dp))
        LocationMapLabel(
            stringResource(R.string.share_location_title),
            style = MaterialTheme.typography.titleMedium,
        )
    }
}

/** Keeps map attribution, the lookup result, recentering and Send in one inset-aware stack. */
@Suppress("FunctionNaming")
@Composable
internal fun LocationPickerFooter(
    selectedCenter: SharedLocation?,
    lookup: LocationLookupState,
    onRecenter: () -> Unit,
    onSend: () -> Unit,
    modifier: Modifier = Modifier,
    sending: Boolean = false,
) {
    val scheme = MaterialTheme.colorScheme
    val sendColors = WhiteNoiseButtonDefaults.colors(loading = false)
    Column(
        modifier = modifier.fillMaxWidth().padding(16.dp),
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        LocationMapLabel(
            PICKER_MAP_ATTRIBUTION,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.align(Alignment.Start),
        )
        LocationLookupRow(lookup, onRecenter)
        selectedCenter?.let { location ->
            LocationMapLabel(
                "${formatCoordinate(location.latitude)}, ${formatCoordinate(location.longitude)}",
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.align(Alignment.Start),
            )
        }
        WhiteNoiseCompactButton(
            onClick = onSend,
            enabled = selectedCenter != null && !sending,
            modifier = Modifier.fillMaxWidth(),
            colors =
                sendColors.copy(
                    disabledContainerColor = sendColors.disabledContainerColor.compositeOver(scheme.surface),
                ),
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

/** Keeps text readable over the same map tiles as the attribution. */
@Suppress("FunctionNaming")
@Composable
private fun LocationMapLabel(
    text: String,
    style: TextStyle,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        modifier = modifier,
        color = scheme.surface.copy(alpha = 0.85f),
        contentColor = scheme.onSurface,
        shape = RoundedCornerShape(Radii.md),
    ) {
        Text(text, style = style, modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp))
    }
}

/** Shows a lookup that found nothing beside the button that tries again. */
@Suppress("FunctionNaming")
@Composable
private fun LocationLookupRow(
    lookup: LocationLookupState,
    onRecenter: () -> Unit,
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // The live region is always present, so TalkBack announces the message when it appears inside.
        Box(Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }) {
            if (lookup == LocationLookupState.NotFound) {
                LocationMapLabel(
                    stringResource(R.string.location_not_found),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        LocationRecenterButton(lookup == LocationLookupState.Locating, onRecenter)
    }
}

/** Keeps recentering named when the progress indicator replaces its icon. */
@Suppress("FunctionNaming")
@Composable
private fun LocationRecenterButton(
    locating: Boolean,
    onClick: () -> Unit,
) {
    val label = stringResource(R.string.location_use_current)
    val modifier = Modifier.semantics { contentDescription = label }
    val content: @Composable () -> Unit = {
        if (locating) {
            CircularProgressIndicator(
                modifier = Modifier.size(20.dp),
                strokeWidth = 2.dp,
                color = LocalContentColor.current,
            )
        } else {
            Icon(Icons.Default.MyLocation, contentDescription = null)
        }
    }
    if (isAmoledSurfaceTheme()) {
        val scheme = MaterialTheme.colorScheme
        OutlinedIconButton(
            onClick = onClick,
            modifier = modifier,
            colors =
                IconButtonDefaults.outlinedIconButtonColors(
                    containerColor = scheme.surface,
                    contentColor = scheme.onSurfaceVariant,
                ),
            border = BorderStroke(1.dp, scheme.outline),
            content = content,
        )
    } else {
        FilledIconButton(onClick = onClick, modifier = modifier, content = content)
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
