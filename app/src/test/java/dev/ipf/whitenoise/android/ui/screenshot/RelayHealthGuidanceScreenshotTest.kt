package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.RelayHealthFaultFfi
import dev.ipf.marmotkit.RelayHealthRowFfi
import dev.ipf.marmotkit.RelayHealthStateFfi
import dev.ipf.marmotkit.RelayRepairActionFfi
import dev.ipf.marmotkit.RelayRepairModeFfi
import dev.ipf.marmotkit.RelayRoleFfi
import dev.ipf.marmotkit.RelayWarningKindFfi
import dev.ipf.marmotkit.RelayWarningSeverityFfi
import dev.ipf.whitenoise.android.ui.settings.AccountRelay
import dev.ipf.whitenoise.android.ui.settings.AccountRelayRole
import dev.ipf.whitenoise.android.ui.settings.RELAY_CHECKS_TAG
import dev.ipf.whitenoise.android.ui.settings.RELAY_HEALTH_RESTORE_TAG
import dev.ipf.whitenoise.android.ui.settings.RelayDetailsScreen
import dev.ipf.whitenoise.android.ui.settings.RelayHealthView
import dev.ipf.whitenoise.android.ui.settings.RelaysContent
import dev.ipf.whitenoise.android.ui.settings.RelaysUiState
import dev.ipf.whitenoise.android.ui.settings.health
import dev.ipf.whitenoise.android.ui.settings.healthRow
import dev.ipf.whitenoise.android.ui.settings.relayLists
import dev.ipf.whitenoise.android.ui.settings.warning
import org.junit.Rule
import org.junit.Test
import org.robolectric.annotation.Config

/**
 * Relays with MDK's relay count warning under Account relays, apart from invitation delivery, a dismissed warning's
 * restore row, the flag on a relay that keeps failing its checks, and a relay page's recent check results.
 */
@Config(qualifiers = "en-w360dp-h2400dp-mdpi")
class RelayHealthGuidanceScreenshotTest : ShotsComposeTest() {
    @get:Rule val clock = ShotsClockRule()

    /** Seventeen relays: compact warnings keep the first relay visible inside a 780dp phone viewport, in light. */
    @Test fun countWarningLight() {
        captureList("relay_health_count_warning_light.png", ShotsLook.Light)
        val firstRelay = composeRule.onNodeWithTag("relays.row.$WORKING").getBoundsInRoot()
        org.junit.Assert.assertTrue(
            "Expected first relay inside 780dp with count warning, was ${firstRelay.top}..${firstRelay.bottom}",
            firstRelay.bottom <= 780.dp,
        )
    }

    /** The same list in dark. */
    @Test fun countWarningDark() = captureList("relay_health_count_warning_dark.png", ShotsLook.Dark)

    /** The same list right to left at twice the font size, every callout and row wrapping without clipping. */
    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w360dp-h5000dp-mdpi")
    fun countWarningRtlLargeFont() = captureList("relay_health_count_warning_rtl_large_font.png", ShotsLook.LargeRtl)

    /** A Where I post relay's page: reachability wording, when it was last reachable and its failed checks. */
    @Test fun postingRelayChecksLight() = captureDetails(POSTING_ROW, "relay_checks_posting_light.png")

    /** The same page in dark. */
    @Test
    fun postingRelayChecksDark() = captureDetails(POSTING_ROW, "relay_checks_posting_dark.png", ShotsLook.Dark)

    /** The same page right to left at twice the font size. */
    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w360dp-h2400dp-mdpi")
    fun postingRelayChecksRtlLargeFont() {
        captureDetails(POSTING_ROW, "relay_checks_posting_rtl_large_font.png", ShotsLook.LargeRtl)
    }

    /** An inbox relay's page adds when it was last verified and its run of failed checks to its delivery. */
    @Test fun inboxRelayChecksLight() = captureDetails(INBOX_ROW, "relay_checks_inbox_light.png")

