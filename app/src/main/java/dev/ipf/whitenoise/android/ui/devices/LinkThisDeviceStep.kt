package dev.ipf.whitenoise.android.ui.devices

import dev.ipf.marmotkit.DeviceLinkSnapshotFfi
import dev.ipf.whitenoise.android.R

/**
 * The step while no read of MDK's link has succeeded and the last one failed. The page cannot tell a link under way
 * from none, so it neither offers a new attempt nor says a link was lost: Retry reads again and Close leaves (#6219).
 */
internal fun unreadLinkStep(): DeviceLinkStep =
    DeviceLinkStep(
        title = R.string.link_device_this_title,
        detail = R.string.link_device_read_failed,
        primary = DeviceLinkAction.Retry,
        secondary = DeviceLinkAction.Close,
    )

/**
 * The step the new device's link page shows for MDK's last successful [snapshot], null while no read has succeeded.
 * While [starting] it waits. With no successful read, the last read failed, so it says the check failed and offers
 * Retry. Only a snapshot that lists no link here, after the page saw one [underWay], says the link was interrupted
 * (#6219).
 */
internal fun linkThisDeviceStep(
    snapshot: DeviceLinkSnapshotFfi?,
    starting: Boolean,
    underWay: Boolean,
): DeviceLinkStep {
    val state = snapshot?.newDevice
    return when {
        state != null -> newDeviceLinkStep(state)
        starting -> notStartedLinkStep(starting = true)
        snapshot == null -> unreadLinkStep()
        underWay -> lostLinkStep()
        else -> notStartedLinkStep(starting = false)
    }
}
