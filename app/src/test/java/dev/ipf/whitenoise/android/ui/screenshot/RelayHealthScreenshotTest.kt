package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.RelayHealthFaultFfi
import dev.ipf.marmotkit.RelayHealthStateFfi
import dev.ipf.marmotkit.RelayRepairActionFfi
import dev.ipf.marmotkit.RelayWarningKindFfi
import dev.ipf.marmotkit.RelayWarningSeverityFfi
import dev.ipf.whitenoise.android.ui.settings.AccountRelay
import dev.ipf.whitenoise.android.ui.settings.AccountRelayRole
import dev.ipf.whitenoise.android.ui.settings.RelayDetailsScreen
import dev.ipf.whitenoise.android.ui.settings.RelayHealthView
import dev.ipf.whitenoise.android.ui.settings.RelaysContent
import dev.ipf.whitenoise.android.ui.settings.RelaysUiState
import dev.ipf.whitenoise.android.ui.settings.health
import dev.ipf.whitenoise.android.ui.settings.healthRow
import dev.ipf.whitenoise.android.ui.settings.relayLists
import dev.ipf.whitenoise.android.ui.settings.warning
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Relays with MDK's relay health: inbox warnings with their repair, row statuses, the check, and a relay's status. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h1300dp-mdpi")
class RelayHealthScreenshotTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** A refused inbox relay beside a working one: its warning, Remove, and each row's status, in light. */
    @Test
    fun warningsLight() = captureList(darkTheme = false, name = "relay_health_warnings_light.png")

    /** The same warnings and statuses in dark. */
    @Test
    fun warningsDark() = captureList(darkTheme = true, name = "relay_health_warnings_dark.png")

    /** The warnings and statuses in AMOLED, right to left, at twice the font size. */
    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w360dp-h1800dp-mdpi")
    fun warningsAmoledRtlLargeFont() {
        val name = "relay_health_warnings_amoled_rtl_large_font.png"
        captureList(darkTheme = true, name = name, amoledRtl = true)
    }

    /** No inbox relay works: the critical warning offers Add, and the check row shows its progress. */
    @Test
    fun unreachableWhileChecking() =
        captureList(
            darkTheme = false,
            name = "relay_health_unreachable_checking_light.png",
            view =
                RelayHealthView(
                    health =
                        health(
                            rows =
                                listOf(
                                    healthRow(
                                        url = FAILING,
                                        state = RelayHealthStateFfi.FAILING,
                                        fault = RelayHealthFaultFfi.RESTRICTED,
                                        checking = true,
                                    ),
                                ),
                            warnings =
                                listOf(
                                    warning(
                                        kind = RelayWarningKindFfi.NO_ALLOWED_INBOX_RELAY,
                                        severity = RelayWarningSeverityFfi.CRITICAL,
                                        relays = listOf(FAILING),
                                        actions =
                                            listOf(
                                                RelayRepairActionFfi.REMOVE_INBOX_RELAY,
                                                RelayRepairActionFfi.ADD_INBOX_RELAY,
                                            ),
                                    ),
                                ),
                        ),
                    checking = true,
                ),
            inbox = listOf(FAILING),
        )

    /** A relay's page: connection, the inbox verdict, why, and when it was checked. */
    @Test
    fun relayStatus() {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false, amoled = false) {
                RelayDetailsScreen(
                    relay = AccountRelay(FAILING, setOf(AccountRelayRole.Inbox)),
                    lists = relayLists(nip65 = listOf(WORKING), inbox = listOf(WORKING, FAILING)),
                    busy = false,
                    onBack = {},
                    onSetRole = { _, _ -> },
                    onRemove = {},
                    health = FAILING_ROW,
                )
            }
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/relay_health_details_light.png")
    }

    /** Renders the list with [view] and records the window. */
    private fun captureList(
        darkTheme: Boolean,
        name: String,
        view: RelayHealthView = DEFAULT_VIEW,
        inbox: List<String> = listOf(WORKING, FAILING),
        amoledRtl: Boolean = false,
    ) {
        composeRule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density.density, if (amoledRtl) 2f else density.fontScale),
                LocalLayoutDirection provides if (amoledRtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                WhiteNoiseTheme(darkTheme = darkTheme, amoled = amoledRtl) {
                    RelaysContent(
                        state = RelaysUiState(lists = relayLists(nip65 = listOf(WORKING), inbox = inbox)),
                        onBack = {},
                        onOpenRelay = {},
                        onAdd = {},
                        onRefresh = {},
                        onPublishMissing = {},
                        onRestore = {},
                        health = view,
                    )
                }
            }
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name")
    }

    private companion object {
        const val WORKING = "wss://relay.example.com"
        const val FAILING = "wss://paid.example.com"
        const val CHECKED_AT = 1_764_500_000uL
        val FAILING_ROW =
            healthRow(
                url = FAILING,
                state = RelayHealthStateFfi.FAILING,
                fault = RelayHealthFaultFfi.PAYMENT_REQUIRED,
                checkedAtUnix = CHECKED_AT,
            )
        val DEFAULT_VIEW =
            RelayHealthView(
                health(
                    rows =
                        listOf(
                            FAILING_ROW,
                            healthRow(url = WORKING, state = RelayHealthStateFfi.HEALTHY, checkedAtUnix = CHECKED_AT),
                        ),
                    warnings =
                        listOf(
                            warning(
                                relays = listOf(FAILING),
                                actions = listOf(RelayRepairActionFfi.REMOVE_INBOX_RELAY),
                            ),
                            warning(
                                kind = RelayWarningKindFfi.SINGLE_INBOX_RELAY,
                                severity = RelayWarningSeverityFfi.NOTICE,
                                relays = listOf(WORKING),
                                actions = listOf(RelayRepairActionFfi.ADD_INBOX_RELAY),
                            ),
                        ),
                ),
            )
    }
}
