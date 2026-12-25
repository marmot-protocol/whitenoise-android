package dev.ipf.whitenoise.android.ui.medialibrary

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import dev.ipf.whitenoise.android.core.DateTimeDisplay
import dev.ipf.whitenoise.android.core.DateTimeFormatState
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.ui.common.currentDateTimeDisplay
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.FormatStyle
import java.util.Locale

/**
 * The phone's time zone for shared media: its months, its row times and its calendar days. The value changes only with
 * the zone, so a new day alone does not group anything again.
 */
@Composable
internal fun rememberSharedMediaZone(): ZoneId {
    val clockRevision = DateTimeFormatState.wallClockRevision
    return remember(clockRevision) { ZoneId.systemDefault() }
}

/**
 * The time on a shared file, link or voice row, for [recordedAt] in epoch seconds. A row that stays on screen gets a
 * new label when the date, the clock or the time zone changes. A row under a month heading passes the [zone] of its
 * section, so both change together.
 */
@Composable
internal fun rememberRelativeTimestamp(
    recordedAt: ULong,
    zone: ZoneId = rememberSharedMediaZone(),
): String {
    val locale = LocalConfiguration.current.locales[0]
    val display = currentDateTimeDisplay()
    val clockRevision = DateTimeFormatState.wallClockRevision
    return remember(recordedAt, zone, locale, display, clockRevision) {
        relativeTimestamp(recordedAt, zone, locale, display)
    }
}

/** The clock time for a stamp from today in [zone] and the calendar date for an older one. */
private fun relativeTimestamp(
    recordedAtSeconds: ULong,
    zone: ZoneId,
    locale: Locale,
    display: DateTimeDisplay,
): String {
    val sameDay = IdentityFormatter.localDate(recordedAtSeconds, zone) == LocalDate.now(zone)
    return IdentityFormatter.dateTime(
        recordedAtSeconds,
        locale,
        zone,
        display,
        dateStyle = if (sameDay) null else FormatStyle.MEDIUM,
        timeStyle = if (sameDay) FormatStyle.SHORT else null,
        withoutYear = IdentityFormatter.isCurrentYear(recordedAtSeconds, zone),
    )
}
