package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Density
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.AccountKeyPackageFfi
import dev.ipf.marmotkit.AccountKeyPackageRelayEventFfi
import dev.ipf.whitenoise.android.ui.settings.KEY_PACKAGES_CONTENT_TAG
import dev.ipf.whitenoise.android.ui.settings.KeyPackagesContent
import dev.ipf.whitenoise.android.ui.settings.keyPackagesState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.TimeZone

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h780dp-mdpi")
class KeyPackagesScreenScreenshotTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** Empty state with the prototype's publication layout and retained-material section. */
    @Test
    fun keyPackagesEmptyLight() {
        capture(emptyList(), "src/test/snapshots/key_packages_empty_light.png", dark = false)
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
            amoled = true,
        )
    }

    /** A failed relay refresh keeps retained inventory visible with its recovery explainer. */
    @Test
    fun keyPackagesRefreshFailureKeepsInventoryVisible() {
        capture(
            packages =
                listOf(
                    keyPackage("34".repeat(32), "ab".repeat(32), true),
                    keyPackage("56".repeat(32), "", false),
                ),
            path = "src/test/snapshots/key_packages_refresh_failure_dark.png",
            refreshFailed = true,
        )
    }

    /** Relay history as one settings group: the current event first, then a superseded one, on its card. */
    @Test
    @Config(sdk = [36], qualifiers = "w360dp-h1600dp-mdpi")
    fun keyPackagesRelayHistoryLight() {
        capture(
            listOf(keyPackage("34".repeat(32), "ab".repeat(32), true)),
            "src/test/snapshots/key_packages_relay_history_light.png",
            dark = false,
            relayEvents = relayEvents(),
        )
    }

    /** Renders the fixture and records its screenshot baseline. */
    @Suppress("LongParameterList")
    private fun capture(
        packages: List<AccountKeyPackageFfi>,
        path: String,
        dark: Boolean = true,
        amoled: Boolean = false,
        refreshFailed: Boolean = false,
        relayEvents: List<AccountKeyPackageRelayEventFfi> = emptyList(),
    ) {
        val originalTimeZone = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            composeRule.setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f, 1f)) {
                    WhiteNoiseTheme(darkTheme = dark, amoled = amoled) {
                        Surface(modifier = Modifier.fillMaxSize()) {
                            KeyPackagesContent(
                                state =
                                    keyPackagesState(
                                        hasActiveAccount = true,
                                        loaded = true,
                                        loading = false,
                                        working = false,
                                        packageCount = packages.count { it.relay },
                                        refreshFailed = refreshFailed,
                                    ),
                                packages = packages,
                                onBack = {},
                                onRefresh = {},
                                onRepublish = {},
                                onPublishNew = {},
                                onDelete = {},
                                relayEvents = relayEvents,
                            )
                        }
                    }
                }
            }

            composeRule
                .onNodeWithTag(KEY_PACKAGES_CONTENT_TAG)
                .captureRoboImage(path)
        } finally {
            TimeZone.setDefault(originalTimeZone)
        }
    }

    /** One current event on two relays and an older superseded one, as MDK reports a rotated slot. */
    private fun relayEvents() =
        listOf(
            relayEvent("ab".repeat(32), createdAt = 1_700_000_000uL, current = true),
            relayEvent("cd".repeat(32), createdAt = 1_699_000_000uL, current = false),
        )

    /** A relay event for the fixture account with the given id, time and current flag. */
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
