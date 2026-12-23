package dev.ipf.whitenoise.android.ui.devices

import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.LinkedDeviceAction
import org.junit.Assert.assertEquals
import org.junit.Test

/** A native removal refusal directs recovery according to the approver and link age. */
class PendingDeviceRemovalAdviceCoverageTest {
    private val early = FIXTURE_LINKED_AT + 3_599
    private val cleanup = AppText.Resource(R.string.device_link_pending_cleanup_window)
    private val next = AppText.Resource(R.string.device_link_pending_next_step)
    private val unknown = AppText.Resource(R.string.device_link_pending_approver_unknown)

    /** Two devices with the same label still receive slot-specific advice. */
    @Test fun thisDeviceRecognizedBySlotEvenWhenLabelsMatch() {
        val roster = linkedBy("self")
        val sameLabel = roster.copy(thisDevice = roster.thisDevice?.copy(label = "Laptop"))
        val here = AppText.Resource(R.string.device_link_pending_approver_here)
        assertEquals(listOf(here, cleanup, next), pendingDeviceRemovalAdvice(sameLabel, "tablet", early))
    }

    /** A recent link on a listed sibling gives the approving label and cleanup advice. */
    @Test fun anotherListedApproverUsesItsLabel() {
        val named = AppText.Resource(R.string.device_link_pending_approver_named, listOf(AppText.Plain("Laptop")))
        assertEquals(listOf(named, cleanup, next), pendingDeviceRemovalAdvice(linkedBy("laptop"), "tablet", early))
    }

    /** An approving row with no label retains the roster's localized display name. */
    @Test fun anUnlabeledApproverUsesTheRosterFallback() {
        val unnamed = AppText.Resource(R.string.linked_devices_unnamed)
        val named = AppText.Resource(R.string.device_link_pending_approver_named, listOf(unnamed))
        assertEquals(listOf(named, cleanup, next), pendingDeviceRemovalAdvice(linkedBy("desk"), "tablet", early))
    }

    /** Missing approval metadata still gives a next step without a time estimate. */
    @Test fun missingApproverOrTargetGivesNoWaitingEstimate() {
        assertEquals(listOf(unknown), pendingDeviceRemovalAdvice(linkedBy(null), "tablet", early))
        assertEquals(listOf(unknown), pendingDeviceRemovalAdvice(linkedBy("missing"), "tablet", early))
        assertEquals(listOf(unknown), pendingDeviceRemovalAdvice(linkedBy("laptop"), "missing", early))
        assertEquals(listOf(unknown), pendingDeviceRemovalAdvice(null, "tablet", early))
    }

    /** The one-hour boundary, a future time and the missing timestamp omit the cleanup estimate. */
    @Test fun anHourElapsedOrAnUnusableTimestampGivesNoWaitingEstimate() {
        val named = AppText.Resource(R.string.device_link_pending_approver_named, listOf(AppText.Plain("Laptop")))
        val roster = linkedBy("laptop")
        val expected = listOf(named, next)
        assertEquals(expected, pendingDeviceRemovalAdvice(roster, "tablet", FIXTURE_LINKED_AT + 3_600))
        assertEquals(expected, pendingDeviceRemovalAdvice(roster, "tablet", FIXTURE_LINKED_AT + 3_601))
        assertEquals(expected, pendingDeviceRemovalAdvice(roster, "tablet", FIXTURE_LINKED_AT - 1))
        val missing = roster.copy(others = roster.others.map { it.copy(linkedAtSeconds = 0) })
        assertEquals(expected, pendingDeviceRemovalAdvice(missing, "tablet", early))
    }

    /** The new busy wording is scoped to the Repair action. */
    @Test fun onlyRepairGetsTheBusyMessageWithoutAnEstimate() {
        for (action in LinkedDeviceAction.entries) {
            val expected =
                if (action == LinkedDeviceAction.Repair) R.string.device_repair_busy else R.string.device_action_busy
            assertEquals(expected, deviceBusyMessage(action))
        }
    }

    /** Set the target row's approval source independently of the visible device labels. */
    private fun linkedBy(slot: String?) =
        fixtureRoster().let { roster ->
            roster.copy(others = roster.others.map { it.copy(linkedBySlotIdHex = slot) })
        }
}
