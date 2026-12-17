package dev.ipf.whitenoise.android.ui.conversation.share

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

/** Verifies location card taps use `geo:` with a neutral browser fallback instead of Google Maps (#5225). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LocationOpenIntentTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun geoIntentUsesGeoSchemeAndNeverTargetsGoogleMaps() {
        val previousLocale = Locale.getDefault()
        try {
            // Ensure comma-decimal locales still produce valid dot-decimal geo: URIs.
            Locale.setDefault(Locale.GERMANY)
            val location = SharedLocation(latitude = 52.520008, longitude = 13.404954, accuracyMeters = null)
            val intent = buildLocationGeoIntent(location)
            assertNotNull(intent)
            assertEquals(Intent.ACTION_VIEW, intent!!.action)
            assertEquals("geo:52.520008,13.404954?q=52.520008,13.404954", intent.dataString)
            assertEquals("geo", intent.data?.scheme)
            assertFalse(intent.dataString.orEmpty().contains("google", ignoreCase = true))
            assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        } finally {
            Locale.setDefault(previousLocale)
        }
    }

    @Test
    fun webFallbackUsesOpenStreetMapAndRoundTripsThroughParser() {
        val location = SharedLocation(latitude = -33.86882, longitude = 151.20929, accuracyMeters = null)
        val intent = buildLocationWebFallbackIntent(location)
        assertNotNull(intent)
        assertEquals(Intent.ACTION_VIEW, intent!!.action)
        assertTrue("HTTPS fallback must declare CATEGORY_BROWSABLE", intent.hasCategory(Intent.CATEGORY_BROWSABLE))
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        val url = requireNotNull(intent.dataString)
        assertEquals(
            "https://www.openstreetmap.org/?mlat=-33.868820&mlon=151.209290#map=16/-33.868820/151.209290",
            url,
        )
        assertFalse(url.contains("maps.google.com", ignoreCase = true))
        val parsed = parseSharedLocationFromText(url)
        assertNotNull(parsed)
        assertEquals(location.latitude, parsed!!.latitude, 1e-6)
        assertEquals(location.longitude, parsed.longitude, 1e-6)
    }

    @Test
    fun openSharedLocationLaunchesGeoIntentFirstWhenMapAppHandlesIt() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val location = SharedLocation(latitude = 37.7749, longitude = -122.4194, accuracyMeters = null)
        val launched = mutableListOf<Intent>()

        val opened = openSharedLocation(context, location) { launched += it }

        assertTrue(opened)
        assertEquals(1, launched.size)
        assertEquals("geo:37.774900,-122.419400?q=37.774900,-122.419400", launched.single().dataString)
    }

    @Test
    fun openSharedLocationFallsBackToOpenStreetMapWhenNoMapAppHandlesGeo() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val location = SharedLocation(latitude = 37.7749, longitude = -122.4194, accuracyMeters = null)
        val launched = mutableListOf<Intent>()

        val opened =
            openSharedLocation(context, location) { intent ->
                launched += intent
                if (intent.data?.scheme == "geo") {
                    throw ActivityNotFoundException("No map app installed")
                }
            }

        assertTrue(opened)
        assertEquals(2, launched.size)
        assertEquals("geo", launched[0].data?.scheme)
        assertEquals(
            "https://www.openstreetmap.org/?mlat=37.774900&mlon=-122.419400#map=16/37.774900/-122.419400",
            launched[1].dataString,
        )
        assertTrue(launched.none { it.dataString.orEmpty().contains("maps.google.com", ignoreCase = true) })
    }

    @Test
    fun openSharedLocationReturnsFalseWithoutCrashingWhenNoHandlerExists() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val location = SharedLocation(latitude = 37.7749, longitude = -122.4194, accuracyMeters = null)
        var attempts = 0

        val opened =
            openSharedLocation(context, location) {
                attempts++
                throw ActivityNotFoundException("No handler")
            }

        assertFalse(opened)
        assertEquals(2, attempts)
    }

    @Test
    fun invalidCoordinatesBuildNoIntentAndLaunchNothing() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val badLocations =
            listOf(
                SharedLocation(Double.NaN, 0.0, null),
                SharedLocation(0.0, Double.POSITIVE_INFINITY, null),
                SharedLocation(90.0001, 0.0, null),
                SharedLocation(0.0, -180.0001, null),
            )
        badLocations.forEach { bad ->
            assertNull(buildLocationGeoIntent(bad))
            assertNull(buildLocationWebFallbackIntent(bad))
            var called = false
            assertFalse(openSharedLocation(context, bad) { called = true })
            assertFalse(called)
        }
    }

    @Test
    fun tappingLocationMessageBubbleBuildsGeoIntentWithoutGoogleMaps() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val osmParsed =
            requireNotNull(parseSharedLocationFromText("https://www.openstreetmap.org/?mlat=48.8566&mlon=2.3522"))
        val launched = mutableListOf<Intent>()

        composeRule.setContent {
            WhiteNoiseTheme {
                LocationMessageBubble(
                    location = osmParsed,
                    onOpen = { openSharedLocation(context, osmParsed) { launched += it } },
                )
            }
        }

        composeRule.onNodeWithText(context.getString(R.string.location_open_in_maps)).performClick()
        assertEquals(1, launched.size)
        val uri = launched.single().dataString.orEmpty()
        assertEquals("geo:48.856600,2.352200?q=48.856600,2.352200", uri)
        assertFalse(uri.contains("maps.google.com", ignoreCase = true))
    }
}
