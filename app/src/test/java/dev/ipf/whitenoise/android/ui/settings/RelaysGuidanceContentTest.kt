package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountRelayWarningFfi
import dev.ipf.marmotkit.RelayHealthFaultFfi
import dev.ipf.marmotkit.RelayHealthStateFfi
import dev.ipf.marmotkit.RelayRepairActionFfi
import dev.ipf.marmotkit.RelayRepairModeFfi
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
import org.robolectric.annotation.GraphicsMode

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

    /**
     * Replacing a warning of the same kind and severity with a different affected relay mid-press does not dismiss
     * either warning on touch-up, while a fresh click dismisses the replacement.
     */
    @Test fun replacingWarningMidDismissPressDoesNotDismissReplacement() {
        val original = warning(kind = RelayWarningKindFfi.INBOX_RELAY_UNREACHABLE, relays = listOf(INBOX))
        val replacement = warning(kind = RelayWarningKindFfi.INBOX_RELAY_UNREACHABLE, relays = listOf(POSTING))
        val activeWarnings = mutableStateOf(listOf(original))
        val rows = listOf(healthRow(url = INBOX), healthRow(url = POSTING, roles = listOf(RelayRoleFfi.WRITE)))
        val state = RelaysUiState(lists = relayLists(nip65 = listOf(POSTING), inbox = listOf(INBOX)))
        composeRule.setUiOtherContent(darkTheme = false) {
            val view =
                RelayHealthView(
                    health(rows = rows, warnings = activeWarnings.value),
                    onDismissWarning = { dismissed += it },
                )
            RelaysContent(
                state = state,
                onBack = {},
                onOpenRelay = {},
                onAdd = {},
                onRefresh = {},
                onRestore = {},
                health = view,
            )
        }
        composeRule.onNodeWithTag("${original.tag}.dismiss").performTouchInput { down(center) }
        composeRule.runOnIdle { activeWarnings.value = listOf(replacement) }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("${replacement.tag}.dismiss").assertIsDisplayed().performTouchInput { up() }
        composeRule.runOnIdle { assertTrue("Expected replacement warning to stay active", dismissed.isEmpty()) }
        composeRule.onNodeWithTag("${replacement.tag}.dismiss").performClick()
        composeRule.runOnIdle { assertEquals(listOf(replacement), dismissed) }
    }

    /** Clearing delivery warnings above a scrolled Check inbox relays row keeps the check row visible in view. */
    @Test fun clearingWarningAboveScrolledCheckRowKeepsCheckRowInView() {
        val first = warning(kind = RelayWarningKindFfi.INBOX_RELAY_UNREACHABLE, relays = listOf(INBOX))
        val second = warning(kind = RelayWarningKindFfi.INBOX_RELAY_FAILING, relays = listOf(INBOX))
        val activeWarnings = mutableStateOf(listOf(first, second))
        val extraRelays = (1..12).map { "wss://relay-$it.example" }
        val rows = listOf(healthRow(url = INBOX)) + extraRelays.map { healthRow(url = it) }
        val state = RelaysUiState(lists = relayLists(nip65 = extraRelays, inbox = listOf(INBOX)))
        composeRule.setUiOtherContent(darkTheme = false) {
            Box(Modifier.size(360.dp, 420.dp)) {
                val view =
                    RelayHealthView(
                        health(rows = rows, warnings = activeWarnings.value),
                        repair = RelayRepairModeFfi.APPLICABLE.takeIf { activeWarnings.value.isNotEmpty() },
                    )
                RelaysContent(
                    state = state,
                    onBack = {},
                    onOpenRelay = {},
                    onAdd = {},
                    onRefresh = {},
                    onRestore = {},
                    health = view,
                )
            }
        }
        val initialTop =
            composeRule
                .onNodeWithTag(RELAY_HEALTH_CHECK_TAG)
                .assertIsDisplayed()
                .getBoundsInRoot()
                .top
        composeRule.onNodeWithTag("settings.list").performTouchInput {
            down(center)
            moveBy(Offset(0f, -(initialTop.value - 40f)), delayMillis = 200L)
            up()
        }
        composeRule.waitForIdle()
        val checkBefore = composeRule.onNodeWithTag(RELAY_HEALTH_CHECK_TAG).assertIsDisplayed().getBoundsInRoot()
        assertTrue(
            "Expected check row scrolled past warnings (was $initialTop, now ${checkBefore.top})",
            checkBefore.top < initialTop - 150.dp,
        )
        composeRule.runOnIdle { activeWarnings.value = emptyList() }
        composeRule.waitForIdle()
        val checkAfter = composeRule.onNodeWithTag(RELAY_HEALTH_CHECK_TAG).assertIsDisplayed().getBoundsInRoot()
        assertEquals(checkBefore.top, checkAfter.top)
    }

    /** Expanding a warning group and dismissing its first warning keeps the remaining warnings expanded. */
    @Test fun dismissingFirstWarningKeepsExpandedGroupOpen() {
        val first = warning(kind = RelayWarningKindFfi.INBOX_RELAY_UNREACHABLE, relays = listOf(INBOX))
        val second = warning(kind = RelayWarningKindFfi.INBOX_RELAY_FAILING, relays = listOf(INBOX))
        val third =
            warning(
                kind = RelayWarningKindFfi.RELAY_EVENT_LIMIT_TOO_SMALL,
                severity = RelayWarningSeverityFfi.NOTICE,
                relays = listOf(INBOX),
            )
        val activeWarnings = mutableStateOf(listOf(first, second, third))
        val rows = listOf(healthRow(url = INBOX), healthRow(url = POSTING, roles = listOf(RelayRoleFfi.WRITE)))
        val state = RelaysUiState(lists = relayLists(nip65 = listOf(POSTING), inbox = listOf(INBOX)))
        composeRule.setUiOtherContent(darkTheme = false) {
            val view =
                RelayHealthView(
                    health(rows = rows, warnings = activeWarnings.value),
                    onDismissWarning = { dismissedWarning ->
                        dismissed += dismissedWarning
                        activeWarnings.value = activeWarnings.value.filterNot { it == dismissedWarning }
                    },
                )
            RelaysContent(
                state = state,
                onBack = {},
                onOpenRelay = {},
                onAdd = {},
                onRefresh = {},
                onRestore = {},
                health = view,
            )
        }
        composeRule.onNodeWithTag("relay-warnings.toggle.${first.tag}").performClick()
        composeRule.onNodeWithTag(third.tag).assertIsDisplayed()
        composeRule.onNodeWithTag("${first.tag}.dismiss").performClick()
        composeRule.onNodeWithTag(second.tag).assertIsDisplayed()
        composeRule.onNodeWithTag(third.tag).assertIsDisplayed()
        composeRule.runOnIdle { assertEquals(listOf(first), dismissed) }
    }

    /**
     * Consecutive size-limit warning and notice tiers render distinct titles and independent inline dismiss buttons
     * once the collapsed secondary warning is expanded.
     */
    @Test fun tieredSizeLimitWarningsRenderDistinctTitlesAndInlineDismiss() {
        val severe =
            warning(RelayWarningKindFfi.RELAY_EVENT_LIMIT_TOO_SMALL, RelayWarningSeverityFfi.WARNING, listOf(INBOX))
        val mild =
            warning(RelayWarningKindFfi.RELAY_EVENT_LIMIT_TOO_SMALL, RelayWarningSeverityFfi.NOTICE, listOf(POSTING))
        render(warnings = listOf(severe, mild))
        composeRule.onNodeWithText(app.getString(R.string.relay_health_size_limit_title)).assertIsDisplayed()
        composeRule.onNodeWithTag(mild.tag).assertDoesNotExist()
        composeRule.onNodeWithTag("relay-warnings.toggle.${severe.tag}").performClick()
        composeRule.onNodeWithText(app.getString(R.string.relay_health_size_limit_notice_title)).assertIsDisplayed()
        composeRule.onNodeWithTag("${mild.tag}.dismiss").performClick()
        composeRule.runOnIdle { assertEquals(listOf(mild), dismissed) }
    }

    /**
     * In a 360x780dp phone viewport with all five mixed warnings active, the entire first relay row stays above the
     * fold, account-wide warnings stay reachable above the relay rows, and each dismiss icon names its warning.
     */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun fiveMixedWarningsKeepFirstRelayRowAbovePhoneFoldAndExpandRemaining() {
        val working = "wss://relay.example.com"
        val failing = "wss://paid.example.com"
        val (view, inboxNotice, tooMany) = mixedFiveWarningsView(working, failing)
        val state = RelaysUiState(lists = relayLists(nip65 = listOf(working), inbox = listOf(working, failing)))
        composeRule.setUiOtherContent(darkTheme = false) {
            Box(Modifier.size(360.dp, 780.dp)) {
                RelaysContent(
                    state = state,
                    onBack = {},
                    onOpenRelay = {},
                    onAdd = {},
                    onRefresh = {},
                    onRestore = {},
                    health = view,
                )
            }
        }
        val listBounds = composeRule.onNodeWithTag("settings.list").getBoundsInRoot()
        val accountToggle = "relay-warnings.toggle.relay-warning.NIP65_RELAYS_NOT_ALLOWED"
        val accountToggleBounds =
            composeRule
                .onNodeWithTag(accountToggle)
                .assertIsDisplayed()
                .getBoundsInRoot()
        val relayBounds =
            composeRule
                .onNodeWithTag("relays.row.$working")
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        assertTrue(
            "Expected account warning toggle above first relay row: toggle=$accountToggleBounds relay=$relayBounds",
            accountToggleBounds.bottom <= relayBounds.top,
        )
        assertTrue(
            "Expected entire first relay row above 780dp fold: relay=$relayBounds list=$listBounds",
            relayBounds.bottom <= listBounds.bottom && relayBounds.bottom <= 780.dp,
        )
        composeRule.onNodeWithTag(inboxNotice.tag).assertDoesNotExist()
        composeRule.onNodeWithTag("relay-warnings.toggle.relay-warning.INBOX_RELAY_UNREACHABLE").performClick()
        composeRule.onNodeWithTag(inboxNotice.tag).assertIsDisplayed()
        assertNamedDismissAndClick(inboxNotice.tag, R.string.relay_health_size_limit_notice_title)
        composeRule.onNodeWithTag("settings.list").performScrollToNode(hasTestTag(accountToggle))
        composeRule.onNodeWithTag(accountToggle).performClick()
        composeRule.onNodeWithTag("settings.list").performScrollToNode(hasTestTag("${tooMany.tag}.dismiss"))
        assertNamedDismissAndClick(tooMany.tag, R.string.relay_health_many_title)
        composeRule.runOnIdle { assertEquals(listOf(inboxNotice, tooMany), dismissed) }
    }

    /** Verifies a warning's dismiss icon announces the named warning in TalkBack and clicks it. */
    private fun assertNamedDismissAndClick(
        warningTag: String,
        titleRes: Int,
    ) {
        composeRule
            .onNodeWithTag("$warningTag.dismiss")
            .assert(hasContentDescription(app.getString(R.string.relay_health_dismiss_named, app.getString(titleRes))))
            .performClick()
    }

    /**
     * With 17 relays, a delivery warning, Fix setup, a dismissed-warning restore row, and an account-wide count
     * warning, the entire first relay row still fits above 780dp and the account warning stays above the relay list.
     */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun seventeenRelaysCountWarningKeepsFirstRelayFullyAboveFoldAndAccountWarningAboveList() {
        val relays = (1..17).map { "wss://relay-$it.example.com" }
        val delivery = warning(kind = RelayWarningKindFfi.INBOX_RELAY_FAILING, relays = listOf(relays.first()))
        val dismissedWarning =
            warning(
                kind = RelayWarningKindFfi.SINGLE_INBOX_RELAY,
                severity = RelayWarningSeverityFfi.NOTICE,
                relays = listOf(relays.first()),
            ).copy(dismissed = true)
        val countWarning =
            warning(
                kind = RelayWarningKindFfi.TOO_MANY_RELAYS,
                severity = RelayWarningSeverityFfi.NOTICE,
                actions = listOf(RelayRepairActionFfi.TRIM_RELAYS),
            ).copy(observedValue = 17u)
        val view =
            RelayHealthView(
                health(
                    rows = relays.map { healthRow(url = it) },
                    warnings = listOf(delivery, dismissedWarning, countWarning),
                ),
                repair = RelayRepairModeFfi.APPLICABLE,
            )
        val state = RelaysUiState(lists = relayLists(nip65 = relays, inbox = listOf(relays.first())))
        composeRule.setUiOtherContent(darkTheme = false) {
            Box(Modifier.size(360.dp, 780.dp)) {
                RelaysContent(
                    state = state,
                    onBack = {},
                    onOpenRelay = {},
                    onAdd = {},
                    onRefresh = {},
                    onRestore = {},
                    health = view,
                )
            }
        }
        val listBounds = composeRule.onNodeWithTag("settings.list").getBoundsInRoot()
        val accountWarning = composeRule.onNodeWithTag(countWarning.tag).assertIsDisplayed()
        val firstRelay = composeRule.onNodeWithTag("relays.row.${relays.first()}").assertIsDisplayed()
        val firstRelayBounds = firstRelay.getUnclippedBoundsInRoot()
        assertTrue(accountWarning.getBoundsInRoot().bottom <= firstRelayBounds.top)
        assertTrue(
            "Expected first relay fully above 780dp: relay=$firstRelayBounds list=$listBounds",
            firstRelayBounds.bottom <= listBounds.bottom && firstRelayBounds.bottom <= 780.dp,
        )
    }

    /** Builds the five-warning mixed health fixture with inbox and account-wide warnings. */
    private fun mixedFiveWarningsView(
        working: String,
        failing: String,
    ): Triple<RelayHealthView, AccountRelayWarningFfi, AccountRelayWarningFfi> {
        val inboxNotice =
            warning(
                kind = RelayWarningKindFfi.RELAY_EVENT_LIMIT_TOO_SMALL,
                severity = RelayWarningSeverityFfi.NOTICE,
                relays = listOf(failing),
                actions = listOf(RelayRepairActionFfi.REMOVE_INBOX_RELAY),
            )
        val tooMany =
            warning(
                kind = RelayWarningKindFfi.TOO_MANY_RELAYS,
                severity = RelayWarningSeverityFfi.NOTICE,
                actions = listOf(RelayRepairActionFfi.TRIM_RELAYS),
            )
        val warnings =
            listOf(
                warning(
                    kind = RelayWarningKindFfi.INBOX_RELAY_UNREACHABLE,
                    relays = listOf(failing),
                    actions = listOf(RelayRepairActionFfi.REMOVE_INBOX_RELAY),
                ),
                warning(
                    kind = RelayWarningKindFfi.RELAY_EVENT_LIMIT_TOO_SMALL,
                    relays = listOf(working, POSTING),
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
                inboxNotice,
                tooMany,
            )
        val checkedAt = 1_764_500_000uL
        val rows =
            listOf(
                healthRow(
                    url = failing,
                    state = RelayHealthStateFfi.FAILING,
                    fault = RelayHealthFaultFfi.PAYMENT_REQUIRED,
                    checkedAtUnix = checkedAt,
                ),
                healthRow(url = working, state = RelayHealthStateFfi.HEALTHY, checkedAtUnix = checkedAt),
                healthRow(url = POSTING, state = RelayHealthStateFfi.HEALTHY, roles = listOf(RelayRoleFfi.WRITE)),
            )
        val view =
            RelayHealthView(
                health(rows = rows, warnings = warnings),
                repair = RelayRepairModeFfi.APPLICABLE,
                onDismissWarning = { dismissed += it },
            )
        return Triple(view, inboxNotice, tooMany)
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
