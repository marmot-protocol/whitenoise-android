package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountRelayListsFfi
import dev.ipf.marmotkit.AccountSetupDestinationFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MissingRelayListKindFfi
import dev.ipf.marmotkit.RelayEndpointClassificationFfi
import dev.ipf.marmotkit.RelayEndpointPolicyFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.DirectNetworkPolicyRule
import dev.ipf.whitenoise.android.core.MarmotClient
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.refreshAccountRelayLists
import dev.ipf.whitenoise.android.state.relayListRefreshBatches
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.navigation.CHATS_ROOT
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail
import dev.ipf.whitenoise.android.ui.navigation.ShellNavDisplay
import dev.ipf.whitenoise.android.ui.navigation.ShellRoute
import dev.ipf.whitenoise.android.ui.navigation.ShellSectionMotion
import dev.ipf.whitenoise.android.ui.onboarding.rememberDirectoryDraft
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.lang.reflect.Proxy

/**
 * Refresh published lists reads the account’s relay lists from relays without writing new lists (#3818).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h1600dp-mdpi")
class RelaysScreenRefreshTest {
    @get:Rule
    val directNetworkPolicyRule = DirectNetworkPolicyRule()

    @get:Rule
    val compose = createComposeRule()
    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val fetches = mutableListOf<Pair<String, List<String>>>()

    /** MDK's saved selected-relays-only choice for the account; null makes the read fail. */
    private var savedSelectedRelaysOnly: Boolean? = false
    private var failDirectoryRead = false
    private var attemptedAccount: String? = null
    private val publishing = app.getString(R.string.relay_list_publishing)
    private val noFetch: () -> AccountRelayListsFfi = { error("Opening the relay pages does not fetch from relays") }

    /** A runtime replacement before submission must not opt the same person back into indexer lookups. */
    @Test fun directoryRestrictionSurvivesRuntimeChange() {
        val state = relayAppState(native({ error("No account lookup expected") }, noFetch))
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                rememberDirectoryDraft(state, state.firstRunChats.directoryRestricted).Action(true)
            }
        }
        val action = compose.onNodeWithTag("setup-directory")
        action.performClick()
        compose.onNode(isToggleable()).assertIsOff().performClick()
        compose.onNodeWithText(app.getString(R.string.save)).performClick()
        compose.waitForIdle()
        compose.runOnIdle {
            state.javaClass
                .getDeclaredMethod("setRuntimeGeneration", Int::class.javaPrimitiveType)
                .apply { isAccessible = true }
                .invoke(state, state.runtimeGeneration + 1)
        }
        restoration.emulateSavedInstanceStateRestore()
        action.performClick()
        compose.onNode(isToggleable()).assertIsOn()
    }

    /** After setup, a failed read must be retried before the account can explicitly allow directories again. */
    @Test fun retryAndWidenFromAccountSettings() {
        savedSelectedRelaysOnly = null
        val state = relayAppState(native({ relayLists(nip65 = listOf(POST), inbox = listOf(INBOX)) }, noFetch))
        compose.setContent {
            WhiteNoiseTheme(darkTheme = false) { AccountDirectoryAction(state, ACCOUNT_REF, true) }
        }
        compose.waitForIdle()
        savedSelectedRelaysOnly = true
        compose.onNodeWithText(app.getString(R.string.setup_directory_retry)).performClick()
        awaitTag("setup-directory")
        compose.onNodeWithTag("setup-directory").performClick()
        compose.onNode(isToggleable()).assertIsOn().performClick()
        compose.onNodeWithText(app.getString(R.string.save)).performClick()
        awaitCondition { savedSelectedRelaysOnly == false }
        compose.onNodeWithText(app.getString(R.string.setup_directory)).assertIsEnabled()
        assertTrue(fetches.isEmpty())
    }

    /** A failed read after a successful save should offer Retry without reporting a failed write. */
    @Test fun readBackFailureKeepsSavedRestriction() {
        val state = relayAppState(native({ relayLists(nip65 = listOf(POST), inbox = listOf(INBOX)) }, noFetch))
        compose.setContent {
            WhiteNoiseTheme(darkTheme = false) { AccountDirectoryAction(state, ACCOUNT_REF, true) }
        }
        awaitTag("setup-directory")
        compose.onNodeWithTag("setup-directory").performClick()
        compose.onNode(isToggleable()).assertIsOff().performClick()
        failDirectoryRead = true
        compose.onNodeWithText(app.getString(R.string.save)).performClick()
        awaitCondition { savedSelectedRelaysOnly == true }
        compose.onNodeWithText(app.getString(R.string.setup_directory_retry)).assertIsEnabled()
        assertNull(state.toast)
    }

    /** Leaving settings while the account is busy must not cancel a confirmed restriction. */
    @Test fun savingRestrictionOutlivesRelaySettings() = closeDuringDirectorySave(failWrite = false)

    /** The setter checks that a waiting save still addresses the original account after a switch. */
    @Test fun queuedRestrictionStaysWithItsAccount() = closeDuringDirectorySave(failWrite = false, switch = true)

    /** If the native setter fails after navigation, show the existing account-level error. */
    @Test fun failedRestrictionAfterLeavingSettingsIsVisible() = closeDuringDirectorySave(failWrite = true)

    /** Wait for an actual failed setter call before checking that the next account receives no error. */
    @Test fun failedRestrictionStaysWithItsAccount() = closeDuringDirectorySave(failWrite = true, switch = true)

    /** A sign-out invalidates the queued write without reporting a native failure. */
    @Test fun signingOutStopsQueuedRestriction() = closeDuringDirectorySave(failWrite = false, signOut = true)

    /** Hold the account lock before Save and release it only after the settings action leaves composition. */
    private fun closeDuringDirectorySave(
        failWrite: Boolean,
        switch: Boolean = false,
        signOut: Boolean = false,
    ) {
        val state = relayAppState(native({ relayLists(nip65 = listOf(POST), inbox = listOf(INBOX)) }, noFetch), switch)
        val visible = mutableStateOf(true)
        compose.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                if (visible.value) AccountDirectoryAction(state, ACCOUNT_REF, true)
            }
        }
        awaitTag("setup-directory")
        compose.onNodeWithTag("setup-directory").performClick()
        compose.onNode(isToggleable()).assertIsOff().performClick()
        val release = CompletableDeferred<Unit>()
        // Enter the uncontended account lock inline on Main.immediate and drain it after Save.
        compose.runOnIdle {
            state.launchMutation { state.withAccountLifetime { release.await() } }
        }
        try {
            if (failWrite) savedSelectedRelaysOnly = null
            compose.onNodeWithText(app.getString(R.string.save)).performClick()
            compose.runOnIdle {
                visible.value = false
                if (switch) state.switchMediaSessionForTest(OTHER)
                if (signOut) state.signOutInProgress = true
            }
            compose.waitForIdle()
        } finally {
            release.complete(Unit)
        }
        val drained = CompletableDeferred<Unit>()
        state.launchMutation { state.withAccountLifetime { drained.complete(Unit) } }
        awaitCondition { drained.isCompleted }
        compose.waitForIdle()
        assertEquals(if (signOut) null else ACCOUNT_REF, attemptedAccount)
        assertEquals(if (failWrite) null else !signOut, savedSelectedRelaysOnly)
        val error = AppText.Resource(R.string.toast_relay_update_failed)
        assertEquals(if (failWrite && !switch) error else null, state.toast?.title)
    }

    /** The list row of the relay at [url]. */
    private fun row(url: String) = "relays.row.$url"

    /** Opens the relay at [url] from the list. */
    private fun openRelay(url: String) {
        awaitTag(row(url))
        compose
            .onNodeWithTag(row(url))
            .performScrollTo()
            .assertIsEnabled()
            .performClick()
        awaitTag("relay.details.roles")
    }

    /** Back from a relay finds the list drawn and its rows open while that relay's removal is still publishing. */
    @Test fun listAndOtherRelaysStayUsableDuringARemoval() {
        val setter = HeldRelaySetter()
        var stored = relayLists(nip65 = listOf(POST), inbox = listOf(INBOX, POST))
        val stack = mutableStateOf(relaysStack)
        showShellSettings(relayAppState(native({ stored }, noFetch, setter)), stack)
        openRelay(INBOX)
        compose.onNodeWithText(app.getString(R.string.remove_relay)).performScrollTo().performClick()
        awaitTag("confirmation.confirm")
        compose.onNodeWithTag("confirmation.confirm").performClick()
        awaitCondition { setter.writes.size == 1 }
        openRelay(POST)
        compose.onNodeWithText(POST).assertExists()
        compose.runOnIdle { stack.value = emptyList() }
        awaitTag(CHATS)
        compose.runOnIdle { stack.value = relaysStack }
        awaitTag(row(POST))
        compose.onNodeWithTag(row(INBOX)).assertDoesNotExist()
        compose.onNodeWithTag(row(POST)).performScrollTo().assertIsEnabled()
        assertEquals(listOf("inbox" to listOf(POST)), setter.writes)
        stored = relayLists(nip65 = listOf(POST), inbox = listOf(POST))
        compose.runOnIdle { setter.release(Result.success(stored)) }
        awaitCondition { compose.onAllNodesWithText(publishing).fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag(row(INBOX)).assertDoesNotExist()
    }

    /** Two quick switches both show their wanted state, publish in tap order, and a failure returns only its own. */
    @Test fun quickSwitchesQueueAndAFailureRestoresOnlyItsOwn() {
        val setter = HeldRelaySetter()
        var stored = relayLists(nip65 = listOf(POST, INBOX), inbox = listOf(INBOX, POST))
        showShellSettings(relayAppState(native({ stored }, noFetch, setter)), mutableStateOf(relaysStack))
        openRelay(INBOX)
        val profile = compose.onNodeWithText(app.getString(R.string.profile))
        val inbox = compose.onNodeWithText(app.getString(R.string.relay_role_inbox))
        profile.performScrollTo().assertIsOn().performClick()
        awaitCondition { setter.writes.size == 1 }
        profile.assertIsOff()
        inbox.assertIsOn().assertIsEnabled().performClick()
        inbox.assertIsOff()
        compose.onAllNodesWithText(publishing).assertCountEquals(2)
        assertEquals(listOf("nip65" to listOf(POST)), setter.writes)
        compose.runOnIdle { setter.release(Result.failure(IllegalStateException("relay refused"))) }
        awaitCondition { setter.writes.size == 2 }
        profile.assertIsOn()
        inbox.assertIsOff()
        compose.onAllNodesWithText(publishing).assertCountEquals(1)
        assertEquals("inbox" to listOf(POST), setter.writes.last())
        stored = relayLists(nip65 = listOf(POST, INBOX), inbox = listOf(POST))
        compose.runOnIdle { setter.release(Result.success(stored)) }
        awaitCondition { compose.onAllNodesWithText(publishing).fetchSemanticsNodes().isEmpty() }
        profile.assertIsOn()
        inbox.assertIsOff()
    }

    /** A switch, sign-out or wipe drops the kept lists, even when the same account label comes back. */
    @Test fun keptListsEndWithTheAccountSession() {
        val appState = relayAppState(native({ error("No read expected") }, noFetch))
        val lists = relayLists(nip65 = listOf(POST), inbox = listOf(INBOX))

        /** Loads the attached session's lists, detaches it and expects an empty session after the return. */
        fun assertDroppedBy(
            detach: () -> Unit,
            attach: () -> Unit,
        ) {
            val kept = appState.relayListSession()
            kept.confirmed = lists
            assertTrue(appState.ownsRelayLists(kept))
            detach()
            assertFalse(appState.ownsRelayLists(kept))
            assertNull(appState.relayListSession().confirmed)
            attach()
            assertFalse(appState.ownsRelayLists(kept))
            assertNull(appState.relayListSession().confirmed)
        }
        val handoff = appState.accountSession.handoff
        assertDroppedBy({ handoff.beginRequest("other-relays-account") }, { handoff.beginRequest(ACCOUNT_REF) })
        assertDroppedBy({ appState.signOutInProgress = true }, { appState.signOutInProgress = false })
        assertDroppedBy({ appState.wipeInProgress = true }, { appState.wipeInProgress = false })
    }

    /** An account switch that fails leaves the open page working: its next tap reloads the lists for this account. */
    @Test fun openPageRecoversAfterAFailedAccountSwitch() {
        var reads = 0
        val lists = relayLists(nip65 = listOf(POST), inbox = listOf(INBOX))
        val appState = relayAppState(native({ lists.also { reads++ } }, { lists }))
        compose.setContent { WhiteNoiseTheme(darkTheme = false) { RelaysScreen(appState = appState, onBack = {}) } }
        awaitTag(row(POST))
        val handoff = appState.accountSession.handoff
        compose.runOnIdle { handoff.finishRequest(handoff.beginRequest("other-relays-account")) }
        val before = reads
        compose.onNodeWithTag(REFRESH).performClick()
        awaitCondition { reads > before }
        awaitTag(row(POST))
        compose.onNodeWithTag(REFRESH).performClick()
        awaitCondition { fetches.size == 1 }
    }

    /** Refresh finds an Inbox list the device had never seen. */
    @Test fun refreshFindsAnInboxListPublishedElsewhere() {
        show { relayLists(nip65 = listOf(POST), inbox = listOf(INBOX)) }
        awaitTag(REFRESH)
        compose.onNodeWithTag(PUBLISH).assertDoesNotExist()
        compose.onNodeWithTag(REFRESH).performClick()
        awaitCondition {
            compose.onAllNodesWithText(app.getString(R.string.relay_list_published)).fetchSemanticsNodes().size == 2
        }
        compose.onNodeWithTag(PUBLISH).assertDoesNotExist()
        compose.onAllNodesWithText(app.getString(R.string.relay_list_published)).assertCountEquals(2)
        assertEquals(listOf(ACCOUNT_ID to MarmotClient.discoveryRelays + POST), fetches)
    }

    /** A failed fetch keeps the cached status and says so, and Retry fetches from the relays again. */
    @Test fun failedRefreshKeepsTheLastKnownStatusAndRetryFetchesAgain() {
        show { error("relays did not answer") }
        awaitTag(REFRESH)
        compose.onNodeWithTag(PUBLISH).assertDoesNotExist()
        compose.onNodeWithTag(REFRESH).performClick()
        awaitTag(RETRY)
        compose.onNodeWithText(app.getString(R.string.relay_list_refresh_failed)).assertExists()
        compose.onNodeWithText(app.getString(R.string.relay_list_missing)).assertExists()
        compose.onNodeWithTag(RETRY).performClick()
        awaitCondition { fetches.size == 2 }
    }

    /** An empty lookup keeps Inbox unverified and offers no automatic publication. */
    @Test fun refreshWithoutAnInboxRecordNeverOffersPublication() {
        show { relayLists(nip65 = listOf(POST), inbox = emptyList(), missing = listOf(MissingRelayListKindFfi.INBOX)) }
        awaitTag(REFRESH)
        compose.onNodeWithTag(REFRESH).performClick()
        awaitCondition { fetches.size == 1 }
        awaitTag(REFRESH)
        compose.onNodeWithTag(REFRESH).assertIsEnabled()
        compose.onNodeWithText(app.getString(R.string.relay_list_missing)).assertExists()
        compose.onNodeWithTag(PUBLISH).assertDoesNotExist()
    }

    /**
     * Adding to an Inbox list this device has not seen reads the published lists first. When the read finds none,
     * nothing is published until the person confirms a new list, and Cancel publishes nothing (#3818).
     */
    @Test fun addingToAListNoReadFindsWaitsForConfirmation() {
        val setter = HeldRelaySetter()
        val missing = listOf(MissingRelayListKindFfi.INBOX)
        // An address literal passes the host check without a resolver, and already posting it leaves only Inbox.
        val cached = relayLists(nip65 = listOf(ADDRESS), inbox = emptyList(), missing = missing)
        val appState = relayAppState(native({ cached }, { cached }, setter))
        compose.setContent { WhiteNoiseTheme(darkTheme = false) { RelaysScreen(appState = appState, onBack = {}) } }
        awaitTag(row(ADDRESS))
        compose.onNodeWithText(app.getString(R.string.add_relay)).performScrollTo().performClick()
        awaitTag(ADD_URL)
        compose.onNodeWithTag(ADD_URL).performTextInput(ADDRESS)
        compose.onNodeWithTag(ADD_SUBMIT).performClick()
        awaitTag(CANCEL)
        assertEquals(1, fetches.size)
        compose.onNodeWithTag(CANCEL).performClick()
        awaitCondition { compose.onAllNodesWithTag(CANCEL).fetchSemanticsNodes().isEmpty() }
        assertEquals(emptyList<Pair<String, List<String>>>(), setter.writes)
        compose.onNodeWithTag(ADD_SUBMIT).performClick()
        awaitTag(CONFIRM)
        compose.onNodeWithTag(CONFIRM).performClick()
        awaitCondition { setter.writes.isNotEmpty() }
        assertEquals(listOf("inbox" to listOf(ADDRESS)), setter.writes)
        assertEquals(2, fetches.size)
        compose.runOnIdle {
            setter.release(Result.success(relayLists(nip65 = listOf(ADDRESS), inbox = listOf(ADDRESS))))
        }
    }

    /** More relays than MarmotKit takes in one fetch are asked in batches, and the last batch's status is shown. */
    @Test fun refreshAsksMoreThanSixteenRelaysInBatches() {
        val cached = (1..10).map { "wss://write$it.example.com" }
        show(cachedNip65 = cached) { relayLists(nip65 = cached, inbox = listOf(INBOX)) }
        awaitTag(REFRESH)
        compose.onNodeWithTag(PUBLISH).assertDoesNotExist()
        compose.onNodeWithTag(REFRESH).performClick()
        awaitCondition {
            compose.onAllNodesWithText(app.getString(R.string.relay_list_published)).fetchSemanticsNodes().size == 2
        }
        compose.onNodeWithTag(PUBLISH).assertDoesNotExist()
        val asked = MarmotClient.discoveryRelays + cached
        assertEquals(listOf(asked.take(BATCH), asked.drop(BATCH)), fetches.map { it.second })
    }

    /**
     * An account restricted to its selected relays, or whose choice MDK cannot read, is looked up only on White Noise
     * relays and its own NIP-65 relays, never on the public indexers.
     */
    @Test fun restrictedAccountRefreshSkipsThePublicIndexers() {
        for (saved in listOf(true, null)) {
            savedSelectedRelaysOnly = saved
            fetches.clear()
            val cached = relayLists(nip65 = listOf(POST), inbox = listOf(INBOX))
            val appState = relayAppState(native(cached = { cached }, fetched = { cached }))
            runBlocking { appState.refreshAccountRelayLists(ACCOUNT_REF) }
            assertEquals(listOf(ACCOUNT_ID to MarmotClient.bootstrapRelays + POST), fetches)
        }
    }

    /**
     * A batch holds each relay MarmotKit allows once, in its spelling, even one the app's publish check refuses, and
     * leaves out the ones MarmotKit would refuse.
     */
    @Test fun refreshBatchesKeepAllowedRelaysOnceAndSplitAtSixteen() {
        val allowed = (1..BATCH + 1).map { "wss://relay$it.example.com" }
        val classified =
            allowed.map { classification(it) } +
                listOf(
                    classification(" ${allowed.first()} ", normalized = allowed.first()),
                    classification(CUSTOM_PORT),
                    classification(LEGACY, policy = RelayEndpointPolicyFfi.UNSAFE),
                    classification("wss://retired.example.com", policy = RelayEndpointPolicyFfi.RETIRED),
                    classification("not a relay", normalized = null, policy = RelayEndpointPolicyFfi.INVALID),
                )
        assertEquals(
            listOf(allowed.take(BATCH), allowed.drop(BATCH) + CUSTOM_PORT),
            relayListRefreshBatches(classified),
        )
    }

    /**
     * Shows the Relays screen for an account whose cache holds [cachedNip65] and no Inbox list; [fetched] answers each
     * refresh.
     */
    private fun show(
        cachedNip65: List<String> = listOf(POST, LEGACY),
        fetched: () -> AccountRelayListsFfi,
    ) {
        val appState =
            relayAppState(
                native(
                    cached = { relayLists(cachedNip65, emptyList(), listOf(MissingRelayListKindFfi.INBOX)) },
                    fetched = fetched,
                ),
            )
        compose.setContent { WhiteNoiseTheme(darkTheme = false) { RelaysScreen(appState = appState, onBack = {}) } }
    }

    /** Uses the shell's real Settings entry and section motion with deterministic transitions. */
    private fun showShellSettings(
        appState: WhiteNoiseAppState,
        stack: MutableState<List<ShellRoute.Settings>>,
    ) {
        compose.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                ShellNavDisplay(
                    stack = CHATS_ROOT + stack.value,
                    frame = { route, entry ->
                        ShellSectionMotion(route, ACCOUNT_REF, suppressMotion = true, content = entry)
                    },
                ) {
                    if (it is ShellRoute.Settings) {
                        SettingsScreen(
                            appState = appState,
                            onBackToChats = {},
                            onOpenDiagnostics = {},
                            onOpenSupportChat = {},
                            stack = stack.value,
                            onStackChange = { next -> stack.value = next },
                            homeViewport = SettingsHomeViewport.Top,
                            onHomeViewportChange = {},
                            suppressMotion = true,
                        )
                    } else {
                        Box(Modifier.testTag(CHATS))
                    }
                }
            }
        }
    }

    /** A signed-in account whose MarmotKit calls go to [native]. */
    private fun relayAppState(
        native: MarmotInterface,
        secondAccount: Boolean = false,
    ) = WhiteNoiseAppState(
        context = app,
        draftStore = DraftStore.forContext(app),
        accountIdHexResolver = { ACCOUNT_ID },
        accounts =
            buildList {
                add(UiOtherFixtures.account(ACCOUNT_REF, ACCOUNT_ID))
                if (secondAccount) add(UiOtherFixtures.account(OTHER, "b2".repeat(32)))
            },
        activeAccountRef = ACCOUNT_REF,
        initialMarmotRuntime = AppMarmotRuntime("relays-refresh-test", native),
        marmotIoDispatcher = Dispatchers.Unconfined,
    )

    /**
     * A MarmotKit fake whose cache answers [cached], which refuses plaintext relays, and whose
     * relay fetches are recorded and answered by [fetched]. List writes go to [setter].
     */
    private fun native(
        cached: () -> AccountRelayListsFfi,
        fetched: () -> AccountRelayListsFfi,
        setter: HeldRelaySetter? = null,
    ): MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, arguments ->
            val args = arguments.orEmpty()
            when (method.name) {
                "accountRelayLists" -> cached()
                "accountSelectedRelaysOnly" -> {
                    check(!failDirectoryRead)
                    checkNotNull(savedSelectedRelaysOnly) { "unreadable choice" }
                }
                "accountSetupDestinations" -> listOf(AccountSetupDestinationFfi(POST, true, true, false))
                "setAccountSelectedRelaysOnly" -> {
                    attemptedAccount = args[0] as String
                    check(attemptedAccount == ACCOUNT_REF)
                    checkNotNull(savedSelectedRelaysOnly) { "cannot write preference" }
                    savedSelectedRelaysOnly = args[1] as Boolean
                }
                "accountNip65Relays" -> cached().nip65.relays
                "setAccountInboxRelays" -> checkNotNull(setter).hold("inbox", args)
                "setAccountNip65Relays" -> checkNotNull(setter).hold("nip65", args)
                "classifyRelayEndpoints" -> {
                    @Suppress("UNCHECKED_CAST")
                    val endpoints = args[0] as List<String>
                    endpoints.map { classification(it, policy = policyOf(it)) }
                }
                "refreshUserRelayLists" -> {
                    @Suppress("UNCHECKED_CAST")
                    fetches += args[0] as String to args[1] as List<String>
                    fetched()
                }
                "toString" -> "RelaysRefreshFake"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args.firstOrNull()
                else -> error("unexpected native call ${method.name}")
            }
        } as MarmotInterface

    /** Waits for the node tagged [tag] while the mutation scope processes main-looper work. */
    private fun awaitTag(tag: String) {
        awaitCondition {
            compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }
    }

    /** Waits for [condition], idling the main looper so work posted back from the mutation scope can finish. */
    private fun awaitCondition(condition: () -> Boolean) =
        compose.waitUntil(WAIT_MILLIS) {
            ShadowLooper.idleMainLooper()
            condition()
        }

    /** MarmotKit's verdict on [endpoint], which it spells as [normalized]. */
    private fun classification(
        endpoint: String,
        normalized: String? = endpoint,
        policy: RelayEndpointPolicyFfi = RelayEndpointPolicyFfi.ALLOWED,
    ) = RelayEndpointClassificationFfi(endpoint, normalized, policy)

    private companion object {
        val relaysStack = listOf(ShellRoute.Settings(null), ShellRoute.Settings(SettingsDetail.Relays))
        const val OTHER = "other-relays-account"
        const val ACCOUNT_REF = "relays-account"
        val ACCOUNT_ID = "a1".repeat(32)
        const val POST = "wss://post.example.com"
        const val INBOX = "wss://inbox.example.com"
        const val ADDRESS = "wss://1.1.1.1"
        const val CUSTOM_PORT = "wss://relay.example.com:7777"
        const val LEGACY = "ws://legacy.example.com"
        const val BATCH = 16

        /** The fake's verdict: plaintext relays are refused, everything else is allowed. */
        fun policyOf(url: String) =
            when {
                url.startsWith("ws://") -> RelayEndpointPolicyFfi.UNSAFE
                else -> RelayEndpointPolicyFfi.ALLOWED
            }

        const val CHATS = "relays.test.chats"
        const val PUBLISH = "relay.publication.publish"
        const val REFRESH = "relay.publication.refresh"
        const val RETRY = "relay.publication.retry"
        const val ADD_URL = "relay.add.url"
        const val ADD_SUBMIT = "relay.add.submit"
        const val CONFIRM = "confirmation.confirm"
        const val CANCEL = "confirmation.cancel"
        const val WAIT_MILLIS = 5_000L
    }
}
