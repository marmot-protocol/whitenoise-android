package dev.ipf.whitenoise.android.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Cell-by-cell defaults, the most-restrictive rule, and the serialization the preference store uses. */
class MediaAutoDownloadMatrixTest {
    /** The shipped matrix matches the #407 table with every type off for Metered (#2699). */
    @Test
    fun defaultMatchesSuggestedTableCellByCell() {
        val m = MediaAutoDownloadMatrix.DEFAULT

        // Wi-Fi: Images ON, Audio ON, Video ON, Documents OFF
        assertTrue(m.isEnabled(MediaAutoDownloadType.Image, MediaAutoDownloadNetwork.WiFi))
        assertTrue(m.isEnabled(MediaAutoDownloadType.Audio, MediaAutoDownloadNetwork.WiFi))
        assertTrue(m.isEnabled(MediaAutoDownloadType.Video, MediaAutoDownloadNetwork.WiFi))
        assertFalse(m.isEnabled(MediaAutoDownloadType.Document, MediaAutoDownloadNetwork.WiFi))

        // Mobile: Images ON, Audio ON, Video OFF, Documents OFF
        assertTrue(m.isEnabled(MediaAutoDownloadType.Image, MediaAutoDownloadNetwork.Mobile))
        assertTrue(m.isEnabled(MediaAutoDownloadType.Audio, MediaAutoDownloadNetwork.Mobile))
        assertFalse(m.isEnabled(MediaAutoDownloadType.Video, MediaAutoDownloadNetwork.Mobile))
        assertFalse(m.isEnabled(MediaAutoDownloadType.Document, MediaAutoDownloadNetwork.Mobile))

        // Roaming: all OFF
        assertFalse(m.isEnabled(MediaAutoDownloadType.Image, MediaAutoDownloadNetwork.Roaming))
        assertFalse(m.isEnabled(MediaAutoDownloadType.Audio, MediaAutoDownloadNetwork.Roaming))
        assertFalse(m.isEnabled(MediaAutoDownloadType.Video, MediaAutoDownloadNetwork.Roaming))
        assertFalse(m.isEnabled(MediaAutoDownloadType.Document, MediaAutoDownloadNetwork.Roaming))

        // Metered: everything OFF (#2699)
        assertFalse(m.isEnabled(MediaAutoDownloadType.Image, MediaAutoDownloadNetwork.Metered))
        assertFalse(m.isEnabled(MediaAutoDownloadType.Audio, MediaAutoDownloadNetwork.Metered))
        assertFalse(m.isEnabled(MediaAutoDownloadType.Video, MediaAutoDownloadNetwork.Metered))
        assertFalse(m.isEnabled(MediaAutoDownloadType.Document, MediaAutoDownloadNetwork.Metered))
    }

    @Test
    fun shouldAutoDownloadSingleNetwork() {
        val m = MediaAutoDownloadMatrix.DEFAULT
        // Video@WiFi is ON, so a Wi-Fi-only connection auto-downloads video.
        assertTrue(m.shouldAutoDownload(MediaAutoDownloadType.Video, setOf(MediaAutoDownloadNetwork.WiFi)))
    }

    @Test
    fun emptyActiveNetworksNeverAutoDownloads() {
        val m = MediaAutoDownloadMatrix.DEFAULT
        assertFalse(m.shouldAutoDownload(MediaAutoDownloadType.Image, emptySet()))
        assertFalse(m.shouldAutoDownload(MediaAutoDownloadType.Video, emptySet()))
    }

