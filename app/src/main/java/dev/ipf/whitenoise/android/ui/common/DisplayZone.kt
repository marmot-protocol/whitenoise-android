package dev.ipf.whitenoise.android.ui.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.core.DateTimeFormatState
import java.time.ZoneId

/**
 * The phone's time zone for a time or date on screen. A label that stays open reads it again when the zone changes,
 * which `ZoneId.systemDefault()` on its own does not cause. The value changes only with the zone.
 */
@Composable
internal fun rememberDisplayZone(): ZoneId {
    val clockRevision = DateTimeFormatState.wallClockRevision
    return remember(clockRevision) { ZoneId.systemDefault() }
}
