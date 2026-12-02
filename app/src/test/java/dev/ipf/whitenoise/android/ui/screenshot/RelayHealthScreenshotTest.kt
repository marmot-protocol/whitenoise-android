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
import dev.ipf.marmotkit.RelayHealthRowFfi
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
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.TimeZone

/**
 * Relays with MDK's relay health: inbox warnings with their repairs and the check, row statuses, and a relay's
 * connection and invitation delivery.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h1300dp-mdpi")
class RelayHealthScreenshotTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val originalTimeZone = TimeZone.getDefault()

    /** Check times render in UTC, so baselines match wherever they are recorded. */
    @Before
    fun pinTimeZone() = TimeZone.setDefault(TimeZone.getTimeZone("UTC"))

    @After
    fun restoreTimeZone() = TimeZone.setDefault(originalTimeZone)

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

    /** No warnings: Check inbox relays still leads, beside the place warnings appear, with its last answer. */
    @Test
    fun noWarnings() =
        captureList(
            darkTheme = false,
            name = "relay_health_no_warnings_light.png",
            view =
                RelayHealthView(
                    health(
                        rows =
                            listOf(
                                WORKING_ROW,
                                BACKUP_ROW,
                            ),
                    ),
                ),
            inbox = listOf(WORKING, BACKUP),
        )

    /** One healthy inbox relay: Add backup inbox relay is the primary action. */
    @Test
    fun oneHealthyRelay() =
        captureList(
            darkTheme = false,
            name = "relay_health_one_healthy_light.png",
            view =
                RelayHealthView(
                    health(
                        rows = listOf(WORKING_ROW),
                        warnings =
                            listOf(
                                warning(
                                    kind = RelayWarningKindFfi.SINGLE_INBOX_RELAY,
                                    severity = RelayWarningSeverityFfi.NOTICE,
                                    relays = listOf(WORKING),
                                    actions = listOf(RelayRepairActionFfi.ADD_INBOX_RELAY),
                                ),
                            ),
                    ),
                ),
            inbox = listOf(WORKING),
        )

    /** A relay that refuses invitations beside two working ones: the removal names the relay it takes out. */
    @Test
    fun refusingRelay() =
        captureList(
            darkTheme = false,
            name = "relay_health_refusing_light.png",
            view =
                RelayHealthView(
                    health(
                        rows =
                            listOf(
                                FAILING_ROW,
                                WORKING_ROW,
                                BACKUP_ROW,
                            ),
                        warnings =
                            listOf(
                                warning(
                                    relays = listOf(FAILING),
                                    actions = listOf(RelayRepairActionFfi.REMOVE_INBOX_RELAY),
                                ),
                            ),
                    ),
                ),
            inbox = listOf(WORKING, BACKUP, FAILING),
        )

    /** A recheck in progress: warnings from the last check and its time are marked as the previous result. */
    @Test
    fun recheckInProgress() =
        captureList(
            darkTheme = false,
            name = "relay_health_rechecking_light.png",
            view =
                DEFAULT_VIEW.copy(
                    health =
                        DEFAULT_VIEW.health.copy(rows = DEFAULT_VIEW.health.rows.map { it.copy(checking = true) }),
                    checking = true,
                ),
        )

    /** A relay's page: connected, yet refusing invitations, with why and when it was checked. */
    @Test
    fun relayStatus() = captureDetails(FAILING_ROW, "relay_health_details_light.png")

    /** A relay's page when no check has decided its invitation delivery. */
    @Test
    fun relayStatusUnchecked() {
        captureDetails(healthRow(url = FAILING), "relay_health_details_unchecked_light.png")
    }

    /** A relay's page right to left at twice the font size: both status rows wrap and actions stay in place. */
    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w360dp-h1300dp-mdpi")
    fun relayStatusRtlLargeFont() {
        captureDetails(FAILING_ROW, "relay_health_details_rtl_large_font.png", rtlLargeFont = true)
    }

    /** Renders [FAILING]'s page with [row] and records the window. */
    private fun captureDetails(
        row: RelayHealthRowFfi,
        name: String,
        rtlLargeFont: Boolean = false,
    ) {
        composeRule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density.density, if (rtlLargeFont) 2f else density.fontScale),
                LocalLayoutDirection provides if (rtlLargeFont) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                WhiteNoiseTheme(darkTheme = false, amoled = false) {
                    RelayDetailsScreen(
                        relay = AccountRelay(FAILING, setOf(AccountRelayRole.Inbox)),
                        lists = relayLists(nip65 = listOf(WORKING), inbox = listOf(WORKING, FAILING)),
                        busy = false,
                        onBack = {},
                        onSetRole = { _, _ -> },
                        onRemove = {},
                        health = row,
                    )
                }
            }
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name")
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
        const val BACKUP = "wss://backup.example.com"
        const val CHECKED_AT = 1_764_500_000uL
        val FAILING_ROW =
            healthRow(
                url = FAILING,
                state = RelayHealthStateFfi.FAILING,
                fault = RelayHealthFaultFfi.PAYMENT_REQUIRED,
                checkedAtUnix = CHECKED_AT,
            )
        val WORKING_ROW = healthRow(url = WORKING, state = RelayHealthStateFfi.HEALTHY, checkedAtUnix = CHECKED_AT)
        val BACKUP_ROW = healthRow(url = BACKUP, state = RelayHealthStateFfi.HEALTHY, checkedAtUnix = CHECKED_AT)
        val DEFAULT_VIEW =
            RelayHealthView(
                health(
                    rows =
                        listOf(
                            FAILING_ROW,
                            WORKING_ROW,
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
