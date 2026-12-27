package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithTag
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
import dev.ipf.whitenoise.android.state.RelayListChange
import dev.ipf.whitenoise.android.state.RelayListKind
import dev.ipf.whitenoise.android.ui.settings.AccountRelay
import dev.ipf.whitenoise.android.ui.settings.AccountRelayRole
import dev.ipf.whitenoise.android.ui.settings.RELAY_COUNT_GUIDANCE_TAG
import dev.ipf.whitenoise.android.ui.settings.RELAY_REPAIR_HELD_BACK_TAG
import dev.ipf.whitenoise.android.ui.settings.RELAY_REPAIR_MANUAL_TAG
import dev.ipf.whitenoise.android.ui.settings.RELAY_REPAIR_TAG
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
 * Relays with MDK's relay health: inbox warnings with Fix setup and the check, row statuses, and a relay's
 * connection and invitation delivery.
 */
@Config(qualifiers = "en-w360dp-h1300dp-mdpi")
class RelayHealthScreenshotTest : ShotsComposeTest() {
    @get:Rule val clock = ShotsClockRule()

    /** A refused inbox relay beside a working one: its compact warnings keep the first relay inside a 780dp screen. */
    @Test fun warningsLight() {
        captureList(name = "relay_health_warnings_light.png")
        val firstRelay = composeRule.onNodeWithTag("relays.row.$WORKING").getBoundsInRoot()
        org.junit.Assert.assertTrue(
            "Expected first relay inside 780dp phone viewport, was ${firstRelay.top}..${firstRelay.bottom}",
            firstRelay.bottom <= 780.dp,
        )
    }

    /** Four displayed relays, one in both lists, with the total above and guidance below the list. */
    @Test fun relayCountGuidanceLight() = captureCount("relay_count_guidance_light.png", ShotsLook.Light)

    /** The same count and guidance right to left at twice the font size, wrapping without clipping. */
    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w360dp-h2000dp-mdpi")
    fun relayCountGuidanceRtlLargeFont() = captureCount("relay_count_guidance_rtl_large_font.png", ShotsLook.LargeRtl)

    /**
     * MarmotKit 0.25.0's warnings: an offline inbox relay, both size-limit tiers at once, and warnings about the
     * account's relays as a whole. One Fix setup, below the inbox warnings, stands for all of them.
     */
    @Test fun newWarningKindsLight() {
        captureList(name = "relay_health_new_warning_kinds_light.png", view = NEW_KINDS_VIEW)
        composeRule.onNodeWithTag("relay-warning.RELAY_EVENT_LIMIT_TOO_SMALL.WARNING").assertExists()
        composeRule.onNodeWithTag("relay-warning.RELAY_EVENT_LIMIT_TOO_SMALL.NOTICE").assertExists()
        composeRule.onAllNodesWithTag(RELAY_REPAIR_TAG).assertCountEquals(1)
        val firstRelay = composeRule.onNodeWithTag("relays.row.$WORKING").getBoundsInRoot()
        org.junit.Assert.assertTrue(
            "Expected first relay inside 780dp with 5 warnings, was ${firstRelay.top}..${firstRelay.bottom}",
            firstRelay.bottom <= 780.dp,
        )
    }

