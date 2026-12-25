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
 * The time on a shared file, link or voice row, for [recordedAt] in epoch seconds. A row that stays on screen gets a
 * new label when the date, the clock or the time zone changes.
 */
@Composable
internal fun rememberRelativeTimestamp(recordedAt: ULong): String {
    val locale = LocalConfiguration.current.locales[0]
    val display = currentDateTimeDisplay()
    val clockRevision = DateTimeFormatState.wallClockRevision
    return remember(recordedAt, locale, display, clockRevision) { relativeTimestamp(recordedAt, locale, display) }
}

/** The clock time for a stamp from today and the calendar date for an older one. */
private fun relativeTimestamp(
    recordedAtSeconds: ULong,
    locale: Locale,
    display: DateTimeDisplay,
): String {
    val zone = ZoneId.systemDefault()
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
