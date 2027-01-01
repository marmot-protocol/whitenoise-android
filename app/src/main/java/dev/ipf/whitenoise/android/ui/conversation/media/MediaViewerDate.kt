package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.ui.common.currentDateTimeDisplay
import dev.ipf.whitenoise.android.ui.common.rememberDisplayZone

/** The date and time the viewer shows for a photo or video, in the phone's current time zone. */
@Composable
internal fun rememberViewerDateLabel(recordedAt: ULong): String {
    val locale = LocalConfiguration.current.locales[0]
    val display = currentDateTimeDisplay()
    val zone = rememberDisplayZone()
    return remember(recordedAt, locale, zone, display) {
        // Like the platform label it replaces, this year's dates omit the year.
        IdentityFormatter.dateTime(
            recordedAt,
            locale,
            zone,
            display,
            withoutYear = IdentityFormatter.isCurrentYear(recordedAt, zone),
        )
    }
}