    /** MDK leaves the repair to the person: a text says so where Fix setup would be. */
    @Test fun manualReviewLight() {
        captureList(
            name = "relay_health_manual_review_light.png",
            view = DEFAULT_VIEW.copy(repair = RelayRepairModeFfi.MANUAL_REVIEW),
        )
        composeRule.onNodeWithTag(RELAY_REPAIR_MANUAL_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(RELAY_REPAIR_TAG).assertDoesNotExist()
    }

    /** The only repair would drop working posting relays: a text says so where Fix setup would be. */
    @Test fun heldBackRepairLight() {
        val small = warning(RelayWarningKindFfi.RELAY_EVENT_LIMIT_TOO_SMALL, relays = listOf(WORKING))
        val health = health(rows = listOf(healthRow(url = WORKING)), warnings = listOf(small))
        captureList(
            name = "relay_health_held_back_light.png",
            view = RelayHealthView(health = health, repairHeldBack = true),
        )
        composeRule.onNodeWithTag(RELAY_REPAIR_HELD_BACK_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(RELAY_REPAIR_TAG).assertDoesNotExist()
    }

    /** No inbox relay works: the critical warning leads to Fix setup, and the check row shows its progress. */
    @Test fun unreachableWhileChecking() =
        captureList(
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
                    repair = RelayRepairModeFfi.APPLICABLE,
                ),
            inbox = listOf(FAILING),
        )

    /** No warnings: Check inbox relays still leads, beside the place warnings appear, with its last answer. */
    @Test fun noWarnings() =
        captureList(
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

    /** The same Relay Settings as [noWarnings], with the observed changes and the existing Inbox check. */
    @Test fun reviewChangedInbox() {
        captureList(
            name = "relay_health_review_changed_inbox_light.png",
            view = RelayHealthView(health(rows = listOf(WORKING_ROW, BACKUP_ROW))),
            inbox = listOf(WORKING, BACKUP),
            review = listOf(RelayListChange(RelayListKind.Inbox, setOf(BACKUP), setOf(FAILING))),
        )
        composeRule.onNodeWithTag("relay.review.Inbox").assertIsDisplayed()
        composeRule.onNodeWithTag("relays.restore").assertDoesNotExist()
    }

    /** One healthy inbox relay: a notice, with Fix setup to add another. */
    @Test fun oneHealthyRelay() =
        captureList(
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
                    repair = RelayRepairModeFfi.APPLICABLE,
                ),
            inbox = listOf(WORKING),
        )

    /** A relay that refuses invitations beside two working ones: the warning names it above Fix setup. */
    @Test fun refusingRelay() =
        captureList(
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
                    repair = RelayRepairModeFfi.APPLICABLE,
                ),
            inbox = listOf(WORKING, BACKUP, FAILING),
        )

    /** A recheck in progress: warnings from the last check and its time are marked as the previous result. */
    @Test fun recheckInProgress() =
        captureList(
            name = "relay_health_rechecking_light.png",
            view =
                DEFAULT_VIEW.copy(
                    health =
                        DEFAULT_VIEW.health.copy(rows = DEFAULT_VIEW.health.rows.map { it.copy(checking = true) }),
                    checking = true,
                ),
        )

    /** A healthy relay only in Where I post shows just its connection, never an inbox verdict, in light. */
    @Test fun postingOnlyRelayLight() = capturePostingOnly("relay_health_posting_only_light.png", ShotsLook.Light)

    /** The same posting-only row in dark. */
    @Test fun postingOnlyRelayDark() = capturePostingOnly("relay_health_posting_only_dark.png", ShotsLook.Dark)

    /** The same posting-only row right to left at twice the font size. */
    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w360dp-h2000dp-mdpi")
    fun postingOnlyLargeRtl() = capturePostingOnly("relay_health_posting_only_rtl_large_font.png", ShotsLook.LargeRtl)

    /** A relay's page: connected, yet refusing invitations, with why and when it was checked. */
    @Test fun relayStatus() = captureDetails(FAILING_ROW, "relay_health_details_light.png")

    /** A relay's page when no check has decided its invitation delivery. */
    @Test fun relayStatusUnchecked() {
        captureDetails(healthRow(url = FAILING), "relay_health_details_unchecked_light.png")
    }

    /** A relay's page right to left at twice the font size: both status rows wrap and actions stay in place. */
    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w360dp-h1300dp-mdpi")
    fun relayStatusRtlLargeFont() {
        captureDetails(FAILING_ROW, "relay_health_details_rtl_large_font.png", ShotsLook.LargeRtl)
    }

