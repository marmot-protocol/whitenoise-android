package dev.ipf.whitenoise.android.ui.conversation.share

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies local coordinate parsing for Google Maps, Apple Maps, OpenStreetMap, and Kagi Maps links:
 * pin-over-viewport precedence, encoded/signed/boundary coordinates, lookalike and hostile URL rejection,
 * prose preservation, strict bare-link detection, and linear-time scanning on pathological inputs.
 */
class LocationLinkParserTest {
    @Test
    fun googleMapsShareAndViewportFormsParseWithPinPrecedence() {
        assertPoint(
            38.8976763,
            -116.0599673,
            parseSharedLocationFromText("Location: https://maps.google.com/maps?q=38.8976763,-116.0599673"),
        )
        assertPoint(
            11.871263,
            8.534887,
            parseSharedLocationFromText("https://maps.google.com/?q=11.871263%2C8.534887&z=15"),
        )
        assertPoint(
            52.52,
            13.405,
            parseSharedLocationFromText("https://www.google.com/maps/search/?api=1&query=52.52%2c13.405"),
        )
        assertPoint(
            52.52,
            13.405,
            parseSharedLocationFromText("https://google.com/maps?q=52.52,13.405"),
        )
        assertPoint(
            52.516275,
            13.377704,
            parseSharedLocationFromText("https://www.google.com/maps/@52.516275,13.377704,17z"),
        )
        assertPoint(
            52.516275,
            13.377704,
            parseSharedLocationFromText("https://www.google.com/maps/place/Cafe+(Main)/@52.516275,13.377704,850m"),
        )
        // Place names beginning with '@' and pin-only /data= URLs without /@ both parse cleanly.
        assertPoint(
            52.516275,
            13.377704,
            parseSharedLocationFromText("https://www.google.com/maps/place/@Home/@52.516275,13.377704,17z"),
        )
        assertPoint(
            52.5162746,
            13.3777041,
            parseSharedLocationFromText(
                "https://www.google.com/maps/place/Brandenburg+Gate/data=!4m6!3m5!1s0x0!8m2!3d52.5162746!4d13.3777041",
            ),
        )
        // Explicit !3d/!4d place pin wins over the /@ viewport center.
        val placeWithPin =
            "https://www.google.com/maps/place/Brandenburg+Gate/@52.51,13.37,17z/" +
                "data=!3m1!4b1!4m6!3m5!1s0x0!8m2!3d52.5162746!4d13.3777041!16zL20vMDFoY3I"
        assertPoint(52.5162746, 13.3777041, parseSharedLocationFromText(placeWithPin))
        // Non-pin !3d in place name or Street View camera blob (no following !4d) keeps /@ viewport.
        assertPoint(
            52.51,
            13.37,
            parseSharedLocationFromText("https://www.google.com/maps/place/Studio+!3d/@52.51,13.37,17z"),
        )
        assertPoint(
            52.51,
            13.37,
            parseSharedLocationFromText(
                "https://www.google.com/maps/@52.51,13.37,3a,75y,90h,90t/data=!1d100!2d13.37!3d52.51!2m0",
            ),
        )
    }

    @Test
    fun googleMapsMalformedPinOrNonMapSearchIsRejected() {
        // Present but malformed or out-of-range !3d/!4d pin rejects instead of showing a misleading viewport.
        assertNull(
            parseSharedLocationFromText("https://www.google.com/maps/place/Foo/@52.51,13.37,17z/data=!3d999!4d13.37"),
        )
        assertNull(
            parseSharedLocationFromText("https://www.google.com/maps/place/Foo/@52.51,13.37,17z/data=!3dabc!4d13.37"),
        )
        assertNull(
            parseSharedLocationFromText("https://www.google.com/maps/place/Foo/@52.51,13.37,17z/data=!3d52.51!4d/end"),
        )
        // Ordinary Google web search, directions routes, and redirect short links stay plain links.
        assertNull(parseSharedLocationFromText("https://www.google.com/?q=52.52,13.405"))
        assertNull(parseSharedLocationFromText("https://google.com/?q=52.52,13.405"))
        assertNull(
            parseSharedLocationFromText(
                "https://www.google.com/maps/dir/Berlin/Munich/@50.351,11.797,7z/data=!1m5!2m2!1d13.4!2d52.5",
            ),
        )
        assertNull(parseSharedLocationFromText("https://maps.app.goo.gl/abc123"))
        assertNull(parseSharedLocationFromText("https://maps.google.com/maps?q=Central+Park"))
    }