    /** A metered hotspot and a VPN with mixed upstreams cannot borrow the mobile allowance. */
    @Test
    fun meteredCellularAndWifiUseIndependentRows() {
        val m = MediaAutoDownloadMatrix.DEFAULT
        // {WiFi, Metered}: Video is ON@WiFi but OFF@Metered -> no.
        assertFalse(
            m.shouldAutoDownload(
                MediaAutoDownloadType.Video,
                setOf(MediaAutoDownloadNetwork.WiFi, MediaAutoDownloadNetwork.Metered),
            ),
        )
        // {WiFi, Metered}: Image is ON@WiFi but OFF@Metered -> no (#2699).
        assertFalse(
            m.shouldAutoDownload(
                MediaAutoDownloadType.Image,
                setOf(MediaAutoDownloadNetwork.WiFi, MediaAutoDownloadNetwork.Metered),
            ),
        )
        // Ordinary cellular is controlled by Mobile alone.
        assertTrue(
            m.shouldAutoDownload(
                MediaAutoDownloadType.Image,
                setOf(MediaAutoDownloadNetwork.Mobile, MediaAutoDownloadNetwork.Metered),
            ),
        )
        // A metered VPN whose stale tunnel still reports Wi-Fi and cellular stays denied.
        assertFalse(
            m.shouldAutoDownload(
                MediaAutoDownloadType.Image,
                setOf(MediaAutoDownloadNetwork.WiFi, MediaAutoDownloadNetwork.Mobile, MediaAutoDownloadNetwork.Metered),
            ),
        )
        // An explicit metered opt-in restores it on exactly that connection.
        assertTrue(
            m
                .withToggle(MediaAutoDownloadType.Image, MediaAutoDownloadNetwork.Metered, on = true)
                .shouldAutoDownload(
                    MediaAutoDownloadType.Image,
                    setOf(MediaAutoDownloadNetwork.WiFi, MediaAutoDownloadNetwork.Metered),
                ),
        )
    }

    /** Each transport uses one switch, with no implicit dependency on another enabled row. */
    @Test
    fun independentRowsCoverRoamingHotspotsAndCellular() {
        val image = MediaAutoDownloadType.Image
        val mobile = MediaAutoDownloadNetwork.Mobile
        val wifi = MediaAutoDownloadNetwork.WiFi
        val cost = MediaAutoDownloadNetwork.Metered
        val roaming = MediaAutoDownloadNetwork.Roaming
        val routes =
            mapOf(
                setOf(mobile) to mobile,
                setOf(mobile, cost) to mobile,
                setOf(mobile, roaming, cost) to roaming,
                setOf(mobile, roaming) to roaming,
                setOf(wifi, cost) to cost,
                setOf(cost) to cost,
                setOf(wifi) to wifi,
            )
        for (row in MediaAutoDownloadNetwork.entries) {
            val matrix = MediaAutoDownloadMatrix(setOf(image to row))
            routes.forEach { (flags, expected) ->
                assertEquals(row == expected, matrix.shouldAutoDownload(image, flags))
            }
            assertFalse(matrix.shouldAutoDownload(image, emptySet()))
        }
    }

    @Test
    fun cellularRoamingEvaluatesEveryMatchingNetwork() {
        val m = MediaAutoDownloadMatrix.DEFAULT
        // {Mobile, Roaming}: Image is ON@Mobile but OFF@Roaming -> no.
        assertFalse(
            m.shouldAutoDownload(
                MediaAutoDownloadType.Image,
                setOf(MediaAutoDownloadNetwork.Mobile, MediaAutoDownloadNetwork.Roaming),
            ),
        )
    }

    @Test
    fun roamingOffWinsOverWifiOn() {
        // A type ON for Wi-Fi but OFF for Roaming, active {WiFi, Roaming} -> no.
        val m =
            MediaAutoDownloadMatrix(emptySet())
                .withToggle(MediaAutoDownloadType.Video, MediaAutoDownloadNetwork.WiFi, on = true)
        assertFalse(
            m.shouldAutoDownload(
                MediaAutoDownloadType.Video,
                setOf(MediaAutoDownloadNetwork.WiFi, MediaAutoDownloadNetwork.Roaming),
            ),
        )
    }

    @Test
    fun withToggleIsImmutableAndDoesNotMutateOriginal() {
        val original = MediaAutoDownloadMatrix(emptySet())
        val toggled = original.withToggle(MediaAutoDownloadType.Audio, MediaAutoDownloadNetwork.Mobile, on = true)
        assertFalse(original.isEnabled(MediaAutoDownloadType.Audio, MediaAutoDownloadNetwork.Mobile))
        assertTrue(toggled.isEnabled(MediaAutoDownloadType.Audio, MediaAutoDownloadNetwork.Mobile))
        assertNotEquals(original, toggled)
    }

    @Test
    fun withToggleOffRemovesCell() {
        val m =
            MediaAutoDownloadMatrix.DEFAULT
                .withToggle(MediaAutoDownloadType.Image, MediaAutoDownloadNetwork.WiFi, on = false)
        assertFalse(m.isEnabled(MediaAutoDownloadType.Image, MediaAutoDownloadNetwork.WiFi))
    }