    /** A switch still publishing shows the state it was set to, says so, and leaves the other switch usable. */
    @Test fun profileRolePublishing() {
        val lists = relayLists(nip65 = listOf(WORKING, FAILING), inbox = listOf(WORKING, FAILING))
        composeRule.setScaledContent(ShotsLook.Light) {
            RelayDetailsScreen(
                relay = AccountRelay(FAILING, AccountRelayRole.entries.toSet()),
                lists = lists,
                busy = false,
                onBack = {},
                onSetRole = { _, _ -> },
                onRemove = {},
                health = FAILING_ROW,
                pendingRoles = setOf(AccountRelayRole.Profile),
            )
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/relay_health_details_profile_publishing_light.png")
    }

    private fun captureDetails(
        row: RelayHealthRowFfi,
        name: String,
        look: ShotsLook = ShotsLook.Light,
    ) {
        composeRule.setScaledContent(look) {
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
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name")
    }

    private fun captureList(
        name: String,
        view: RelayHealthView = DEFAULT_VIEW,
        inbox: List<String> = listOf(WORKING, FAILING),
        review: List<RelayListChange>? = null,
    ) {
        composeRule.setScaledContent {
            RelaysContent(
                state = RelaysUiState(lists = relayLists(nip65 = listOf(WORKING), inbox = inbox)),
                onBack = {},
                onOpenRelay = {},
                onAdd = {},
                onRefresh = {},
                onRestore = {},
                health = view,
                review = review,
            )
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name")
    }

    /** Relays with a healthy inbox relay beside a relay MDK reports healthy that is only in Where I post. */
    private fun capturePostingOnly(
        name: String,
        look: ShotsLook,
    ) {
        val postingOnly =
            healthRow(
                url = POSTING,
                state = RelayHealthStateFfi.HEALTHY,
                checkedAtUnix = CHECKED_AT,
                roles = listOf(RelayRoleFfi.WRITE),
            )
        composeRule.setScaledContent(look) {
            RelaysContent(
                state = RelaysUiState(lists = relayLists(nip65 = listOf(WORKING, POSTING), inbox = listOf(WORKING))),
                onBack = {},
                onOpenRelay = {},
                onAdd = {},
                onRefresh = {},
                onRestore = {},
                health = RelayHealthView(health(rows = listOf(WORKING_ROW, postingOnly))),
            )
        }
        composeRule.onNodeWithTag("relays.row.$POSTING").assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name")
    }

    private fun captureCount(
        name: String,
        look: ShotsLook,
    ) {
        val urls = List(4) { index -> "wss://relay-${index + 1}.example.com" }
        composeRule.setScaledContent(look) {
            RelaysContent(
                state = RelaysUiState(lists = relayLists(nip65 = urls, inbox = urls.take(1))),
                onBack = {},
                onOpenRelay = {},
                onAdd = {},
                onRefresh = {},
                onRestore = {},
            )
        }
        composeRule.onNodeWithTag(RELAY_COUNT_GUIDANCE_TAG).assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name")
    }

    private companion object {
        const val WORKING = "wss://relay.example.com"
        const val FAILING = "wss://paid.example.com"
        const val BACKUP = "wss://backup.example.com"
        const val POSTING = "wss://posting.example.com"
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
        val NEW_KINDS_VIEW =
            RelayHealthView(
                health(
                    rows =
                        listOf(
                            FAILING_ROW,
                            WORKING_ROW,
                            healthRow(
                                url = POSTING,
                                state = RelayHealthStateFfi.HEALTHY,
                                roles = listOf(RelayRoleFfi.WRITE),
                            ),
                        ),
                    warnings =
                        listOf(
                            warning(
                                kind = RelayWarningKindFfi.INBOX_RELAY_UNREACHABLE,
                                relays = listOf(FAILING),
                                actions = listOf(RelayRepairActionFfi.REMOVE_INBOX_RELAY),
                            ),
                            warning(
                                kind = RelayWarningKindFfi.RELAY_EVENT_LIMIT_TOO_SMALL,
                                relays = listOf(WORKING, POSTING),
                                actions =
                                    listOf(
                                        RelayRepairActionFfi.REMOVE_INBOX_RELAY,
                                        RelayRepairActionFfi.REMOVE_NIP65_RELAY,
                                    ),
                            ),
                            warning(
                                kind = RelayWarningKindFfi.NIP65_RELAYS_NOT_ALLOWED,
                                relays = listOf(POSTING),
                                actions = listOf(RelayRepairActionFfi.REMOVE_NIP65_RELAY),
                            ),
                            warning(
                                kind = RelayWarningKindFfi.RELAY_EVENT_LIMIT_TOO_SMALL,
                                severity = RelayWarningSeverityFfi.NOTICE,
                                relays = listOf(FAILING),
                                actions = listOf(RelayRepairActionFfi.REMOVE_INBOX_RELAY),
                            ),
                            warning(
                                kind = RelayWarningKindFfi.TOO_MANY_RELAYS,
                                severity = RelayWarningSeverityFfi.NOTICE,
                                actions = listOf(RelayRepairActionFfi.TRIM_RELAYS),
                            ),
                        ),
                ),
                repair = RelayRepairModeFfi.APPLICABLE,
            )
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
                repair = RelayRepairModeFfi.APPLICABLE,
            )
    }
}