    @Test
    fun appleMapsCoordinateAndLlFormsParse() {
        assertPoint(
            37.3346,
            -122.009,
            parseSharedLocationFromText("https://maps.apple.com/place?coordinate=37.3346%2C-122.009&name=Park"),
        )
        assertPoint(
            37.3346,
            -122.009,
            parseSharedLocationFromText("https://maps.apple.com/?ll=37.3346,-122.009&z=12"),
        )
        assertPoint(
            37.3346,
            -122.009,
            parseSharedLocationFromText("https://maps.apple.com?ll=37.3346,-122.009&q=Coffee"),
        )
        assertNull(parseSharedLocationFromText("https://maps.apple.com/?q=Cupertino"))
        assertNull(parseSharedLocationFromText("https://maps.apple.com/directions?ll=37.3346,-122.009"))
    }

    @Test
    fun openStreetMapMarkerWinsOverViewHashAndRejectsInvalidMarker() {
        assertPoint(
            48.8566,
            2.3522,
            parseSharedLocationFromText("https://www.openstreetmap.org/?mlat=48.8566&mlon=2.3522#map=15/48.80/2.30"),
        )
        assertPoint(
            48.8566,
            2.3522,
            parseSharedLocationFromText("https://openstreetmap.org/search?query=Paris#map=12/48.8566/2.3522&layers=C"),
        )
        assertPoint(
            48.8566,
            2.3522,
            parseSharedLocationFromText("https://www.openstreetmap.org/#layers=C&map=12/48.8566/2.3522"),
        )
        // Present but invalid marker rejects instead of falling back to the hash view.
        assertNull(
            parseSharedLocationFromText("https://www.openstreetmap.org/?mlat=95&mlon=2.35#map=15/48.85/2.35"),
        )
        assertNull(
            parseSharedLocationFromText("https://www.openstreetmap.org/?mlat=48.85#map=15/48.85/2.35"),
        )
        assertNull(parseSharedLocationFromText("https://www.openstreetmap.org/#map=-1/48.85/2.35"))
        // Directions routes and non-location OSM pages with #map= stay plain links.
        assertNull(
            parseSharedLocationFromText(
                "https://www.openstreetmap.org/directions?route=52.52%2C13.405%3B48.135%2C11.582#map=7/50.351/11.797",
            ),
        )
        assertNull(parseSharedLocationFromText("https://www.openstreetmap.org/history#map=12/48.8566/2.3522"))
    }

    @Test
    fun kagiMapsPinBeatsHashHashBeatsLlAndSearchPlaceholderIsRejected() {
        assertPoint(
            35.6762,
            139.6503,
            parseSharedLocationFromText("https://kagi.com/maps/pins/35.6762,139.6503,Tokyo#14.58/35.0/139.0"),
        )
        assertPoint(
            35.6762,
            139.6503,
            parseSharedLocationFromText("https://kagi.com/maps/pins/35.6762%2C139.6503"),
        )
        // Real hash view wins over Kagi's search ?ll=0,0 placeholder.
        assertPoint(
            52.52,
            13.405,
            parseSharedLocationFromText("https://kagi.com/maps?q=cafe&ll=0,0#14.58/52.52/13.405/0/0"),
        )
        assertPoint(
            -33.8688,
            151.2093,
            parseSharedLocationFromText("https://kagi.com/maps?ll=-33.8688,151.2093&z=12"),
        )
        // Search placeholder ?q=...&ll=0,0 without a real hash stays a plain link; invalid pin fails closed.
        assertNull(parseSharedLocationFromText("https://kagi.com/maps?q=cafe&ll=0,0"))
        assertNull(parseSharedLocationFromText("https://kagi.com/maps/pins/999,999#14/52.52/13.405"))
        assertNull(parseSharedLocationFromText("https://kagi.com/search?ll=52.52,13.405"))
    }

    @Test
    fun zeroBoundarySignedAndInvalidNumbersAreHandledStrictly() {
        assertPoint(0.0, 0.0, parseSharedLocationFromText("https://maps.apple.com/?ll=0,0"))
        assertPoint(0.0, 0.0, parseSharedLocationFromText("https://kagi.com/maps?ll=-0.0,-0.0&z=10"))
        val zeroLoc = parseSharedLocationFromText("https://maps.apple.com/?ll=-0.0,0")
        assertEquals("0.000000", formatCoordinate(zeroLoc!!.latitude))
        assertPoint(-90.0, -180.0, parseSharedLocationFromText("https://maps.apple.com/?ll=-90,-180"))
        assertPoint(90.0, 180.0, parseSharedLocationFromText("https://maps.apple.com/?ll=90,180"))
        assertNull(parseSharedLocationFromText("https://maps.apple.com/?ll=90.0001,0"))
        assertNull(parseSharedLocationFromText("https://maps.apple.com/?ll=0,-180.0001"))
        assertNull(parseSharedLocationFromText("https://maps.apple.com/?ll=1e1,2"))
        assertNull(parseSharedLocationFromText("https://maps.apple.com/?ll=NaN,2"))
        assertNull(parseSharedLocationFromText("https://maps.apple.com/?ll=Infinity,2"))
        assertNull(parseSharedLocationFromText("https://maps.apple.com/?ll=+10,20"))
        assertNull(parseSharedLocationFromText("https://maps.apple.com/?ll=10.5d,20"))
        assertNull(parseSharedLocationFromText("https://maps.apple.com/?ll=10%252C20"))
        assertNull(parseSharedLocationFromText("https://maps.apple.com/?ll=\u0663\u0667.\u0667,-122.4"))
    }

