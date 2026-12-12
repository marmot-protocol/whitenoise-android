package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.state.MediaAutoDownloadMatrix.Companion.DEFAULT
import dev.ipf.whitenoise.android.state.MediaAutoDownloadMatrix.Companion.fromPreference
import dev.ipf.whitenoise.android.state.MediaAutoDownloadNetwork.Metered
import dev.ipf.whitenoise.android.state.MediaAutoDownloadNetwork.Mobile
import dev.ipf.whitenoise.android.state.MediaAutoDownloadNetwork.Roaming
import dev.ipf.whitenoise.android.state.MediaAutoDownloadNetwork.WiFi
import dev.ipf.whitenoise.android.state.MediaAutoDownloadType.Audio
import dev.ipf.whitenoise.android.state.MediaAutoDownloadType.Document
import dev.ipf.whitenoise.android.state.MediaAutoDownloadType.Image
import dev.ipf.whitenoise.android.state.MediaAutoDownloadType.Video
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaAutoDownloadMatrixTest {
    @Test
    fun defaultMatchesSuggestedTableCellByCell() {
        val enabled = setOf(Image to WiFi, Audio to WiFi, Video to WiFi, Image to Mobile, Audio to Mobile)
        for (net in MediaAutoDownloadNetwork.entries) {
            for (type in MediaAutoDownloadType.entries) {
                assertEquals("$type@$net", (type to net) in enabled, DEFAULT.isEnabled(type, net))
            }
        }
    }

    @Test
    fun shouldAutoDownloadSingleNetwork() {
        assertTrue(DEFAULT.shouldAutoDownload(Video, setOf(WiFi)))
    }

    @Test
    fun emptyActiveNetworksNeverAutoDownloads() {
        assertFalse(DEFAULT.shouldAutoDownload(Image, emptySet()))
        assertFalse(DEFAULT.shouldAutoDownload(Video, emptySet()))
    }

    @Test
    fun mostRestrictiveRuleAppliesAcrossMatchingNetworks() {
        assertFalse(DEFAULT.shouldAutoDownload(Video, setOf(WiFi, Metered)))
        assertFalse(DEFAULT.shouldAutoDownload(Image, setOf(WiFi, Metered)))
        assertFalse(DEFAULT.shouldAutoDownload(Image, setOf(Mobile, Metered)))
        assertFalse(DEFAULT.shouldAutoDownload(Image, setOf(WiFi, Mobile, Metered)))
        assertTrue(DEFAULT.withToggle(Image, Metered, on = true).shouldAutoDownload(Image, setOf(WiFi, Metered)))
    }

    @Test
    fun cellularRoamingEvaluatesEveryMatchingNetwork() {
        assertFalse(DEFAULT.shouldAutoDownload(Image, setOf(Mobile, Roaming)))
    }

    @Test
    fun roamingOffWinsOverWifiOn() {
        val matrix = MediaAutoDownloadMatrix(emptySet()).withToggle(Video, WiFi, on = true)
        assertFalse(matrix.shouldAutoDownload(Video, setOf(WiFi, Roaming)))
    }

    @Test
    fun withToggleIsImmutableAndDoesNotMutateOriginal() {
        val original = MediaAutoDownloadMatrix(emptySet())
        val toggled = original.withToggle(Audio, Mobile, on = true)
        assertFalse(original.isEnabled(Audio, Mobile))
        assertTrue(toggled.isEnabled(Audio, Mobile))
        assertNotEquals(original, toggled)
    }

    @Test
    fun withToggleOffRemovesCell() {
        assertFalse(DEFAULT.withToggle(Image, WiFi, on = false).isEnabled(Image, WiFi))
    }

    @Test
    fun serializeDeserializeRoundTrips() {
        assertEquals(DEFAULT, fromPreference(DEFAULT.toPreference()))
        val custom =
            MediaAutoDownloadMatrix(emptySet())
                .withToggle(Document, WiFi, on = true)
                .withToggle(Video, Roaming, on = true)
        assertEquals(custom, fromPreference(custom.toPreference()))
        val meteredOptIn = DEFAULT.withToggle(Image, Metered, on = true)
        assertEquals(meteredOptIn, fromPreference(meteredOptIn.toPreference()))
        assertNotEquals(DEFAULT, meteredOptIn)
    }

    @Test
    fun deserializeGarbageIsEmptySafeAndDoesNotThrow() {
        val empty = MediaAutoDownloadMatrix(emptySet())
        assertEquals(empty, fromPreference(null))
        assertEquals(empty, fromPreference(""))
        assertEquals(empty, fromPreference("not-a-cell,also::bad,foo:bar"))
        val mixed = fromPreference("image:wifi,garbage,video:roaming")
        assertTrue(mixed.isEnabled(Image, WiFi))
        assertTrue(mixed.isEnabled(Video, Roaming))
        assertFalse(mixed.isEnabled(Audio, WiFi))
    }

    @Test
    fun matchingMapsWifiAndCellularTransportsToTheirConditions() {
        assertEquals(setOf(WiFi), MediaAutoDownloadNetwork.matching(true, false, isRoaming = false, isMetered = false))
        assertEquals(
            setOf(Mobile, Metered),
            MediaAutoDownloadNetwork.matching(false, true, isRoaming = false, isMetered = true),
        )
    }

    @Test
    fun matchingCountsRoamingOnlyOnCellular() {
        assertEquals(
            setOf(Mobile, Roaming, Metered),
            MediaAutoDownloadNetwork.matching(false, true, isRoaming = true, isMetered = true),
        )
        assertEquals(setOf(WiFi), MediaAutoDownloadNetwork.matching(true, false, isRoaming = true, isMetered = false))
    }

    @Test
    fun matchingUnknownConnectionYieldsEmptySoTheGateSaysNo() {
        val none = MediaAutoDownloadNetwork.matching(false, false, isRoaming = false, isMetered = false)
        assertTrue(none.isEmpty())
        assertFalse(DEFAULT.shouldAutoDownload(Image, none))
    }
}