    /** Renders Relays with [VIEW] for the seventeen [RELAYS] and captures it as [name]. */
    private fun captureList(
        name: String,
        look: ShotsLook,
    ) {
        composeRule.setScaledContent(look) {
            RelaysContent(
                state = RelaysUiState(lists = relayLists(nip65 = RELAYS, inbox = RELAYS.take(2))),
                onBack = {},
                onOpenRelay = {},
                onAdd = {},
                onRefresh = {},
                onRestore = {},
                health = VIEW,
            )
        }
        composeRule.onNodeWithTag("relay-warning.TOO_MANY_RELAYS").assertExists()
        composeRule.onNodeWithTag(RELAY_HEALTH_RESTORE_TAG).assertExists()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name")
    }

    /** Renders the page of the relay [row] describes and captures it as [name]. */
    private fun captureDetails(
        row: RelayHealthRowFfi,
        name: String,
        look: ShotsLook = ShotsLook.Light,
    ) {
        val inbox = RelayRoleFfi.INBOX in row.roles
        composeRule.setScaledContent(look) {
            RelayDetailsScreen(
                relay = AccountRelay(row.url, setOf(if (inbox) AccountRelayRole.Inbox else AccountRelayRole.Profile)),
                lists = relayLists(nip65 = listOf(WORKING, POSTING), inbox = listOf(WORKING, OFFLINE)),
                busy = false,
                onBack = {},
                onSetRole = { _, _ -> },
                onRemove = {},
                health = row,
            )
        }
        composeRule.onNodeWithTag(RELAY_CHECKS_TAG).assertExists()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name")
    }

    private companion object {
        const val WORKING = "wss://relay-1.example.com"
        const val OFFLINE = "wss://relay-2.example.com"
        const val POSTING = "wss://relay-3.example.com"
        const val CHECKED_AT = 1_764_500_000uL
        const val HOUR = 3_600uL
        val RELAYS = List(17) { index -> "wss://relay-${index + 1}.example.com" }
        val POSTING_ROW =
            healthRow(
                url = POSTING,
                state = RelayHealthStateFfi.SUSPECTED,
                fault = RelayHealthFaultFfi.UNREACHABLE,
                checkedAtUnix = CHECKED_AT,
                roles = listOf(RelayRoleFfi.WRITE, RelayRoleFfi.READ),
            ).copy(
                lastHealthyUnix = CHECKED_AT - 30uL * HOUR,
                unhealthySinceUnix = CHECKED_AT - 26uL * HOUR,
                consecutiveFailures = 4u,
            )
        val INBOX_ROW =
            healthRow(
                url = OFFLINE,
                state = RelayHealthStateFfi.SUSPECTED,
                fault = RelayHealthFaultFfi.TIMED_OUT,
                checkedAtUnix = CHECKED_AT,
            ).copy(
                lastHealthyUnix = CHECKED_AT - 20uL * HOUR,
                unhealthySinceUnix = CHECKED_AT - 14uL * HOUR,
                consecutiveFailures = 3u,
            )
        val WORKING_ROW = healthRow(url = WORKING, state = RelayHealthStateFfi.HEALTHY, checkedAtUnix = CHECKED_AT)
        val TOO_MANY = warning(RelayWarningKindFfi.TOO_MANY_RELAYS).copy(observedValue = 17uL, recommendedValue = 8uL)
        val VIEW =
            RelayHealthView(
                health(
                    rows =
                        RELAYS.map { url ->
                            when (url) {
                                OFFLINE -> INBOX_ROW
                                POSTING -> POSTING_ROW
                                WORKING -> WORKING_ROW
                                else -> healthRow(url = url, roles = listOf(RelayRoleFfi.WRITE, RelayRoleFfi.READ))
                            }
                        },
                    warnings =
                        listOf(
                            warning(
                                RelayWarningKindFfi.INBOX_RELAY_UNREACHABLE,
                                relays = listOf(OFFLINE),
                                actions = listOf(RelayRepairActionFfi.REMOVE_INBOX_RELAY),
                            ),
                            TOO_MANY,
                            warning(RelayWarningKindFfi.NIP65_RELAY_UNREACHABLE, relays = listOf(POSTING)),
                            warning(
                                RelayWarningKindFfi.TOO_MANY_INBOX_RELAYS,
                                RelayWarningSeverityFfi.NOTICE,
                            ).copy(dismissed = true, dismissedUntilUnix = CHECKED_AT + 24uL * HOUR),
                        ),
                ),
                repair = RelayRepairModeFfi.APPLICABLE,
            )
    }
}
