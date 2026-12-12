package dev.ipf.whitenoise.android.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

class MessageInfoFormatTest {
    @Test
    fun exactTimestampRetainsItsSentinelAndBoundariesInExtremeZones() {
        val maximum = 253_402_300_799uL
        for (zone in listOf(ZoneId.of("Etc/GMT+12"), ZoneId.of("Pacific/Kiritimati"))) {
            for (seconds in listOf(0uL, maximum, maximum + 1uL, 18_446_744_073_709_552uL, ULong.MAX_VALUE)) {
                val expected =
                    if (seconds != 0uL && seconds <= maximum) {
                        DateTimeFormatter
                            .ofLocalizedDateTime(FormatStyle.LONG, FormatStyle.LONG)
                            .withLocale(US)
                            .withZone(zone)
                            .format(Instant.ofEpochSecond(seconds.toLong()))
                    } else {
                        ""
                    }
                assertEquals(expected, formatExactTimestamp(seconds, zone, US))
            }
        }
    }

    @Test
    fun formatTimestamp_emptyForUnsetSentinel() = assertEquals("", formatExactTimestamp(0uL, UTC, US))

    @Test
    fun formatTimestamp_emptyForULongAboveInstantMax() {
        assertEquals("", formatExactTimestamp(Instant.MAX.epochSecond.toULong() + 1uL, UTC, US))
        assertEquals("", formatExactTimestamp(ULong.MAX_VALUE, UTC, US))
    }

    @Test
    fun formatTimestamp_rendersAbsoluteValueInGivenZone() {
        val text = formatExactTimestamp(SAMPLE_TS, UTC, US)
        assertTrue("got: $text", text.contains("June"))
        assertTrue("got: $text", text.contains("2026"))
        assertTrue("got: $text", text.contains("14:22"))
    }

    @Test
    fun formatTimestamp_zoneShiftsRendering() {
        val utc = formatExactTimestamp(SAMPLE_TS, UTC, US)
        val tokyo = formatExactTimestamp(SAMPLE_TS, ZoneId.of("Asia/Tokyo"), US)
        assertTrue("utc=$utc tokyo=$tokyo", utc != tokyo)
        assertTrue("got tokyo=$tokyo", tokyo.contains("June 7"))
        assertTrue("got utc=$utc", utc.contains("June 6"))
    }

    @Test
    fun formatTimestamp_includesTimezone() {
        val text = formatExactTimestamp(SAMPLE_TS, UTC, US)
        assertTrue("got: $text", text.contains("UTC") || text.contains("Coordinated Universal Time"))
    }

    @Test
    fun formatTimestamp_localeChangesMonthName() {
        val englishMonth = formatExactTimestamp(SAMPLE_TS, UTC, US)
        val germanMonth = formatExactTimestamp(SAMPLE_TS, UTC, Locale.GERMAN)
        assertTrue("english=$englishMonth", englishMonth.contains("June"))
        assertTrue("german=$germanMonth", germanMonth.contains("Juni"))
    }

    @Test
    fun shortHex_blankReturnsBlank() = assertEquals("", shortHex(""))

    @Test
    fun shortHex_shortInputReturnsUnchanged() = assertEquals("abc", shortHex("abc", head = 8, tail = 4))

    @Test
    fun shortHex_boundaryLengthReturnsUnchanged() {
        assertEquals("abcdef012345", shortHex("abcdef012345", head = 8, tail = 4))
    }

    @Test
    fun shortHex_longInputTruncatesWithEllipsis() {
        val pubkey = "abcdef0123456789".repeat(4)
        assertEquals("abcdef01…6789", shortHex(pubkey, head = 8, tail = 4))
    }

    @Test
    fun shortHex_customHeadAndTail() = assertEquals("ab…ef", shortHex("abcdef", head = 2, tail = 2))

    @Test
    fun absDelta_zeroWhenEqual() {
        assertEquals(0uL, absDelta(100uL, 100uL))
        assertEquals(0uL, absDelta(0uL, 0uL))
    }

    @Test
    fun absDelta_symmetric() = assertEquals(absDelta(100uL, 90uL), absDelta(90uL, 100uL))

    @Test
    fun absDelta_doesNotUnderflow() = assertEquals(7uL, absDelta(3uL, 10uL))

    @Test
    fun shouldShowOriginal_falseWhenEitherUnset() {
        assertFalse(shouldShowOriginalTimestamp(0uL, 1_000uL))
        assertFalse(shouldShowOriginalTimestamp(1_000uL, 0uL))
        assertFalse(shouldShowOriginalTimestamp(0uL, 0uL))
    }

    @Test
    fun shouldShowOriginal_falseWhenWithinDefaultSkewTolerance() {
        assertFalse(shouldShowOriginalTimestamp(1_000uL, 1_000uL))
        assertFalse(shouldShowOriginalTimestamp(1_000uL, 1_005uL))
        assertFalse(shouldShowOriginalTimestamp(1_005uL, 1_000uL))
    }

    @Test
    fun shouldShowOriginal_trueJustAboveThreshold() {
        assertTrue(shouldShowOriginalTimestamp(1_000uL, 1_006uL))
        assertTrue(shouldShowOriginalTimestamp(1_006uL, 1_000uL))
    }

    @Test
    fun shouldShowOriginal_honorsCustomThreshold() {
        assertTrue(shouldShowOriginalTimestamp(1_000uL, 1_001uL, thresholdSeconds = 0uL))
        assertFalse(shouldShowOriginalTimestamp(1_000uL, 1_000uL, thresholdSeconds = 0uL))
    }

    @Test
    fun labelFor_mapsEveryEnumVariant() {
        val labels = MessageStatusLabels(pending = "p", sent = "s", received = "r", failed = "f")
        assertEquals("p", labelFor(MessageStatus.Pending, labels))
        assertEquals("s", labelFor(MessageStatus.Sent, labels))
        assertEquals("r", labelFor(MessageStatus.Received, labels))
        assertEquals("f", labelFor(MessageStatus.Failed, labels))
    }

    @Test
    fun formatTimestamp_emptyWhereTheZonedDateWouldOverflow() {
        assertEquals("", formatExactTimestamp(Instant.MAX.epochSecond.toULong(), UTC, US))
        assertEquals("", formatExactTimestamp(40_000_000_000_000_000uL, ZoneId.of("Pacific/Kiritimati"), US))
        assertEquals("", formatExactTimestamp(Long.MAX_VALUE.toULong(), UTC, US))
        assertTrue(formatExactTimestamp(253_402_300_799uL, ZoneId.of("Pacific/Kiritimati"), US).isNotEmpty())
    }

    private companion object {
        const val SAMPLE_TS = 1_780_787_662uL
        val UTC: ZoneId = ZoneId.of("UTC")
        val US: Locale = Locale.US
    }
}