    @Test
    fun lookalikeHostileAndNestedUrlsAreRejected() {
        val hostile =
            listOf(
                "http://maps.google.com/maps?q=10,20",
                "https://maps.google.com.evil.com/maps?q=10,20",
                "https://evilgoogle.com/maps?q=10,20",
                "https://maps.apple.com.evil.com/?ll=10,20",
                "https://maps.google.com@evil.com/maps?q=10,20",
                "https://user@maps.apple.com/?ll=10,20",
                "https://maps.apple.com:8443/?ll=10,20",
                "https://maps.apple.com\\evil.com/?ll=10,20",
                "https://maps.google.com./maps?q=10,20",
                "https://evil.com/?redirect=https://maps.apple.com/?ll=10,20",
                "http://evil.com/?u=https://maps.apple.com/?ll=10,20",
                "http://evil.com/(https://maps.apple.com/?ll=10,20)",
                "//evil.com/(https://maps.apple.com/?ll=10,20)",
                "www.evil.com/?redirect=(https://maps.apple.com/?ll=10,20)",
                "http:/evil.com/(https://maps.apple.com/?ll=10,20)",
                "javascript:open('https://maps.apple.com/?ll=10,20')",
                "mailto:a@evil.com?body=<https://maps.apple.com/?ll=10,20>",
                "https://\u212Aagi.com/maps#14/52.52/13.405",
            )
        for (url in hostile) {
            assertNull("Expected rejection for $url", parseSharedLocationFromText(url))
            assertFalse("Expected non-bare for $url", isBareLocationShare(url))
        }
        // Invalid first link still yields to a later valid link in the same message.
        val recovered = "https://maps.apple.com/?ll=999,999 or https://kagi.com/maps#14/52.52/13.405"
        assertPoint(52.52, 13.405, parseSharedLocationFromText(recovered))
        assertFalse(isBareLocationShare(recovered))
    }

    @Test
    fun proseWrappingTrailingPunctuationAndBareLinkCheckStayStrict() {
        val wrapped = "Meet me here (https://maps.apple.com/?ll=52.52,13.405). Also see https://example.org"
        assertPoint(52.52, 13.405, parseSharedLocationFromText(wrapped))
        assertFalse(isBareLocationShare(wrapped))

        val markdownLink = "Spot: [Cafe](https://www.google.com/maps/place/Cafe+(Main)/@52.52,13.405,17z)."
        assertPoint(52.52, 13.405, parseSharedLocationFromText(markdownLink))
        assertFalse(isBareLocationShare(markdownLink))

        val noSpacePrefix = "Location:https://maps.apple.com/?ll=52.52,13.405"
        assertPoint(52.52, 13.405, parseSharedLocationFromText(noSpacePrefix))
        assertTrue(isBareLocationShare(noSpacePrefix))

        val bareOsm = "  https://www.openstreetmap.org/?mlat=48.8566&mlon=2.3522#map=15/48.85/2.35 \n"
        assertTrue(isBareLocationShare(bareOsm))
        assertFalse(isBareLocationShare("https://maps.apple.com/?ll=52.52,13.405."))
        assertFalse(
            isBareLocationShare("https://maps.apple.com/?ll=52.52,13.405 https://kagi.com/maps?ll=1,2"),
        )
        assertFalse(isBareLocationShare("https://maps.google.com/maps?q=999,999"))
    }

    @Test(timeout = 5_000)
    fun longProseAndRepeatedSchemesScanLinearly() {
        val repeatedScheme = "https://".repeat(50_000)
        assertNull(parseSharedLocationFromText(repeatedScheme))
        assertFalse(isBareLocationShare(repeatedScheme))

        val longProse = "word ".repeat(20_000) + "https://kagi.com/maps#14/52.52/13.405" + " trailing".repeat(5_000)
        assertPoint(52.52, 13.405, parseSharedLocationFromText(longProse))
        assertFalse(isBareLocationShare(longProse))
    }

    private fun assertPoint(
        expectedLat: Double,
        expectedLon: Double,
        actual: SharedLocation?,
    ) {
        assertEquals(expectedLat, actual?.latitude ?: Double.NaN, 0.000001)
        assertEquals(expectedLon, actual?.longitude ?: Double.NaN, 0.000001)
    }
}
