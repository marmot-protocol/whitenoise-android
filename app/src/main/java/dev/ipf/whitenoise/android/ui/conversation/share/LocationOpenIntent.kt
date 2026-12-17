package dev.ipf.whitenoise.android.ui.conversation.share

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri

private const val MAX_LATITUDE = 90.0
private const val MAX_LONGITUDE = 180.0
private const val FALLBACK_MAP_ZOOM = 16

/**
 * Builds an RFC 5870 / Android `geo:` intent so Android routes location card taps to the user's
 * installed map app (or system chooser) rather than forcing Google Maps (#5225).
 */
internal fun buildLocationGeoUri(location: SharedLocation): Uri? {
    val coords = validCoordinateStrings(location) ?: return null
    val (lat, lng) = coords
    return Uri.parse("geo:$lat,$lng?q=$lat,$lng")
}

/** Builds the primary `ACTION_VIEW` intent targeting `geo:LAT,LNG?q=LAT,LNG`. */
internal fun buildLocationGeoIntent(location: SharedLocation): Intent? =
    buildLocationGeoUri(location)?.let { uri ->
        Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

/** Neutral HTTPS fallback when no installed app handles `geo:` intents. */
internal fun buildLocationWebFallbackUri(location: SharedLocation): Uri? {
    val coords = validCoordinateStrings(location) ?: return null
    val (lat, lng) = coords
    return Uri.parse("https://www.openstreetmap.org/?mlat=$lat&mlon=$lng#map=$FALLBACK_MAP_ZOOM/$lat/$lng")
}

/** Builds the browsable HTTPS fallback `ACTION_VIEW` intent when no map app handles `geo:`. */
internal fun buildLocationWebFallbackIntent(location: SharedLocation): Intent? =
    buildLocationWebFallbackUri(location)?.let { uri ->
        Intent(Intent.ACTION_VIEW, uri)
            .addCategory(Intent.CATEGORY_BROWSABLE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

/**
 * Opens a shared location in the user's map app via `geo:`, falling back to OpenStreetMap in the
 * browser when no map app is installed. Returns true if an activity launch succeeded.
 */
internal fun openSharedLocation(
    context: Context,
    location: SharedLocation,
    launchIntent: (Intent) -> Unit = { context.startActivity(it) },
): Boolean {
    val geoIntent = buildLocationGeoIntent(location)
    val fallbackIntent = buildLocationWebFallbackIntent(location)
    return (geoIntent != null && tryLaunchLocationIntent(geoIntent, launchIntent)) ||
        (fallbackIntent != null && tryLaunchLocationIntent(fallbackIntent, launchIntent))
}

private fun tryLaunchLocationIntent(
    intent: Intent,
    launchIntent: (Intent) -> Unit,
): Boolean =
    try {
        launchIntent(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }

private fun validCoordinateStrings(location: SharedLocation): Pair<String, String>? {
    val valid =
        location.latitude.isFinite() &&
            location.longitude.isFinite() &&
            location.latitude in -MAX_LATITUDE..MAX_LATITUDE &&
            location.longitude in -MAX_LONGITUDE..MAX_LONGITUDE
    return if (valid) {
        formatCoordinate(location.latitude) to formatCoordinate(location.longitude)
    } else {
        null
    }
}
