package dev.ipf.whitenoise.android.core

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

/** The zones that stand in for a passing midnight hold at every UTC hour, also around year end and 29 February. */
class TestZonesTest {
    /** An item sent three hours ago is from today in the evening zone and from yesterday in the next zone. */
    @Test
    fun midnightPassesBetweenTheZonesAtEveryHour() {
        for (now in instants()) {
            val evening = zoneWhereTheHourIs(22, now)
            val nextMorning = zoneWhereTheHourIs(2, now)
            assertEquals("evening hour at $now", 22, now.atZone(evening).hour)
            assertEquals("next morning hour at $now", 2, now.atZone(nextMorning).hour)
            assertEquals("evening date at $now", dateIn(evening, now), dateIn(evening, sentBefore(now)))
            val yesterday = dateIn(nextMorning, now).minusDays(1)
            assertEquals("next morning date at $now", yesterday, dateIn(nextMorning, sentBefore(now)))
        }
    }

    /** From 11:00 to 14:59 UTC the two zones give the same item different dates, and the label uses the new zone's. */
    @Test
    fun theDateAfterMidnightIsTheOneInTheNewZone() {
        for (now in instants()) {
            val sentAt = sentBefore(now)
            val inEvening = dateIn(zoneWhereTheHourIs(22, now), sentAt)
            val inNextMorning = dateIn(zoneWhereTheHourIs(2, now), sentAt)
            val utcHour = now.atZone(ZoneId.of("UTC")).hour
            val daysBack = if (utcHour in 11..14) 1L else 0L
            assertEquals("date at $now", inEvening.minusDays(daysBack), inNextMorning)
        }
        val noon = Instant.parse("2026-12-24T12:00:00Z")
        assertEquals("Dec 23, 2026", dateLabel(sentBefore(noon), zoneWhereTheHourIs(2, noon)))
        assertEquals("Dec 24, 2026", dateLabel(sentBefore(noon), zoneWhereTheHourIs(22, noon)))
    }

    /** The first and last minute of all 24 UTC hours on an ordinary day, around year end and around 29 February. */
    private fun instants(): List<Instant> =
        listOf("2026-06-15", "2026-12-31", "2027-01-01", "2028-02-28", "2028-02-29", "2028-03-01").flatMap { day ->
            val start = Instant.parse("${day}T00:00:00Z")
            (0L until 24L).flatMap { hour ->
                listOf(start.plusSeconds(hour * 3_600), start.plusSeconds(hour * 3_600 + 3_599))
            }
        }

    /** The moment three hours before [now], when the item was sent. */
    private fun sentBefore(now: Instant): Instant = now.minusSeconds(3 * 3_600)

    /** The calendar date of [instant] in [zone]. */
    private fun dateIn(
        zone: ZoneId,
        instant: Instant,
    ): LocalDate = instant.atZone(zone).toLocalDate()

    /** The app's date label for [sentAt] in [zone]. */
    private fun dateLabel(
        sentAt: Instant,
        zone: ZoneId,
    ): String = IdentityFormatter.dateTime(sentAt, Locale.US, zone, timeStyle = null)
}
