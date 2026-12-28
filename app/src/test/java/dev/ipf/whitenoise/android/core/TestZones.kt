package dev.ipf.whitenoise.android.core

import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * The fixed-offset zone in which [instant] falls within the given local [hour]. Two hours on either side of midnight
 * can give two zones with different dates or with the same date, so a test that expects a date has to read it in the
 * zone the screen uses.
 */
internal fun zoneWhereTheHourIs(
    hour: Int,
    instant: Instant,
): ZoneId {
    val utcHour = instant.atOffset(ZoneOffset.UTC).hour
    return ZoneId.ofOffset("GMT", ZoneOffset.ofHours(Math.floorMod(hour - utcHour + 12, 24) - 12))
}
