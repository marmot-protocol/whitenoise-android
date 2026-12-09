package dev.ipf.whitenoise.android.ui.conversation.messages

import dev.ipf.whitenoise.android.core.EditVersion
import dev.ipf.whitenoise.android.core.IdentityFormatter
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

/** Revision metadata cannot crash the reader or replace malformed timestamps with an invented time. */
class EditHistoryTimestampTest {
    @Test
    fun actualRevisionConsumerPreservesEpochAndDisplayBoundaryInExtremeZones() {
        val maximum = 253_402_300_799uL
        for (zone in listOf(ZoneId.of("Etc/GMT+12"), ZoneId.of("Pacific/Kiritimati"))) {
            for (seconds in listOf(0uL, maximum, maximum + 1uL, 40_000_000_000_000_000uL, ULong.MAX_VALUE)) {
                val expected =
                    if (seconds <= maximum) {
                        IdentityFormatter.dateTime(
                            Instant.ofEpochSecond(seconds.toLong()),
                            Locale.US,
                            zone,
                            dateStyle = java.time.format.FormatStyle.MEDIUM,
                            timeStyle = java.time.format.FormatStyle.MEDIUM,
                        ) + " (${zone.id})"
                    } else {
                        ""
                    }
                assertEquals(expected, editHistoryRevisionTime(seconds, Locale.US, zone))
            }
        }
    }

    /** Native unsigned overflow has no representable date. */
    @Test fun unsignedMaximumDoesNotFormat() {
        assertEquals("", editHistoryRevisionTime(ULong.MAX_VALUE, Locale.GERMANY, ZoneId.of("UTC")))
    }

    /** An Instant can exist while its localized calendar date cannot. */
    @Test fun instantMaximumAndZoneOverflowDoNotFormat() {
        assertEquals("", editHistoryRevisionTime(Instant.MAX.epochSecond.toULong(), Locale.US, ZoneId.of("UTC")))
        assertEquals("", editHistoryRevisionTime(Instant.MAX.epochSecond.toULong(), Locale.US, ZoneId.of("+18:00")))
    }

    /** Exact accepted epoch seconds retain locale punctuation, seconds and the selected timezone. */
    @Test fun validRevisionPreservesExactLocalizedDateAndZone() {
        assertEquals(
            "15.01.2027, 08:00:00 (UTC)",
            editHistoryRevisionTime(1_800_000_000uL, Locale.GERMANY, ZoneId.of("UTC")),
        )
        assertEquals(
            "15.01.2027, 17:00:00 (Asia/Tokyo)",
            editHistoryRevisionTime(1_800_000_000uL, Locale.GERMANY, ZoneId.of("Asia/Tokyo")),
        )
    }

    @Test
    fun localHistoryKeepsTheOriginalLast() {
        val rows = editHistoryRows("first", 1uL, listOf(version("v1", 2uL), version("v2", 3uL)), editCount = 2)
        assertEquals(listOf(2, 1, 0), rows.map { it.versionNumber })
        assertEquals(listOf("text-v2", "text-v1", "first"), rows.map { it.text })
    }

    @Test
    fun engineHistoryHasNoOriginalRow() {
        val rows = editHistoryRows(null, 1uL, listOf(version("v1", 2uL), version("v2", 3uL)), editCount = 2)
        assertEquals(listOf(2, 1), rows.map { it.versionNumber })
        assertEquals("text-v2", rows.first().text)
    }

    /**
     * A page holding only the newest revisions of a longer history keeps their true numbers, and
     * numbering never drops below one when the edit count lags the page.
     */
    @Test
    fun partialPageNumbersFromTheTotalEditCountAndNeverDropBelowOne() {
        listOf(
            Triple(listOf(version("v4", 5uL), version("v5", 6uL)), 5, listOf(5, 4)),
            Triple(listOf(version("v1", 2uL), version("v2", 3uL)), 1, listOf(2, 1)),
        ).forEach { (versions, editCount, expected) ->
            val rows = editHistoryRows(null, 1uL, versions, editCount = editCount)
            assertEquals("editCount=$editCount", expected, rows.map { it.versionNumber })
        }
    }

    private fun version(
        id: String,
        at: ULong,
    ) = EditVersion(messageIdHex = id, text = "text-$id", recordedAt = at)
}
