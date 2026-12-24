package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountRelayListsFfi
import dev.ipf.marmotkit.MissingRelayListKindFfi
import dev.ipf.marmotkit.RelayListFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.MarmotClient
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Contract of the Relays list: publication status, contextual actions, one row per relay, and Restore defaults. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h1600dp-mdpi")
class RelaysContentTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val app = ApplicationProvider.getApplicationContext<Context>()
    private var opened: String? = null
    private var adds = 0
    private var refreshes = 0
    private var restores = 0

    /** A relay in both lists appears once with both roles; a posting-only relay carries one role. */
    @Test fun relaysAreUnitedAcrossListsInFirstSeenOrder() {
        val relays = accountRelays(relayLists(nip65 = listOf(A, B), inbox = listOf(B, C)))
        assertEquals(listOf(A, B, C), relays.map { it.url })
        assertEquals(setOf(AccountRelayRole.Profile), relays[0].roles)
        assertEquals(setOf(AccountRelayRole.Profile, AccountRelayRole.Inbox), relays[1].roles)
        assertEquals("b.example.com", relays[1].name)
    }

    /** The relay count follows list edits while health is stale. */
    @Test fun accountRelayHeadingFollowsDisplayedRowsWithStaleHealth() {
        val urls = List(9) { index -> "wss://relay-${index + 1}.example.com" }
        val total = mutableStateOf(8)
        val staleHealth = RelayHealthView(health(rows = urls.take(8).map { healthRow(url = it) }))
        composeRule.setUiOtherContent(darkTheme = false) {
            val shown = urls.take(total.value)
            RelaysContent(
                state = RelaysUiState(lists = relayLists(nip65 = shown, inbox = shown.take(1))),
                onBack = {},
                onOpenRelay = {},
                onAdd = {},
                onRefresh = {},
                onRestore = {},
                health = staleHealth,
            )
        }

        composeRule.onNodeWithText("Account relays (8)").assertIsDisplayed()
        composeRule.onNodeWithTag("relays.row.${urls.first()}").assertIsDisplayed()
        composeRule.runOnIdle { total.value = 9 }
        composeRule.onNodeWithText("Account relays (9)").assertIsDisplayed()
        composeRule.onNodeWithText("Account relays (8)").assertDoesNotExist()
        composeRule.runOnIdle { total.value = 3 }
        composeRule.onNodeWithText("Account relays (3)").assertIsDisplayed()
        composeRule
            .onNodeWithTag(RELAY_COUNT_GUIDANCE_TAG)
            .performScrollTo()
            .assertIsDisplayed()
    }

    /** Shows guidance without a count while loading, then counts every displayed row including an unusable import. */
    @Test fun accountRelayHeadingCountsTheLoadedListWithoutHealth() {
        val lists = mutableStateOf<AccountRelayListsFfi?>(null)
        composeRule.setUiOtherContent(darkTheme = false) {
            RelaysContent(
                state = RelaysUiState(lists = lists.value),
                onBack = {},
                onOpenRelay = {},
                onAdd = {},
                onRefresh = {},
                onRestore = {},
            )
        }

        composeRule.onNodeWithText("Account relays").assertIsDisplayed()
        composeRule.onNodeWithText("Account relays (0)").assertDoesNotExist()
        composeRule
            .onNodeWithText("Aim for 3–5 reliable relays that cover invitations and your profile.")
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.runOnIdle { lists.value = relayLists(nip65 = listOf(A, UNUSABLE), inbox = listOf(A)) }
        composeRule.onNodeWithText("Account relays (2)").assertIsDisplayed()
        composeRule.onNodeWithTag("relays.row.$UNUSABLE").assertExists()
        composeRule.runOnIdle { lists.value = relayLists(nip65 = emptyList(), inbox = emptyList()) }
        composeRule.onNodeWithText("Account relays (0)").assertIsDisplayed()
    }

    /** Both lists published: Published statuses, Refresh status only, and Restore enabled away from the defaults. */
    @Test fun publishedListsOfferRefreshOnly() {
        render(relayLists(nip65 = listOf(POST), inbox = listOf(INBOX)))
        composeRule.onNodeWithTag("relay.publication.posting").assertExists()
        composeRule.onAllNodesWithText(app.getString(R.string.relay_list_published)).assertCountEquals(2)
        composeRule.onNodeWithTag("relay.publication.publish").assertDoesNotExist()
        composeRule.onNodeWithText(app.getString(R.string.relay_lists_published_help)).assertExists()
        composeRule.onNodeWithTag("relay.publication.refresh").performClick()
        composeRule.runOnIdle { assertEquals(1, refreshes) }
        composeRule.onNodeWithText("post.example.com").performScrollTo().performClick()
        composeRule.runOnIdle { assertEquals(POST, opened) }
        composeRule.onNodeWithText(app.getString(R.string.add_relay)).performScrollTo().performClick()
        composeRule.runOnIdle { assertEquals(1, adds) }
        composeRule
            .onNodeWithTag("relays.restore")
            .performScrollTo()
            .assertIsEnabled()
            .performClick()
        composeRule.runOnIdle { assertEquals(1, restores) }
    }

    /** An incomplete lookup still offers a read-only refresh. */
    @Test fun missingListOffersRefresh() {
        render(relayLists(nip65 = listOf(POST), inbox = emptyList(), missing = listOf(MissingRelayListKindFfi.INBOX)))
        composeRule.onNodeWithText(app.getString(R.string.relay_list_missing)).assertExists()
        composeRule.onNodeWithText(app.getString(R.string.relay_lists_missing_help)).assertExists()
        composeRule.onNodeWithTag("relay.publication.publish").assertDoesNotExist()
        composeRule.onNodeWithTag("relay.publication.refresh").performClick()
        composeRule.runOnIdle { assertEquals(1, refreshes) }
    }

    /** Without a projection both statuses are unavailable and the saved-settings explainer shows. */
    @Test fun unavailableProjectionShowsUnavailableStatuses() {
        render(lists = null)
        composeRule.onNodeWithText(app.getString(R.string.relay_lists_unavailable_help)).assertExists()
        composeRule.onNodeWithTag("relays.restore").performScrollTo().assertIsNotEnabled()
    }

    /** The refresh progress row replaces the action. */
    @Test fun runningRefreshShowsProgress() {
        render(
            relayLists(nip65 = listOf(POST), inbox = listOf(INBOX)),
            refresh = RelayListRefresh.Running,
        )
        composeRule.onNodeWithText(app.getString(R.string.relay_list_refreshing)).assertExists()
        composeRule.onNodeWithTag("relay.publication.refresh").assertDoesNotExist()
    }

    /** A failed refresh keeps the last status and offers Retry. */
    @Test fun failedRefreshOffersRetry() {
        render(
            relayLists(nip65 = listOf(POST), inbox = emptyList(), missing = listOf(MissingRelayListKindFfi.INBOX)),
            refresh = RelayListRefresh.Failed,
        )
        composeRule.onNodeWithText(app.getString(R.string.relay_list_refresh_failed)).assertExists()
        composeRule.onNodeWithTag("relay.publication.retry").performClick()
        composeRule.runOnIdle { assertEquals(1, refreshes) }
    }

    /** An imported insecure address stays listed, flagged, with the callout above the lists. */
    @Test fun importedInsecureRelayIsFlaggedNotDropped() {
        render(relayLists(nip65 = listOf(POST, LEGACY), inbox = emptyList()))
        composeRule.onNodeWithTag("relays.imported.issue").assertExists()
        composeRule.onNodeWithText("legacy.example.com").performScrollTo().assertExists()
        assertSummary(LEGACY, app.getString(R.string.relay_needs_attention))
    }

    /**
     * A row's title already names its address, so the summary leaves the address out, except where two entries share
     * a title and only the full addresses tell them apart.
     */
    @Test fun summaryRepeatsTheAddressOnlyForEntriesSharingATitle() {
        val secure = "wss://legacy.example.com"
        render(relayLists(nip65 = listOf(POST, LEGACY, secure), inbox = emptyList()))
        composeRule.onNode(hasTestTag("relays.row.$POST") and hasText(POST)).assertDoesNotExist()
        assertSummary(LEGACY, "$LEGACY · " + app.getString(R.string.relay_needs_attention))
        assertSummary(secure, secure)
    }

    /** A valid onion relay gets the Tor explanation, not the insecure-connection callout or note. */
    @Test fun importedOnionRelayExplainsTorInsteadOfInsecureTransport() {
        render(relayLists(nip65 = listOf(POST, ONION), inbox = listOf(ONION)))
        composeRule.onNodeWithTag("relays.imported.onion").assertExists()
        composeRule.onNodeWithText(app.getString(R.string.relay_onion_issue_detail)).assertExists()
        composeRule.onNodeWithTag("relays.imported.issue").assertDoesNotExist()
        composeRule.onNodeWithText(app.getString(R.string.relay_imported_issue_detail)).assertDoesNotExist()
        assertSummary(ONION, app.getString(R.string.relay_onion_needs_tor))
        composeRule
            .onNode(hasTestTag("relays.row.$ONION") and hasText(app.getString(R.string.relay_needs_attention)))
            .assertDoesNotExist()
    }

    /** Onion, clearnet ws:// and unusable imports each keep their own callout and summary note. */
    @Test fun mixedImportsShowDistinctOnionInsecureAndInvalidFeedback() {
        render(relayLists(nip65 = listOf(POST, LEGACY, ONION, DECEPTIVE, UNUSABLE), inbox = emptyList()))
        composeRule.onNodeWithTag("relays.imported.issue").assertExists()
        composeRule.onNodeWithTag("relays.imported.onion").assertExists()
        composeRule.onNodeWithTag("relays.imported.unusable").assertExists()
        composeRule.onNodeWithText(app.getString(R.string.relay_unusable_issue_title)).assertExists()
        assertSummary(DECEPTIVE, app.getString(R.string.relay_needs_attention))
        assertSummary(UNUSABLE, app.getString(R.string.relay_unusable_address))
        composeRule.onNodeWithText("post.example.com").performScrollTo().assertExists()
    }

    /** Imported onion entries and their roles stay listed rather than being filtered from the projection. */
    @Test fun importedOnionEntriesKeepTheirRoles() {
        val relays = accountRelays(relayLists(nip65 = listOf(ONION), inbox = listOf(ONION, POST)))
        assertEquals(listOf(ONION, POST), relays.map { it.url })
        assertEquals(setOf(AccountRelayRole.Profile, AccountRelayRole.Inbox), relays.first().roles)
        assertTrue(relays.first().needsAttention)
    }

    /** An onion address shows the Tor explanation once, announces a short error and keeps Add disabled. */
    @Test fun addSheetExplainsOnionAddressesNeedTor() {
        composeRule.setUiOtherContent(darkTheme = false) {
            AddRelaySheet(
                existing = emptyList(),
                busy = false,
                rejectedUrls = emptyList(),
                onDismiss = {},
                onAdd = { _, _, _ -> },
            )
        }
        composeRule.onNodeWithTag("relay.add.url").performTextInput(ONION)
        composeRule.onNodeWithText(app.getString(R.string.relay_onion_add_error)).assertExists()
        // The long explanation is visible once; the announced error is only the short note, not a repeat.
        composeRule
            .onNodeWithTag("relay.add.url")
            .assert(
                SemanticsMatcher.expectValue(SemanticsProperties.Error, app.getString(R.string.relay_onion_needs_tor)),
            )
        composeRule.onNodeWithTag("relay.add.submit").assertIsNotEnabled()
        composeRule.onNodeWithTag("relay.add.url").performTextClearance()
        composeRule.onNodeWithTag("relay.add.url").performTextInput("wss://$ONION_HOST")
        composeRule.onNodeWithText(app.getString(R.string.relay_onion_add_error)).assertExists()
        composeRule.onNodeWithTag("relay.add.submit").assertIsNotEnabled()
        composeRule.onNodeWithTag("relay.add.url").performTextClearance()
        composeRule.onNodeWithTag("relay.add.url").performTextInput(LEGACY)
        composeRule.onNodeWithText(app.getString(R.string.relay_onion_add_error)).assertDoesNotExist()
        composeRule.onNodeWithTag("relay.add.submit").assertIsNotEnabled()
    }

    /**
     * Restore default relays is disabled once NIP-65 holds White Noise's account relays and Inbox its messaging
     * relays, whatever MarmotKit reports as `defaultRelays`, and offered again when either list differs.
     */
    @Test fun restoreIsDisabledAtDefaults() {
        val lists =
            relayLists(nip65 = MarmotClient.accountRelays, inbox = MarmotClient.bootstrapRelays, defaults = listOf(A))
        assertTrue(lists.usesDefaultRelays())
        assertFalse(
            relayLists(nip65 = MarmotClient.bootstrapRelays, inbox = MarmotClient.bootstrapRelays).usesDefaultRelays(),
        )
        assertFalse(
            relayLists(nip65 = MarmotClient.accountRelays, inbox = MarmotClient.accountRelays).usesDefaultRelays(),
        )
        render(lists)
        composeRule.onNodeWithTag("relays.restore").performScrollTo().assertIsNotEnabled()
        composeRule.onNodeWithText(app.getString(R.string.relay_defaults_in_use)).assertExists()
        composeRule.onAllNodesWithText(app.getString(R.string.relay_list_published)).assertCountEquals(2)
    }

    /** An entry the defaults lack still offers Restore, even one that does not normalize, since Restore removes it. */
    @Test fun restoreIsOfferedWhenADefaultListAlsoHoldsAnUnusableEntry() {
        val lists = relayLists(nip65 = MarmotClient.accountRelays + LEGACY, inbox = MarmotClient.bootstrapRelays)
        assertFalse(lists.usesDefaultRelays())
        render(lists)
        composeRule.onNodeWithTag("relays.restore").performScrollTo().assertIsEnabled()
    }

    /** Lists that share one relay MarmotKit reports as the account's default are not White Noise's defaults. */
    @Test fun restoreIsOfferedWhenBothListsHoldTheAccountsOwnRelay() {
        val lists = relayLists(nip65 = listOf(A), inbox = listOf(A), defaults = listOf(A))
        assertFalse(lists.usesDefaultRelays())
        render(lists)
        composeRule.onNodeWithTag("relays.restore").performScrollTo().assertIsEnabled()
        composeRule.onNodeWithText(app.getString(R.string.relay_restore_help)).assertExists()
    }

    /** Refreshing disables Add and Restore, while a relay can still be opened. */
    @Test fun refreshDisablesAddAndRestoreButOpensRelayDetails() {
        render(
            relayLists(nip65 = listOf(POST), inbox = emptyList(), missing = listOf(MissingRelayListKindFfi.INBOX)),
            refresh = RelayListRefresh.Running,
        )
        composeRule.onNodeWithText(app.getString(R.string.add_relay)).performScrollTo().assertIsNotEnabled()
        composeRule.onNodeWithTag("relays.restore").performScrollTo().assertIsNotEnabled()
        composeRule
            .onNodeWithTag("relays.row.$POST")
            .performScrollTo()
            .assertIsEnabled()
            .performClick()
        composeRule.runOnIdle { assertEquals(POST, opened) }
    }

    /** An in-flight edit disables refresh until the updated list can be read. */
    @Test fun editDisablesRefresh() {
        render(
            relayLists(nip65 = listOf(POST), inbox = emptyList(), missing = listOf(MissingRelayListKindFfi.INBOX)),
            busy = true,
        )
        composeRule.onNodeWithTag("relay.publication.refresh").assertIsNotEnabled()
    }

    /** Submitting the real Add Relay sheet enters its labelled, disabled progress state without throwing. */
    @Test fun addRelayShowsLabelledProgressWhilePublishing() {
        val busy = mutableStateOf(false)
        var submittedUrl: String? = null
        composeRule.setUiOtherContent(darkTheme = false) {
            AddRelaySheet(
                existing = emptyList(),
                busy = busy.value,
                rejectedUrls = emptyList(),
                onDismiss = {},
                onAdd = { url, _, _ ->
                    submittedUrl = url.single()
                    busy.value = true
                },
            )
        }
        composeRule.onNodeWithTag("relay.add.url").performTextInput(A)
        composeRule.onNodeWithTag("relay.add.submit").assertIsEnabled().performClick()
        composeRule.runOnIdle { assertEquals(A, submittedUrl) }
        composeRule.onNodeWithText(app.getString(R.string.relay_list_publishing)).assertIsDisplayed()
        composeRule
            .onNodeWithTag("relay.add.submit")
            .assertIsNotEnabled()
            .assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.StateDescription,
                    app.getString(R.string.button_in_progress),
                ),
            )
    }

    /** After one role was added, retry adds only the remaining selected role instead of rejecting the URL. */
    @Test fun partialAddCanRetryTheMissingRole() {
        val existing = listOf(AccountRelay(A, setOf(AccountRelayRole.Profile)))
        assertEquals(setOf(AccountRelayRole.Inbox), missingRelayRoles(existing, A, AccountRelayRole.entries.toSet()))
        assertTrue(missingRelayRoles(existing, A, setOf(AccountRelayRole.Profile)).isEmpty())
    }

    /** A default is still useful when it's only configured for posting, even if another default is already in Inbox. */
    @Test fun suggestedInboxRelaysExcludeEquivalentInboxAddressesButKeepProfileOnlyDefaults() {
        val (inbox, profile) = MarmotClient.bootstrapRelays
        val existing =
            listOf(
                AccountRelay("$inbox:443/", setOf(AccountRelayRole.Inbox)),
                AccountRelay(profile, setOf(AccountRelayRole.Profile)),
            )
        assertEquals(listOf(profile), suggestedInboxRelays(existing))
    }

    /** A Unicode address on a custom port leaves the standard-port recommendation available. */
    @Test fun inboxCustomPortDoesNotHideTheWhiteNoiseRecommendations() {
        val defaults = MarmotClient.bootstrapRelays
        val inbox = setOf(AccountRelayRole.Inbox)
        val custom = defaults.first().replace('.', '。') + ":8443"
        val existing = listOf(AccountRelay(custom, inbox))
        assertEquals(defaults, suggestedInboxRelays(existing))
        assertEquals(inbox, missingRelayRoles(existing, defaults.first(), inbox))
    }

    /** The warning triangle hides the recommendation until tapped; its dialog submits only Inbox and can retry. */
    @Test fun tappingSuggestedRelaySubmitsInboxOnlyAndCanRetry() {
        val url = MarmotClient.bootstrapRelays.first()
        val busy = mutableStateOf(false)
        val rejected = mutableStateOf(emptyList<String>())
        val submitted = mutableListOf<Pair<String, Set<AccountRelayRole>>>()
        composeRule.setUiOtherContent(darkTheme = false) {
            AddRelaySheet(
                existing = emptyList(),
                busy = busy.value,
                rejectedUrls = rejected.value,
                suggestedInboxRelays = listOf(url),
                onDismiss = {},
                onAdd = { address, roles, _ ->
                    submitted += address.single() to roles
                    busy.value = true
                },
            )
        }
        composeRule.onNodeWithText(app.getString(R.string.relay_add_suggested, relayName(url))).assertDoesNotExist()
        composeRule.onNodeWithTag("relay.add.inbox_warning").performClick()
        composeRule.onNodeWithText(app.getString(R.string.relay_add_both_whitenoise)).assertDoesNotExist()
        val suggestion = composeRule.onNodeWithText(app.getString(R.string.relay_add_suggested, relayName(url)))
        suggestion.assertIsEnabled().performClick()
        suggestion.assertIsNotEnabled()
        composeRule.runOnIdle {
            assertEquals(listOf(url to setOf(AccountRelayRole.Inbox)), submitted)
            busy.value = false
            rejected.value = listOf(url)
        }
        composeRule.onNodeWithText(app.getString(R.string.toast_relay_update_failed)).assertIsDisplayed()
        suggestion.assertIsEnabled().performClick()
        composeRule.runOnIdle { assertEquals(2, submitted.size) }
    }

    /** The warning dialog submits both defaults together, only for Inbox, and can retry the same pair on failure. */
    @Test fun addingBothWhiteNoiseRelaysSubmitsOneInboxRequest() {
        val defaults = MarmotClient.bootstrapRelays
        val busy = mutableStateOf(false)
        val rejected = mutableStateOf(emptyList<String>())
        val failedDetail = "Remove invalid relay URLs first.\nwss://relay.nostr.band"
        val submitted = mutableListOf<List<String>>()
        composeRule.setUiOtherContent(darkTheme = false) {
            AddRelaySheet(
                existing = emptyList(),
                busy = busy.value,
                rejectedUrls = rejected.value,
                suggestedInboxRelays = defaults,
                suggestionError = failedDetail.takeIf { rejected.value.isNotEmpty() },
                onDismiss = {},
                onAdd = { _, _, _ -> error("The recommendation must use the dedicated Inbox action") },
                onAddSuggested = { urls, _ ->
                    submitted += urls
                    busy.value = true
                },
            )
        }
        composeRule.onNodeWithText(app.getString(R.string.relay_add_both_whitenoise)).assertDoesNotExist()
        composeRule.onNodeWithTag("relay.add.inbox_warning").performClick()
        composeRule.onNodeWithText(app.getString(R.string.relay_inbox_suggestion_detail)).assertIsDisplayed()
        defaults.forEach { url ->
            composeRule.onNodeWithText(app.getString(R.string.relay_add_suggested, relayName(url))).assertDoesNotExist()
        }
        val both = composeRule.onNodeWithText(app.getString(R.string.relay_add_both_whitenoise))
        both.assertIsEnabled().performClick()
        both.assertIsNotEnabled()
        composeRule.runOnIdle {
            assertEquals(listOf(defaults), submitted)
            busy.value = false
            rejected.value = defaults
        }
        composeRule.onNodeWithText(failedDetail).assertIsDisplayed()
        both.assertIsEnabled().performClick()
        composeRule.runOnIdle { assertEquals(2, submitted.size) }
    }

    /** Reopening a screen shares its account's gate; switching accounts gets an independent operation state. */
    @Test fun operationGateSurvivesScreenVisitsAndSeparatesAccounts() {
        val appState =
            UiOtherFixtures.appState(app, "one", draftStore = DraftStore.forContext(app))
        assertSame(appState.relayOperationState("one"), appState.relayOperationState("one"))
        assertNotSame(appState.relayOperationState("one"), appState.relayOperationState("two"))
    }

    /** The row for [url] carries exactly [summary] under its title. */
    private fun assertSummary(
        url: String,
        summary: String,
    ) {
        composeRule.onNode(hasTestTag("relays.row.$url") and hasText(summary)).performScrollTo().assertExists()
    }

    /** Renders the list content with counting callbacks. */
    private fun render(
        lists: AccountRelayListsFfi?,
        refresh: RelayListRefresh = RelayListRefresh.Idle,
        busy: Boolean = false,
    ) {
        composeRule.setUiOtherContent(darkTheme = false) {
            RelaysContent(
                state = RelaysUiState(lists = lists, refresh = refresh, busy = busy),
                onBack = {},
                onOpenRelay = { opened = it },
                onAdd = { adds++ },
                onRefresh = { refreshes++ },
                onRestore = { restores++ },
            )
        }
    }

    private companion object {
        const val A = "wss://a.example.com"
        const val B = "wss://b.example.com"
        const val C = "wss://c.example.com"
        const val POST = "wss://post.example.com"
        const val INBOX = "wss://inbox.example.com"
        const val LEGACY = "ws://legacy.example.com"
        const val ONION_HOST = "duckduckgogg42xjoc72x3sjasowoarfbgcmvfimaftt6twagswzczad.onion"
        const val ONION = "ws://$ONION_HOST"
        const val DECEPTIVE = "ws://$ONION_HOST.example"
        const val UNUSABLE = "wss://relay.example.com:7777"
    }
}

/** One account relay-list projection with the given lists; missing kinds mark it incomplete. */
internal fun relayLists(
    nip65: List<String>,
    inbox: List<String>,
    missing: List<MissingRelayListKindFfi> = emptyList(),
    defaults: List<String> = emptyList(),
): AccountRelayListsFfi =
    AccountRelayListsFfi(
        complete = missing.isEmpty(),
        missing = missing,
        defaultRelays = defaults,
        bootstrapRelays = emptyList(),
        nip65 = RelayListFfi(kind = 10_002uL, relays = nip65),
        inbox = RelayListFfi(kind = 10_050uL, relays = inbox),
    )
