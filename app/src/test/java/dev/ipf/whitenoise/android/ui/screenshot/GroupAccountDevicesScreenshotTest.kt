package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.AccountDevicesActivationFfi
import dev.ipf.marmotkit.AccountDevicesBlockFfi
import dev.ipf.marmotkit.AccountDevicesBlockerFfi
import dev.ipf.marmotkit.AccountDevicesReadinessFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.chats.newchat.PersonRow
import dev.ipf.whitenoise.android.ui.group.AccountDeviceBlockerLine
import dev.ipf.whitenoise.android.ui.group.AccountDevicesWaitingNames
import dev.ipf.whitenoise.android.ui.group.ChatInfoMemberCard
import dev.ipf.whitenoise.android.ui.group.ChatInfoRowChevron
import dev.ipf.whitenoise.android.ui.group.GroupAccountDevicesConfirmDialog
import dev.ipf.whitenoise.android.ui.group.groupAccountDevicesRows
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A group's linked-devices row in each answer MDK gives, and the confirmation before turning it on. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h200dp-mdpi")
class GroupAccountDevicesScreenshotTest {
    @get:Rule val compose = createComposeRule()

    /** An eligible group offers the action. */
    @Test
    fun eligibleLight() {
        rows("group_account_devices_eligible_light", AccountDevicesActivationFfi.ELIGIBLE)
    }

    /** A group that already has it says so. */
    @Test
    fun enabledDark() {
        rows("group_account_devices_enabled_dark", AccountDevicesActivationFfi.ALREADY_ENABLED, dark = true)
    }

    /** An ineligible group's reason wraps in RTL at double font scale on true-black surfaces. */
    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w360dp-h500dp-mdpi")
    fun membersNeedUpdateAmoledRtlLargeFont() {
        val name = "group_account_devices_members_need_update_amoled_rtl_large_font"
        rows(name, AccountDevicesActivationFfi.MEMBERS_NEED_UPDATE, dark = true, amoled = true, rtl = true)
    }

    /** The account's own blocker wraps with the group status in AMOLED and large RTL text. */
    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w360dp-h700dp-mdpi")
    fun ownBlockerAmoledRtlLargeFont() {
        show(dark = true, amoled = true, rtl = true) {
            SettingsGroup {
                val readiness =
                    AccountDevicesReadinessFfi(
                        AccountDevicesActivationFfi.MEMBERS_NEED_UPDATE,
                        AccountDevicesBlockFfi.NEEDS_UPDATE,
                        emptyList(),
                    )
                groupAccountDevicesRows(readiness, enabled = true, onEnableRequested = {})
            }
        }
        compose.onRoot().captureRoboImage("src/test/snapshots/group_account_devices_own_blocker_amoled_rtl.png")
    }

    /** An admin's status names whom it waits on after MDK's reason, wrapping in large RTL text on light surfaces. */
    @Test
    @Config(qualifiers = "en-rUS-ldrtl-w320dp-h600dp-mdpi")
    fun waitingForLightRtlLargeFont() {
        val names = mapOf("b1" to "Bob Smith", "c2" to "Carol Jones", "d3" to "Dave", "e4" to "Erin")
        val waiting = AccountDevicesWaitingNames(true, "aa", { names.getValue(it) }, {})
        show(dark = false, amoled = false, rtl = true) {
            SettingsGroup {
                val readiness =
                    AccountDevicesReadinessFfi(
                        AccountDevicesActivationFfi.MEMBERS_NEED_UPDATE,
                        null,
                        names.keys.map { AccountDevicesBlockerFfi(it, AccountDevicesBlockFfi.NEEDS_UPDATE) },
                    )
                groupAccountDevicesRows(readiness, waiting, enabled = true) {}
            }
        }
        compose.onRoot().captureRoboImage("src/test/snapshots/group_account_devices_waiting_for_light_rtl.png")
    }

    /** A member's name, role and readiness reason stay readable at large text in the roster's row. */
    @Test
    @Config(qualifiers = "en-rUS-ldrtl-w320dp-h500dp-mdpi")
    fun memberBlockerDarkRtlLargeFont() {
        show(dark = true, amoled = false, rtl = true) {
            ChatInfoMemberCard(index = 0, count = 1) {
                PersonRow(
                    segmented = false,
                    title = "Bob",
                    subtitle = stringResource(R.string.member),
                    avatarSeed = "b".repeat(64),
                    avatarUrl = null,
                    trailing = { ChatInfoRowChevron() },
                    secondaryContent = { AccountDeviceBlockerLine(AccountDevicesBlockFfi.DEVICE_LIMIT_EXCEEDED) },
                )
            }
        }
        compose.onNodeWithText("This account has too many linked devices in this chat.").assertExists()
        compose.onRoot().captureRoboImage("src/test/snapshots/group_account_devices_member_blocker_dark_rtl.png")
    }

    /** The confirmation that says the change cannot be undone. */
    @Test
    @Config(qualifiers = "en-rUS-w360dp-h700dp-mdpi")
    fun confirmLight() {
        show(dark = false, amoled = false, rtl = false) { GroupAccountDevicesConfirmDialog({}, {}) }
        compose.onNode(isDialog()).captureRoboImage("src/test/snapshots/group_account_devices_confirm_light.png")
    }

    /** Records the row for [activation] as [name]. */
    private fun rows(
        name: String,
        activation: AccountDevicesActivationFfi,
        dark: Boolean = false,
        amoled: Boolean = false,
        rtl: Boolean = false,
    ) {
        val readiness = AccountDevicesReadinessFfi(activation, null, emptyList())
        show(dark, amoled, rtl) { SettingsGroup { groupAccountDevicesRows(readiness, enabled = true) {} } }
        compose.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }

    /** Renders [content] in the requested theme, direction and font scale. */
    private fun show(
        dark: Boolean,
        amoled: Boolean,
        rtl: Boolean,
        content: @Composable () -> Unit,
    ) {
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density.density, if (rtl) 2f else density.fontScale),
                LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                WhiteNoiseTheme(darkTheme = dark, amoled = amoled, content = content)
            }
        }
    }
}
