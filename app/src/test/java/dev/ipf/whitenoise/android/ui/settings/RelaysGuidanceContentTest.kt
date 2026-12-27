package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountRelayWarningFfi
import dev.ipf.marmotkit.RelayHealthStateFfi
import dev.ipf.marmotkit.RelayRoleFfi
import dev.ipf.marmotkit.RelayWarningKindFfi
import dev.ipf.marmotkit.RelayWarningSeverityFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Relays with MDK's guidance: the count warning under Account relays rather than invitation delivery, Dismiss and
 * Show dismissed warnings, the flag on a relay that keeps failing its checks, and a relay page's check results.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h3000dp-mdpi")
class RelaysGuidanceContentTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val dismissed = mutableListOf<AccountRelayWarningFfi>()
    private var restores = 0

    /** The count warning names MDK's count and sits under Account relays, below invitation delivery's check. */
    @Test fun countWarningLeadsAccountRelaysWithItsCount() {
        render(warnings = listOf(TOO_MANY))
        val warning = composeRule.onNodeWithTag(COUNT_TAG).assertIsDisplayed()
        composeRule
            .onNodeWithText(app.resources.getQuantityString(R.plurals.relay_health_many_count_detail, 17, 17))
            .assertIsDisplayed()
        val heading = composeRule.onNodeWithText(app.getString(R.string.relay_count_heading_with_total, 3))
        val check = composeRule.onNodeWithTag(RELAY_HEALTH_CHECK_TAG)
        assertTrue(warning.getBoundsInRoot().top > heading.getBoundsInRoot().top)
        assertTrue(warning.getBoundsInRoot().top > check.getBoundsInRoot().top)
    }

    /** Dismiss hands MDK the warning, and a critical warning, which MDK will not dismiss, offers none. */
    @Test fun nonCriticalWarningsOfferDismiss() {
        val critical = warning(RelayWarningKindFfi.INBOX_LIST_EMPTY, RelayWarningSeverityFfi.CRITICAL)
        render(warnings = listOf(critical, TOO_MANY))
        composeRule.onNodeWithTag("relay-warning.INBOX_LIST_EMPTY.dismiss").assertDoesNotExist()
        composeRule.onNodeWithTag("$COUNT_TAG.dismiss").performClick()
        composeRule.runOnIdle { assertEquals(listOf(TOO_MANY), dismissed) }
    }

    /** Tiered size-limit and PoW warnings render distinct titles and independent inline dismiss controls. */
    @Test fun tieredWarningsShowDistinctTitlesAndInlineDismiss() {
        val sizeWarning =
            warning(RelayWarningKindFfi.RELAY_EVENT_LIMIT_TOO_SMALL, RelayWarningSeverityFfi.WARNING, listOf(INBOX))
        val sizeNotice =
            warning(RelayWarningKindFfi.RELAY_EVENT_LIMIT_TOO_SMALL, RelayWarningSeverityFfi.NOTICE, listOf(POSTING))
        val powWarning =
            warning(RelayWarningKindFfi.RELAY_REQUIRES_HIGH_POW, RelayWarningSeverityFfi.WARNING, listOf(INBOX))
        val powNotice =
            warning(RelayWarningKindFfi.RELAY_REQUIRES_HIGH_POW, RelayWarningSeverityFfi.NOTICE, listOf(OTHER))
        render(warnings = listOf(sizeWarning, sizeNotice, powWarning, powNotice))
        composeRule
            .onNodeWithText(app.getString(R.string.relay_health_size_limit_title))
            .assertIsDisplayed()
        composeRule
            .onNodeWithText(app.getString(R.string.relay_health_size_limit_notice_title))
            .assertIsDisplayed()
        composeRule
            .onNodeWithText(app.getString(R.string.relay_health_pow_title))
            .assertIsDisplayed()
        composeRule
            .onNodeWithText(app.getString(R.string.relay_health_pow_notice_title))
            .assertIsDisplayed()
        val dismissLabel =
            app.getString(
                R.string.relay_health_dismiss_named,
                app.getString(R.string.relay_health_pow_notice_title),
            )
        composeRule.onNodeWithContentDescription(dismissLabel).assertIsDisplayed()
        composeRule.onNodeWithTag("relay-warning.RELAY_EVENT_LIMIT_TOO_SMALL.NOTICE.dismiss").performClick()
        composeRule.runOnIdle { assertEquals(listOf(sizeNotice), dismissed) }
    }

    /** With stacked tiered warnings, the first relay fits inside a 360x780dp viewport and rows expand on tap. */
    @Test fun phoneViewportKeepsRelayVisibleWithStackedWarnings() {
        val warnings =
            listOf(
                warning(RelayWarningKindFfi.RELAY_EVENT_LIMIT_TOO_SMALL, relays = listOf(INBOX, POSTING)),
                warning(
                    RelayWarningKindFfi.RELAY_EVENT_LIMIT_TOO_SMALL,
                    RelayWarningSeverityFfi.NOTICE,
                    listOf(OTHER),
                ),
            )
        val view =
            RelayHealthView(
                health(
                    rows =
                        listOf(
                            healthRow(url = INBOX),
                            healthRow(url = POSTING, roles = listOf(RelayRoleFfi.WRITE)),
                            healthRow(url = OTHER, roles = listOf(RelayRoleFfi.WRITE)),
                        ),
                    warnings = warnings,
                ),
                repair = dev.ipf.marmotkit.RelayRepairModeFfi.APPLICABLE,
                onDismissWarning = { dismissed += it },
                onRestoreWarnings = { restores++ },
            )
        composeRule.setUiOtherContent(darkTheme = false) {
            RelaysContent(
                state = RelaysUiState(lists = relayLists(nip65 = listOf(POSTING, OTHER), inbox = listOf(INBOX))),
                onBack = {},
                onOpenRelay = {},
                onAdd = {},
                onRefresh = {},
                onRestore = {},
                health = view,
            )
        }
        val warningOne =
            composeRule.onNodeWithTag("relay-warning.RELAY_EVENT_LIMIT_TOO_SMALL.WARNING").getBoundsInRoot()
        val warningTwo =
            composeRule.onNodeWithTag("relay-warning.RELAY_EVENT_LIMIT_TOO_SMALL.NOTICE").getBoundsInRoot()
        val collapsedHeight = warningTwo.bottom - warningOne.top
        assertTrue(
            "Expected compact collapsed warning group (<= 140dp), was $collapsedHeight",
            collapsedHeight <= 140.dp,
        )
        val noticeTitle = app.getString(R.string.relay_health_size_limit_notice_title)
        composeRule
            .onNodeWithText(noticeTitle)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Collapsed"))
            .performClick()
        composeRule
            .onNodeWithText(noticeTitle)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Expanded"))
        composeRule
            .onNodeWithText(app.getString(R.string.relay_health_size_limit_detail, "other.example.com"))
            .assertIsDisplayed()
        val expandedBottom =
            composeRule.onNodeWithTag("relay-warning.RELAY_EVENT_LIMIT_TOO_SMALL.NOTICE").getBoundsInRoot().bottom
        assertTrue(expandedBottom > warningTwo.bottom)
    }

    /** Relay list headings and explanations standardize on Profile relays and Inbox relays. */
    @Test fun relayScreenUsesUnifiedProfileAndInboxNames() {
        render(warnings = emptyList())
        composeRule.onNodeWithText(app.getString(R.string.nip_65)).assertIsDisplayed()
        composeRule.onNodeWithText(app.getString(R.string.inbox)).assertIsDisplayed()
        assertEquals("Profile relays", app.getString(R.string.nip_65))
        assertEquals("Inbox relays", app.getString(R.string.inbox))
        assertEquals("Profile relays", app.getString(R.string.setup_step_relays))
        assertEquals("Some inbox relays refused invitations", app.getString(R.string.relay_health_failing_title))
    }

    /** A dismissed warning is not shown, and Show dismissed warnings counts it and asks MDK to bring it back. */
    @Test fun dismissedWarningsHideUntilRestored() {
        render(warnings = listOf(TOO_MANY.copy(dismissed = true, dismissedUntilUnix = 1uL)))
        composeRule.onNodeWithTag(COUNT_TAG).assertDoesNotExist()
        val label = app.resources.getQuantityString(R.plurals.relay_health_show_dismissed, 1, 1)
        composeRule.onNodeWithTag(RELAY_HEALTH_RESTORE_TAG).assert(hasText(label)).performClick()
        composeRule.runOnIdle { assertEquals(1, restores) }
    }

    /** Without a dismissed warning there is nothing to bring back. */
    @Test fun restoreRowNeedsADismissedWarning() {
        render(warnings = listOf(TOO_MANY))
        composeRule.onNodeWithTag(RELAY_HEALTH_RESTORE_TAG).assertDoesNotExist()
    }

    /** A posting relay MDK warns about carries the reachability flag in its row. */
    @Test fun unreachablePostingRelayIsFlagged() {
        render(warnings = listOf(warning(RelayWarningKindFfi.NIP65_RELAY_UNREACHABLE, relays = listOf(POSTING))))
        composeRule
            .onNodeWithTag("relays.row.$POSTING")
            .assert(hasText(app.getString(R.string.relay_check_flag_reachability), substring = true))
    }

    /** A posting relay's page shows its reachability with the time of the check. */
    @Test fun postingRelayPageShowsReachability() {
        val row =
            healthRow(
                url = POSTING,
                state = RelayHealthStateFfi.HEALTHY,
                checkedAtUnix = 1_764_500_000uL,
                roles = listOf(RelayRoleFfi.WRITE),
            )
        composeRule.setUiOtherContent(darkTheme = false) {
            RelayDetailsScreen(
                relay = AccountRelay(POSTING, setOf(AccountRelayRole.Profile)),
                lists = relayLists(nip65 = listOf(INBOX, POSTING), inbox = listOf(INBOX)),
                busy = false,
                onBack = {},
                onSetRole = { _, _ -> },
                onRemove = {},
                health = row,
            )
        }
        composeRule
            .onNodeWithTag(RELAY_CHECKS_TAG)
            .assert(hasText(app.getString(R.string.relay_check_reachability), substring = true))
            .assert(hasText(app.getString(R.string.relay_check_reachable), substring = true))
    }

    /** Renders Relays for [INBOX], [POSTING] and [OTHER] with [warnings]. */
    private fun render(warnings: List<AccountRelayWarningFfi>) {
        val view =
            RelayHealthView(
                health(
                    rows =
                        listOf(
                            healthRow(url = INBOX),
                            healthRow(url = POSTING, roles = listOf(RelayRoleFfi.WRITE)),
                            healthRow(url = OTHER, roles = listOf(RelayRoleFfi.WRITE)),
                        ),
                    warnings = warnings,
                ),
                onDismissWarning = { dismissed += it },
                onRestoreWarnings = { restores++ },
            )
        composeRule.setUiOtherContent(darkTheme = false) {
            RelaysContent(
                state = RelaysUiState(lists = relayLists(nip65 = listOf(POSTING, OTHER), inbox = listOf(INBOX))),
                onBack = {},
                onOpenRelay = {},
                onAdd = {},
                onRefresh = {},
                onRestore = {},
                health = view,
            )
        }
    }

    private companion object {
        const val INBOX = "wss://inbox.example.com"
        const val POSTING = "wss://posting.example.com"
        const val OTHER = "wss://other.example.com"
        const val COUNT_TAG = "relay-warning.TOO_MANY_RELAYS"
        val TOO_MANY = warning(RelayWarningKindFfi.TOO_MANY_RELAYS).copy(observedValue = 17uL, recommendedValue = 8uL)
    }
}