    /** The shipped default and a custom matrix both survive a preference round trip. */
    @Test
    fun serializeDeserializeRoundTrips() {
        val original = MediaAutoDownloadMatrix.DEFAULT
        val roundTripped = MediaAutoDownloadMatrix.fromPreference(original.toPreference())
        assertEquals(original, roundTripped)
        val custom =
            MediaAutoDownloadMatrix(emptySet())
                .withToggle(MediaAutoDownloadType.Document, MediaAutoDownloadNetwork.WiFi, on = true)
                .withToggle(MediaAutoDownloadType.Video, MediaAutoDownloadNetwork.Roaming, on = true)
        assertEquals(custom, MediaAutoDownloadMatrix.fromPreference(custom.toPreference()))

        // An explicit metered opt-in reloads as itself rather than as the shipped default.
        val meteredOptIn =
            MediaAutoDownloadMatrix.DEFAULT
                .withToggle(MediaAutoDownloadType.Image, MediaAutoDownloadNetwork.Metered, on = true)
        assertEquals(meteredOptIn, MediaAutoDownloadMatrix.fromPreference(meteredOptIn.toPreference()))
        assertNotEquals(MediaAutoDownloadMatrix.DEFAULT, meteredOptIn)
    }

    @Test
    fun deserializeGarbageIsEmptySafeAndDoesNotThrow() {
        assertEquals(MediaAutoDownloadMatrix(emptySet()), MediaAutoDownloadMatrix.fromPreference(null))
        assertEquals(MediaAutoDownloadMatrix(emptySet()), MediaAutoDownloadMatrix.fromPreference(""))
        assertEquals(MediaAutoDownloadMatrix(emptySet()), MediaAutoDownloadMatrix.fromPreference("not-a-cell,also::bad,foo:bar"))
        // A mix of valid and garbage tokens keeps only the valid cells.
        val mixed = MediaAutoDownloadMatrix.fromPreference("image:wifi,garbage,video:roaming")
        assertTrue(mixed.isEnabled(MediaAutoDownloadType.Image, MediaAutoDownloadNetwork.WiFi))
        assertTrue(mixed.isEnabled(MediaAutoDownloadType.Video, MediaAutoDownloadNetwork.Roaming))
        assertFalse(mixed.isEnabled(MediaAutoDownloadType.Audio, MediaAutoDownloadNetwork.WiFi))
    }

    @Test
    fun matchingMapsWifiAndCellularTransportsToTheirConditions() {
        // #984: the same fan-out now feeds the callback-maintained snapshot.
        assertEquals(
            setOf(MediaAutoDownloadNetwork.WiFi),
            MediaAutoDownloadNetwork.matching(
                hasWifiTransport = true,
                hasCellularTransport = false,
                isRoaming = false,
                isMetered = false,
            ),
        )
        assertEquals(
            setOf(MediaAutoDownloadNetwork.Mobile, MediaAutoDownloadNetwork.Metered),
            MediaAutoDownloadNetwork.matching(
                hasWifiTransport = false,
                hasCellularTransport = true,
                isRoaming = false,
                isMetered = true,
            ),
        )
    }

    @Test
    fun matchingCountsRoamingOnlyOnCellular() {
        // Roaming without the cellular transport (a VPN quirk) must not gate on the Roaming row.
        assertEquals(
            setOf(MediaAutoDownloadNetwork.Mobile, MediaAutoDownloadNetwork.Roaming, MediaAutoDownloadNetwork.Metered),
            MediaAutoDownloadNetwork.matching(
                hasWifiTransport = false,
                hasCellularTransport = true,
                isRoaming = true,
                isMetered = true,
            ),
        )
        assertEquals(
            setOf(MediaAutoDownloadNetwork.WiFi),
            MediaAutoDownloadNetwork.matching(
                hasWifiTransport = true,
                hasCellularTransport = false,
                isRoaming = true,
                isMetered = false,
            ),
        )
    }

    /** An unknown or offline connection reports no conditions, and the gate fails closed. */
    @Test
    fun matchingUnknownConnectionYieldsEmptySoTheGateSaysNo() {
        val none =
            MediaAutoDownloadNetwork.matching(
                hasWifiTransport = false,
                hasCellularTransport = false,
                isRoaming = false,
                isMetered = false,
            )
        assertTrue(none.isEmpty())
        assertFalse(MediaAutoDownloadMatrix.DEFAULT.shouldAutoDownload(MediaAutoDownloadType.Image, none))
    }
}
