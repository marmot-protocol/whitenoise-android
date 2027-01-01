package dev.ipf.whitenoise.android.ui.devices

import androidx.annotation.StringRes
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.marmotkit.DeviceLinkAttemptStateFfi
import dev.ipf.marmotkit.DeviceLinkEndReasonFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.state.DeviceLinkActivityView
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsSection
import dev.ipf.whitenoise.android.ui.settings.SettingsValue
import java.time.format.FormatStyle

internal const val LINKED_DEVICES_ACTIVITY_TAG = "linked_devices.activity"

/** Read-only incoming requests, with no placeholder, pairing codes, navigation or approval actions. */
internal fun LazyListScope.linkedDevicesActivity(view: DeviceLinkActivityView?) {
    if (view == null) return
    item(key = "section.link-activity") {
        SettingsSection(
            title = stringResource(R.string.link_activity_section),
            explanation = stringResource(R.string.link_activity_explanation),
        )
    }
    item(key = "link-activity.rows") {
        SettingsGroup(modifier = Modifier.testTag(LINKED_DEVICES_ACTIVITY_TAG)) {
            view.rows.forEach { attempt ->
                row("link-activity:${attempt.attemptId}") { context ->
                    SettingsValue(
                        context = context,
                        title = stringResource(linkActivityStateLabel(attempt.state)),
                        value = linkActivityTime(attempt.receivedAt),
                        supporting = linkActivityReason(attempt.state)?.let { stringResource(it) },
                        modifier = Modifier.testTag("$LINKED_DEVICES_ACTIVITY_TAG.${attempt.attemptId}"),
                        leading = { SettingsLeadingIcon(R.drawable.ic_device) },
                    )
                }
            }
        }
    }
}

/** Uses absolute, localized receipt time so the passive list needs no ticking timer. */
internal fun linkActivityTime(receivedAt: ULong): String =
    IdentityFormatter.dateTime(
        receivedAt,
        dateStyle = FormatStyle.MEDIUM,
        timeStyle = FormatStyle.SHORT,
    )

/** Exhaustive MDK state labels; no state implies the user may approve from this passive surface. */
@StringRes
internal fun linkActivityStateLabel(state: DeviceLinkAttemptStateFfi): Int =
    when (state) {
        DeviceLinkAttemptStateFfi.Pending -> R.string.link_activity_pending
        DeviceLinkAttemptStateFfi.Linking -> R.string.link_activity_linking
        DeviceLinkAttemptStateFfi.Linked -> R.string.link_activity_linked
        DeviceLinkAttemptStateFfi.CannotLink -> R.string.link_activity_cannot_link
        is DeviceLinkAttemptStateFfi.Ended -> linkActivityEndLabel(state.reason)
    }

/** Why a blocked request was refused, in the words of the chat list's notice for it. Other rows need no reason. */
@StringRes
internal fun linkActivityReason(state: DeviceLinkAttemptStateFfi): Int? {
    val rejected = (state as? DeviceLinkAttemptStateFfi.Ended)?.reason == DeviceLinkEndReasonFfi.REJECTED
    return if (rejected) R.string.link_request_blocked_reason else null
}

/** Neutral end labels: cancellation reasons may include superseded or rate-limited requests. */
@StringRes
internal fun linkActivityEndLabel(reason: DeviceLinkEndReasonFfi): Int =
    when (reason) {
        DeviceLinkEndReasonFfi.CANCELLED -> R.string.link_activity_ended_cancelled
        DeviceLinkEndReasonFfi.CANCELLED_ELSEWHERE -> R.string.link_activity_ended_cancelled_elsewhere
        DeviceLinkEndReasonFfi.CODES_DIFFER -> R.string.link_activity_ended_codes_differ
        DeviceLinkEndReasonFfi.VERIFICATION_FAILED -> R.string.link_activity_ended_verification_failed
        DeviceLinkEndReasonFfi.TIMED_OUT -> R.string.link_activity_ended_timed_out
        DeviceLinkEndReasonFfi.ANSWERED_ELSEWHERE -> R.string.link_activity_ended_answered_elsewhere
        DeviceLinkEndReasonFfi.CANNOT_LINK -> R.string.link_activity_ended_cannot_link
        DeviceLinkEndReasonFfi.UPDATE_OTHER_DEVICE -> R.string.link_activity_ended_update_other
        DeviceLinkEndReasonFfi.REJECTED -> R.string.link_request_blocked_title
        DeviceLinkEndReasonFfi.LINK_FAILED -> R.string.link_activity_ended_link_failed
    }
