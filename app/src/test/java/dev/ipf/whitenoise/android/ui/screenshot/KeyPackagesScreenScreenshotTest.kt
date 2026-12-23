package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.onNodeWithTag
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.AccountKeyPackageFfi
import dev.ipf.marmotkit.AccountKeyPackageRelayEventFfi
import dev.ipf.marmotkit.DeviceSecurityStatusFfi
import dev.ipf.whitenoise.android.ui.settings.DeviceSecurityReadOutcome
import dev.ipf.whitenoise.android.ui.settings.KEY_PACKAGES_CONTENT_TAG
import dev.ipf.whitenoise.android.ui.settings.KeyPackagesContent
import dev.ipf.whitenoise.android.ui.settings.keyPackagesState
import org.junit.Rule
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "w360dp-h780dp-mdpi")
class KeyPackagesScreenScreenshotTest : ShotsComposeTest() {
    @get:Rule val clockRule = ShotsClockRule()

    /** Empty state with the prototype's publication layout and retained-material section. */
    @Test fun keyPackagesEmptyLight() {
        capture(emptyList(), "src/test/snapshots/key_packages_empty_light.png", look = ShotsLook.Light)
    }

    /** Monochrome outlines retain the full published provenance and a distinct local-only section. */
    @Test
    @Config(sdk = [36], qualifiers = "w360dp-h1600dp-mdpi")
    fun keyPackagesPublishedAndRetainedAmoled() {
        val published = keyPackage("34".repeat(32), "ab".repeat(32), true)
        val retained = keyPackage("56".repeat(32), "", false)
        capture(
            listOf(published, retained),
            "src/test/snapshots/key_packages_published_retained_amoled.png",
            look = ShotsLook.Amoled,
        )
    }

    /** A failed relay refresh keeps retained inventory visible with its recovery explainer. */
    @Test fun keyPackagesRefreshFailureKeepsInventoryVisible() =
        capture(
            packages =
                listOf(
                    keyPackage("34".repeat(32), "ab".repeat(32), true),
                    keyPackage("56".repeat(32), "", false),
                ),
            path = "src/test/snapshots/key_packages_refresh_failure_dark.png",
            refreshFailed = true,
            deviceStatus = DeviceSecurityReadOutcome(status = null, failed = true),
        )

    /** The first load answers with a check in progress, never with a claim about this device. */
    @Test fun keyPackagesCheckingLight() =
        capture(
            packages = emptyList(),
            path = "src/test/snapshots/key_packages_checking_light.png",
            look = ShotsLook.Light,
            loading = true,
            deviceStatus = null,
        )

    /** Relay history as one settings group: the current event first, then a superseded one, on its card. */
    @Test
    @Config(sdk = [36], qualifiers = "w360dp-h1600dp-mdpi")
    fun keyPackagesRelayHistoryLight() {
        capture(
            listOf(keyPackage("34".repeat(32), "ab".repeat(32), true)),
            "src/test/snapshots/key_packages_relay_history_light.png",
            look = ShotsLook.Light,
            relayEvents = relayEvents(),
        )
    }

    /** Publication labels and helpers wrap at a narrow RTL width with 200 percent text. */
    @Test
    @Config(sdk = [36], qualifiers = "w320dp-h1600dp-mdpi")
    fun keyPackagesEmptyRtlLargeFont() {
        capture(emptyList(), "src/test/snapshots/key_packages_empty_rtl_large_font.png", look = ShotsLook.DarkLargeRtl)
    }

    /** A running deletion names itself under the top bar and disables refreshing and publishing. */
    @Test fun keyPackagesDeletingLight() =
        capture(
            packages = listOf(keyPackage("34".repeat(32), "ab".repeat(32), true)),
            path = "src/test/snapshots/key_packages_deleting_light.png",
            look = ShotsLook.Light,
            deleting = true,
        )

    /** The deletion line wraps and mirrors on black with large right-to-left text. */
    @Test fun keyPackagesDeletingAmoledLargeRtl() =
        capture(
            packages = listOf(keyPackage("34".repeat(32), "ab".repeat(32), true)),
            path = "src/test/snapshots/key_packages_deleting_amoled_large_rtl.png",
            look = ShotsLook.AmoledLargeRtl,
            deleting = true,
        )

    /** Records the whole page for one inventory, one load, deletion or failure state and one device status. */
    private fun capture(
        packages: List<AccountKeyPackageFfi>,
        path: String,
        look: ShotsLook = ShotsLook.Dark,
        refreshFailed: Boolean = false,
        relayEvents: List<AccountKeyPackageRelayEventFfi> = emptyList(),
        deleting: Boolean = false,
        loading: Boolean = false,
        deviceStatus: DeviceSecurityReadOutcome? = DeviceSecurityReadOutcome(statusWithoutSlots, failed = false),
    ) {
        composeRule.setScaledSurface(look, modifier = Modifier.fillMaxSize()) {
            KeyPackagesContent(
                state =
                    keyPackagesState(
                        hasActiveAccount = true,
                        loaded = !loading,
                        loading = loading,
                        working = deleting,
                        packageCount = packages.count { it.relay },
                        refreshFailed = refreshFailed,
                        deleting = deleting,
                    ),
                packages = packages,
                onBack = {},
                onRefresh = {},
                onRepublish = {},
                onPublishNew = {},
                onDelete = {},
                relayEvents = relayEvents,
                deviceStatus = deviceStatus,
            )
        }
        composeRule.onNodeWithTag(KEY_PACKAGES_CONTENT_TAG).captureRoboImage(path)
    }

    /** A device whose status was read and holds no published key package. */
    private val statusWithoutSlots =
        DeviceSecurityStatusFfi(deviceGroup = null, accountPqKeyHashHex = null, keyPackageSlots = emptyList())

    private fun relayEvents() =
        listOf(
            relayEvent("ab".repeat(32), createdAt = 1_700_000_000uL, current = true),
            relayEvent("cd".repeat(32), createdAt = 1_699_000_000uL, current = false),
        )

    private fun relayEvent(
        eventIdHex: String,
        createdAt: ULong,
        current: Boolean,
    ) = AccountKeyPackageRelayEventFfi(
        accountIdHex = "12".repeat(32),
        keyPackageId = "stable-package-slot",
        keyPackageRefHex = eventIdHex.reversed(),
        eventIdHex = eventIdHex,
        createdAt = createdAt,
        keyPackageBytes = 128uL,
        sourceRelays = listOf("wss://relay.example") + if (current) listOf("wss://relay.two.example") else emptyList(),
        isCurrent = current,
    )

    private fun keyPackage(
        keyPackageRefHex: String,
        eventIdHex: String,
        relay: Boolean,
    ) = AccountKeyPackageFfi(
        accountRef = "account",
        accountIdHex = "12".repeat(32),
        keyPackageId = "stable-package-slot",
        keyPackageRefHex = keyPackageRefHex,
        eventIdHex = eventIdHex,
        publishedAt = 1_700_000_000uL,
        keyPackageBytes = 128uL,
        sourceRelays = if (relay) listOf("wss://relay.example") else emptyList(),
        local = true,
        relay = relay,
    )
}
