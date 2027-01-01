package dev.ipf.whitenoise.android.ui.group

import android.app.UiAutomation
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.AccountDevicesActivationFfi
import dev.ipf.marmotkit.AccountDevicesBlockFfi
import dev.ipf.marmotkit.AccountDevicesBlockerFfi
import dev.ipf.marmotkit.AccountDevicesReadinessFfi
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.BackOptInFixtureActivity
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AccountDevicesAnswer
import dev.ipf.whitenoise.android.state.AccountDevicesReadOwner
import dev.ipf.whitenoise.android.state.AccountDevicesReadRevision
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** GRP-054 on a real Android window. Keep any active screen reader connected during the test. */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class MemberReadinessAccessibilityDeviceTest {
    @get:Rule
    val scenario = ActivityScenarioRule(BackOptInFixtureActivity::class.java)
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val context = runner.targetContext
    private val automation get() = runner.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)

    /** Drives the actual dialog, popup and removal chip through Android accessibility actions. */
    @Test
    fun deviceWarningAndFiltersExposeTheirActionsToAScreenReader() {
        val view = mutableStateOf(GroupMemberListView.DEFAULT)
        val status = blockedMember()
        val block = checkNotNull(status.blockerFor("ada"))
        scenario.scenario.onActivity { activity ->
            activity.setContent {
                WhiteNoiseTheme {
                    Column(Modifier.statusBarsPadding()) {
                        GroupMemberListViewButton(view, status)
                        GroupMemberListViewChips(view)
                        GroupMemberDeviceWarning("Ada", block)
                    }
                }
            }
        }
        val reason = context.getString(accountDevicesBlockReason(block))
        click(context.getString(R.string.group_member_device_warning_description, "Ada", reason))
        awaitNode(reason)
        click(context.getString(R.string.ok))
        val filters = context.getString(R.string.member_list_sort_and_filter)
        click(filters)
        val section = context.getString(R.string.group_account_devices_title)
        awaitNode(section) { it.isHeading }
        val update = context.getString(R.string.group_member_device_filter_update)
        awaitNode(update) { label -> radioFor(label)?.isChecked == false }
        click(update)
        // Compose may expose selection on the radio row while its text lives in a separate child.
        awaitNode(update) { label -> radioFor(label)?.isChecked == true }
        assertEquals(GroupMemberDeviceFilter.NeedsUpdate, view.value.devices)
        assertTrue(automation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK))
        awaitNode(context.resources.getQuantityString(R.plurals.member_list_sort_and_filter_active, 1, 1))
        click(context.getString(R.string.chat_list_search_filter_remove, update))
        awaitNode(filters)
        assertTrue(view.value.isDefault)
    }

    /** Stop at the first control, even when a selected radio button no longer accepts clicks. */
    private fun radioFor(label: AccessibilityNodeInfo): AccessibilityNodeInfo? =
        generateSequence(label) { it.parent }
            .firstOrNull { it.isCheckable || it.isClickable }
            ?.takeIf { it.isCheckable }

    /** Accept a label on a child of the button, as exported by the Android Compose delegate. */
    private fun click(label: String) {
        var node = awaitNode(label)
        while (!node.isClickable) node = checkNotNull(node.parent) { "Missing button for $label" }
        assertTrue(label, node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    /** Re-read the active window as each popup replaces the previous accessibility tree. */
    private fun awaitNode(
        label: String,
        matches: (AccessibilityNodeInfo) -> Boolean = { true },
    ): AccessibilityNodeInfo {
        val deadline = SystemClock.uptimeMillis() + WINDOW_TIMEOUT_MS
        do {
            val pending = ArrayDeque<AccessibilityNodeInfo>()
            automation.rootInActiveWindow?.takeIf { it.packageName == context.packageName }?.let(pending::addLast)
            while (pending.isNotEmpty()) {
                val node = pending.removeFirst()
                val labelled = node.text?.toString() == label || node.contentDescription?.toString() == label
                if (node.isVisibleToUser && labelled && matches(node)) {
                    return node
                }
                repeat(node.childCount) { index -> node.getChild(index)?.let(pending::addLast) }
            }
            SystemClock.sleep(POLL_MS)
        } while (SystemClock.uptimeMillis() < deadline)
        error("Android did not expose the expected state for $label")
    }

    /** A single member waiting for an update in an admin's verified roster. */
    private fun blockedMember(): GroupMemberDeviceStatus {
        val member = AppGroupMemberRecordFfi(memberIdHex = "ada", account = "Ada", local = false)
        val owner = AccountDevicesReadOwner("owner", "group", 1, isAdmin = true)
        val revision = AccountDevicesReadRevision(owner, 1L, null, listOf(member), true, Unit)
        val readiness =
            AccountDevicesReadinessFfi(
                AccountDevicesActivationFfi.MEMBERS_NEED_UPDATE,
                null,
                listOf(AccountDevicesBlockerFfi("ada", AccountDevicesBlockFfi.NEEDS_UPDATE)),
            )
        return GroupMemberDeviceStatus.of(AccountDevicesAnswer(readiness, revision), isAdmin = true)
    }

    private companion object {
        const val WINDOW_TIMEOUT_MS = 10_000L
        const val POLL_MS = 50L
    }
}
