package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountRelayListsFfi
import dev.ipf.marmotkit.AccountSetupDestinationFfi
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.RelayEndpointClassificationFfi
import dev.ipf.marmotkit.RelayEndpointPolicyFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.DirectNetworkPolicyRule
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.DestructiveAccountWipeRuntimeState
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.prepareDestructiveAccountWipeRuntimeState
import dev.ipf.whitenoise.android.state.reconcileCachedAccountsAfterSignOut
import dev.ipf.whitenoise.android.state.restoreFailedDestructiveAccountWipeRuntimeState
import dev.ipf.whitenoise.android.state.retireDeviceUnlinkedNotice
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.lang.reflect.Proxy

/**
 * Role changes accepted for an account keep publishing after a switch to another one, and show nothing there (#5941).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h1600dp-mdpi")
class RelaysScreenAccountSwitchTest {
    @get:Rule
    val directNetworkPolicyRule = DirectNetworkPolicyRule()

    @get:Rule
    val compose = createComposeRule()
    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val publishing = app.getString(R.string.relay_list_publishing)

    private val restrictions = mutableListOf<Pair<String, Boolean>>()

    /** Wiping a different profile advances the generation, but leaves the saving account and runtime intact. */
    @Test fun directorySaveWaitsForAnotherProfilesWipe() {
        queuedDirectorySave(
            begin = {
                switchTo(OTHER_REF)
                wipeInProgress = true
            },
            finish = {
                wipeAccountInView()
                replaceAccounts(accounts.filterNot { it.label == OTHER_REF })
                wipeInProgress = false
            },
        )
        assertEquals(listOf(ACCOUNT_REF to true), restrictions)
    }

    /** A failed wipe restores the account and permits its pending restriction. */
    @Test fun directorySaveResumesAfterFailedWipe() {
        queuedDirectorySave(
            begin = { wipeInProgress = true },
            finish = {
                wipeAccountInView(restored = ACCOUNT_REF)
                wipeInProgress = false
            },
        )
        assertEquals(listOf(ACCOUNT_REF to true), restrictions)
    }

    /** Once sign-out finishes, the surviving local copy is no longer authorized to save. */
    @Test fun signingOutStopsQueuedRestriction() {
        queuedDirectorySave(
            begin = { signOutInProgress = true },
            finish = {
                replaceAccounts(accounts.map { if (it.label == ACCOUNT_REF) it.copy(signedOut = true) else it })
                signOutInProgress = false
            },
        )
        assertTrue(restrictions.isEmpty())
    }

    /** Even a new copy with the same account label must not receive a wiped copy's edit. */
    @Test fun directorySaveNeverReachesARecreatedProfile() {
        queuedDirectorySave(
            begin = { wipeInProgress = true },
            finish = {
                val before = accounts
                wipeAccountInView()
                replaceAccounts(before.filterNot { it.label == ACCOUNT_REF })
                retireDeviceUnlinkedNotice(ACCOUNT_REF)
                replaceAccounts(before)
                switchTo(ACCOUNT_REF)
                wipeInProgress = false
            },
        )
        assertTrue(restrictions.isEmpty())
    }

    /** A new native runtime must not receive the previous runtime's save. */
    @Test fun directorySaveNeverReachesAReplacementRuntime() {
        queuedDirectorySave(
            begin = { signOutInProgress = true },
            finish = {
                replaceRuntime(native({ bothLists }, HeldRelaySetter()))
                signOutInProgress = false
            },
        )
        assertTrue(restrictions.isEmpty())
    }

    /** Start teardown after Save queues, then finish it under the same lock the save must release to wait. */
    private fun queuedDirectorySave(
        begin: WhiteNoiseAppState.() -> Unit,
        finish: WhiteNoiseAppState.() -> Unit,
    ) {
        val state = relayAppState(native({ bothLists }, HeldRelaySetter()))
        val visible = mutableStateOf(true)
        compose.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                if (visible.value) AccountDirectoryAction(state, ACCOUNT_REF, true)
            }
        }
        awaitTag("setup-directory")
        compose.onNodeWithTag("setup-directory").performClick()
        compose.onNode(isToggleable()).performClick()
        val release = CompletableDeferred<Unit>()
        compose.runOnIdle {
            state.launchMutation { state.withAccountLifetime { release.await() } }
        }
        val finished = CompletableDeferred<Unit>()
        try {
            compose.onNodeWithText(app.getString(R.string.save)).performClick()
            compose.runOnIdle {
                visible.value = false
                state.begin()
                state.launchMutation {
                    state.withAccountLifetime {
                        state.finish()
                        finished.complete(Unit)
                    }
                }
            }
            compose.waitForIdle()
            assertTrue(restrictions.isEmpty())
        } finally {
            release.complete(Unit)
        }
        awaitCondition { finished.isCompleted }
        Snapshot.sendApplyNotifications()
        awaitCondition { !state.relayOperationState(ACCOUNT_REF).busy }
        compose.waitForIdle()
        assertNull(state.toast)
    }

    /** The list row of the relay at [url]. */
    private fun row(url: String) = "relays.row.$url"

    /**
     * Remove relay publishes one change per list. An account switch during the first still publishes the second, and
     * the account now shown gets no notice and no change to its lists.
     */
    @Test fun removalFinishesOnBothListsAfterAnAccountSwitch() {
        val setter = HeldRelaySetter()
        var stored = bothLists
        val appState = relayAppState(native({ stored }, setter))
        val opened = mutableStateOf<String?>(INBOX)
        showRelays(appState, opened)
        removeOpenRelay()
        awaitCondition { setter.writes.size == 1 }
        compose.runOnIdle { appState.switchTo(OTHER_REF) }
        awaitCondition { appState.relayListSession().confirmed != null }
        val shown = appState.relayListSession().confirmed
        stored = relayLists(nip65 = listOf(POST), inbox = listOf(INBOX, POST))
        compose.runOnIdle { setter.release(Result.success(stored)) }
        awaitCondition { setter.writes.size == 2 }
        stored = relayLists(nip65 = listOf(POST), inbox = listOf(POST))
        compose.runOnIdle { setter.release(Result.success(stored)) }
        awaitCondition { !appState.relayOperationState(ACCOUNT_REF).busy }
        assertEquals(listOf("nip65" to listOf(POST), "inbox" to listOf(POST)), setter.writes)
        assertEquals(setOf(ACCOUNT_REF), setter.accounts)
        assertSame(shown, appState.relayListSession().confirmed)
        assertNull(appState.toast)
        assertNull(appState.transientNotice)
    }

    /** A switch queued behind another survives an account switch, even when the first fails, and nothing is shown. */
    @Test fun secondQueuedSwitchSurvivesAnAccountSwitch() {
        val setter = HeldRelaySetter()
        val appState = relayAppState(native({ bothLists }, setter))
        val feedback = mutableListOf<AppText>()
        val profile = RelayRoleEdit(AccountRelayRole.Profile, INBOX, present = false)
        assertTrue(appState.queueEdits(profile) { feedback += it })
        assertTrue(appState.queueEdits(profile.copy(role = AccountRelayRole.Inbox)) { feedback += it })
        awaitCondition { setter.writes.size == 1 }
        appState.switchTo(OTHER_REF)
        setter.release(Result.failure(IllegalStateException("relay refused")))
        awaitCondition { setter.writes.size == 2 }
        setter.release(Result.failure(IllegalStateException("relay refused")))
        awaitCondition { !appState.relayOperationState(ACCOUNT_REF).busy }
        assertEquals(listOf("nip65" to listOf(POST), "inbox" to listOf(POST)), setter.writes)
        assertEquals(emptyList<AppText>(), feedback)
        assertNull(appState.toast)
    }

    /** Waiting changes end with a sign-out or wipe of their account, whether it finished already or still runs. */
    @Test fun signOutAndWipeOfTheAccountDropWaitingChanges() {
        val signedOut = listOf(UiOtherFixtures.account(ACCOUNT_REF, ACCOUNT_ID).copy(signedOut = true))
        val endings: List<Pair<List<AccountSummaryFfi>, WhiteNoiseAppState.(Boolean) -> Unit>> =
            listOf(
                signedOut to { running -> signOutInProgress = running },
                emptyList<AccountSummaryFfi>() to { running -> wipeInProgress = running },
            )
        endings.forEach { (left, mark) ->
            for (finishedFirst in listOf(true, false)) {
                val setter = HeldRelaySetter()
                val appState = relayAppState(native({ bothLists }, setter))
                assertTrue(appState.queueEdits(*removal))
                awaitCondition { setter.writes.size == 1 }
                appState.mark(true)
                if (finishedFirst) {
                    appState.replaceAccounts(left)
                    appState.mark(false)
                }
                setter.release(Result.success(bothLists))
                ShadowLooper.idleMainLooper()
                appState.replaceAccounts(left)
                appState.mark(false)
                Snapshot.sendApplyNotifications()
                awaitCondition { !appState.relayOperationState(ACCOUNT_REF).busy }
                assertEquals(1, setter.writes.size)
            }
        }
    }

    /** Signing out of the account switched to delays the first account's waiting change and does not drop it. */
    @Test fun signOutOfAnotherAccountOnlyDelaysWaitingChanges() {
        val setter = HeldRelaySetter()
        val appState = relayAppState(native({ bothLists }, setter))
        assertTrue(appState.queueEdits(*removal))
        awaitCondition { setter.writes.size == 1 }
        appState.switchTo(OTHER_REF)
        appState.signOutInProgress = true
        setter.release(Result.success(bothLists))
        ShadowLooper.idleMainLooper()
        assertEquals(1, setter.writes.size)
        appState.signOutInProgress = false
        Snapshot.sendApplyNotifications()
        awaitCondition { setter.writes.size == 2 }
        setter.release(Result.success(bothLists))
        awaitCondition { !appState.relayOperationState(ACCOUNT_REF).busy }
    }

    /** Wiping the account switched to advances the runtime generation and still leaves the first account's change. */
    @Test fun wipeOfAnotherAccountKeepsWaitingChanges() {
        val setter = HeldRelaySetter()
        val appState = relayAppState(native({ bothLists }, setter))
        assertTrue(appState.queueEdits(*removal))
        awaitCondition { setter.writes.size == 1 }
        appState.switchTo(OTHER_REF)
        appState.wipeInProgress = true
        appState.wipeAccountInView()
        appState.replaceAccounts(listOf(UiOtherFixtures.account(ACCOUNT_REF, ACCOUNT_ID)))
        appState.wipeInProgress = false
        assertEquals(1, appState.runtimeGeneration)
        setter.assertRemovalFinishes(appState)
    }

    /** A wipe of the changes' own account that fails leaves it signed in, so its waiting change still publishes. */
    @Test fun failedWipeOfTheAccountKeepsWaitingChanges() {
        val setter = HeldRelaySetter()
        val appState = relayAppState(native({ bothLists }, setter))
        assertTrue(appState.queueEdits(*removal))
        awaitCondition { setter.writes.size == 1 }
        appState.wipeInProgress = true
        appState.wipeAccountInView(restored = ACCOUNT_REF)
        appState.retireDeviceUnlinkedNotice(ACCOUNT_REF)
        appState.wipeInProgress = false
        assertEquals(2, appState.runtimeGeneration)
        setter.assertRemovalFinishes(appState)
    }

    /**
     * A wiped account that is signed in again while the first write is still out has the same name and runtime, but
     * is a new copy. The change that waited for the wiped copy must not reach it.
     */
    @Test fun signingInAgainAfterAWipeDoesNotRevivePendingChanges() {
        val setter = HeldRelaySetter()
        val appState = relayAppState(native({ bothLists }, setter))
        val signedIn = appState.accounts
        assertTrue(appState.queueEdits(*removal))
        awaitCondition { setter.writes.size == 1 }
        appState.wipeInProgress = true
        appState.wipeAccountInView()
        appState.replaceAccounts(signedIn.filterNot { it.label == ACCOUNT_REF })
        appState.retireDeviceUnlinkedNotice(ACCOUNT_REF)
        appState.wipeInProgress = false
        appState.replaceAccounts(signedIn)
        appState.switchTo(ACCOUNT_REF)
        setter.release(Result.success(bothLists))
        awaitCondition { !appState.relayOperationState(ACCOUNT_REF).busy || setter.writes.size == 2 }
        assertEquals(listOf("nip65" to listOf(POST)), setter.writes)
    }

    /** Signing out keeps the saved account's copy, so signing in to it again before the change's turn publishes it. */
    @Test fun signingInAgainAfterASignOutKeepsWaitingChanges() {
        val setter = HeldRelaySetter()
        val appState = relayAppState(native({ bothLists }, setter))
        val signedIn = appState.accounts
        assertTrue(appState.queueEdits(*removal))
        awaitCondition { setter.writes.size == 1 }
        appState.signOutInProgress = true
        appState.replaceAccounts(reconcileCachedAccountsAfterSignOut(signedIn, ACCOUNT_REF))
        assertTrue(appState.accounts.single { it.label == ACCOUNT_REF }.signedOut)
        appState.signOutInProgress = false
        appState.replaceAccounts(signedIn)
        appState.switchTo(ACCOUNT_REF)
        setter.assertRemovalFinishes(appState)
    }

    /** Changes accepted for one runtime never publish through its replacement, which takes none while they end. */
    @Test fun aReplacedRuntimeEndsWaitingChanges() {
        val setter = HeldRelaySetter()
        val replacement = HeldRelaySetter()
        val appState = relayAppState(native({ bothLists }, setter))
        assertTrue(appState.queueEdits(*removal))
        awaitCondition { setter.writes.size == 1 }
        appState.replaceRuntime(native({ bothLists }, replacement))
        val accepted = appState.queueEdits(*removal)
        setter.release(Result.success(bothLists))
        awaitCondition { !appState.relayOperationState(ACCOUNT_REF).busy || replacement.writes.isNotEmpty() }
        assertEquals(1, setter.writes.size)
        assertEquals(0, replacement.writes.size)
        assertFalse(accepted)
    }

    /**
     * Returning to the account while its changes still publish shows no outdated lists and starts nothing beside them.
     * The lists load once every change has ended.
     */
    @Test fun returningDuringAPublicationWaitsForItsResult() {
        val setter = HeldRelaySetter()
        var stored = bothLists
        val appState = relayAppState(native({ stored }, setter))
        showRelays(appState, mutableStateOf(INBOX))
        removeOpenRelay()
        awaitCondition { setter.writes.size == 1 }
        compose.runOnIdle { appState.switchTo(OTHER_REF) }
        awaitTag(row(POST))
        compose.runOnIdle { appState.switchTo(ACCOUNT_REF) }
        compose.onNodeWithTag(row(POST)).assertDoesNotExist()
        assertFalse(appState.queueEdits(*removal))
        stored = relayLists(nip65 = listOf(POST), inbox = listOf(INBOX, POST))
        compose.runOnIdle { setter.release(Result.success(stored)) }
        awaitCondition { setter.writes.size == 2 }
        compose.onNodeWithTag(row(POST)).assertDoesNotExist()
        assertNull(appState.relayListSession().confirmed)
        assertFalse(appState.queueEdits(*removal))
        stored = relayLists(nip65 = listOf(POST), inbox = listOf(POST))
        compose.runOnIdle { setter.release(Result.success(stored)) }
        awaitTag(row(POST))
        compose.onNodeWithTag(row(INBOX)).assertDoesNotExist()
        assertEquals(listOf("nip65" to listOf(POST), "inbox" to listOf(POST)), setter.writes)
    }

    /** A reopened relay dialog hears about its own failed change, not about the one its predecessor queued. */
    @Test fun reopenedDialogGetsItsOwnFailure() {
        val setter = HeldRelaySetter()
        val appState = relayAppState(native({ bothLists }, setter))
        val opening = mutableStateOf(1)
        val feedback = mutableListOf<Pair<Int, AppText>>()
        compose.setContent {
            val opened = opening.value
            WhiteNoiseTheme(darkTheme = false) {
                key(opened) {
                    RelaysScreen(
                        appState = appState,
                        onBack = {},
                        onFeedback = { feedback += opened to it.title },
                        selectedUrl = INBOX,
                    )
                }
            }
        }
        awaitTag("relay.details.roles")
        compose.onNodeWithText(app.getString(R.string.profile)).performScrollTo().performClick()
        awaitCondition { setter.writes.size == 1 }
        compose.runOnIdle { opening.value = 2 }
        compose.onNodeWithText(app.getString(R.string.relay_role_inbox)).performScrollTo().performClick()
        compose.onAllNodesWithText(publishing).assertCountEquals(2)
        compose.runOnIdle { setter.release(Result.failure(IllegalStateException("relay refused"))) }
        awaitCondition { setter.writes.size == 2 }
        val failed = AppText.Resource(R.string.toast_relay_update_failed)
        assertEquals(listOf(1 to failed), feedback)
        compose.runOnIdle { setter.release(Result.failure(IllegalStateException("relay refused"))) }
        awaitCondition { !appState.relayOperationState(ACCOUNT_REF).busy }
        assertEquals(listOf(1 to failed, 2 to failed), feedback)
    }

    /** Shows the relay in [opened], or the list while it is null, as the two Settings pages do. */
    private fun showRelays(
        appState: WhiteNoiseAppState,
        opened: MutableState<String?>,
    ) = compose.setContent {
        WhiteNoiseTheme(darkTheme = false) {
            RelaysScreen(
                appState = appState,
                onBack = { opened.value = null },
                selectedUrl = opened.value,
                onOpenRelay = { opened.value = it },
            )
        }
    }

    /** Confirms Remove relay on the open relay page. */
    private fun removeOpenRelay() {
        awaitTag("relay.details.roles")
        compose.onNodeWithText(app.getString(R.string.remove_relay)).performScrollTo().performClick()
        awaitTag("confirmation.confirm")
        compose.onNodeWithTag("confirmation.confirm").performClick()
    }

    /** Queues [edits] on the attached account's loaded lists as its relay page does, passing on each notice's title. */
    private fun WhiteNoiseAppState.queueEdits(
        vararg edits: RelayRoleEdit,
        onFeedback: (AppText) -> Unit = {},
    ): Boolean {
        val session = relayListSession()
        val operations = relayOperationState(activeAccountRef)
        if (!operations.busy) session.confirmed = bothLists
        return AccountRelayEditor(this, activeAccountRef, operations).queue(edits.toList(), session) { previous ->
            val fresh = toast?.takeIf { it !== previous }
            if (ownsRelayLists(session) && fresh != null) onFeedback(fresh.title)
        }
    }

    /** Makes [account] the attached account through a finished switch request. */
    private fun WhiteNoiseAppState.switchTo(account: String) {
        val handoff = accountSession.handoff
        val request = handoff.beginRequest(account)
        switchMediaSessionForTest(account)
        handoff.finishRequest(request)
    }

    /** Sets the account list as a finished sign-out or wipe leaves it. */
    private fun WhiteNoiseAppState.replaceAccounts(accounts: List<AccountSummaryFfi>) {
        WhiteNoiseAppState::class.java
            .getDeclaredMethod("setAccounts", List::class.java)
            .apply { isAccessible = true }
            .invoke(this, accounts)
    }

    /** Runs the runtime steps of a wipe of the account in view. One that fails brings [restored] back. */
    private fun WhiteNoiseAppState.wipeAccountInView(restored: String? = null) {
        val step =
            WhiteNoiseAppState::class.java
                .getDeclaredMethod("applyDestructiveWipeRuntimeState", DestructiveAccountWipeRuntimeState::class.java)
                .apply { isAccessible = true }
        val before = DestructiveAccountWipeRuntimeState(activeAccountRef, null, null, runtimeGeneration)
        val wiped = prepareDestructiveAccountWipeRuntimeState(before)
        step.invoke(this, wiped)
        if (restored != null) step.invoke(this, restoreFailedDestructiveAccountWipeRuntimeState(wiped, restored))
    }

    /** Puts a new MarmotKit runtime backed by [native] in place of the current one. */
    private fun WhiteNoiseAppState.replaceRuntime(native: MarmotInterface) {
        WhiteNoiseAppState::class.java
            .getDeclaredField("marmotRuntime")
            .apply { isAccessible = true }
            .set(this, AppMarmotRuntime("relays-switch-test", native))
    }

    /** Releases the held Profile write and expects the Inbox write to follow for the account that queued both. */
    private fun HeldRelaySetter.assertRemovalFinishes(appState: WhiteNoiseAppState) {
        release(Result.success(bothLists))
        awaitCondition { writes.size == 2 || !appState.relayOperationState(ACCOUNT_REF).busy }
        assertEquals(listOf("nip65" to listOf(POST), "inbox" to listOf(POST)), writes)
        release(Result.success(bothLists))
        awaitCondition { !appState.relayOperationState(ACCOUNT_REF).busy }
        assertEquals(setOf(ACCOUNT_REF), accounts)
    }

    /** Two signed-in accounts, the first attached, whose MarmotKit calls go to [native]. */
    private fun relayAppState(native: MarmotInterface) =
        WhiteNoiseAppState(
            context = app,
            draftStore = DraftStore.forContext(app),
            accountIdHexResolver = { ACCOUNT_ID },
            accounts =
                listOf(
                    UiOtherFixtures.account(ACCOUNT_REF, ACCOUNT_ID),
                    UiOtherFixtures.account(OTHER_REF, "b2".repeat(32)),
                ),
            activeAccountRef = ACCOUNT_REF,
            initialMarmotRuntime = AppMarmotRuntime("relays-switch-test", native),
            marmotIoDispatcher = Dispatchers.Unconfined,
        )

    /** A MarmotKit fake whose cache answers [cached] for every account and which sends list writes to [setter]. */
    private fun native(
        cached: () -> AccountRelayListsFfi,
        setter: HeldRelaySetter,
    ): MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, arguments ->
            val args = arguments.orEmpty()
            when (method.name) {
                "accountRelayLists" -> cached()
                "accountSelectedRelaysOnly" -> restrictions.lastOrNull { it.first == args[0] }?.second ?: false
                "accountSetupDestinations" -> listOf(AccountSetupDestinationFfi(POST, true, true, false))
                "setAccountSelectedRelaysOnly" -> {
                    restrictions += (args[0] as String) to (args[1] as Boolean)
                }
                "accountNip65Relays" -> cached().nip65.relays
                "setAccountInboxRelays" -> setter.hold("inbox", args)
                "setAccountNip65Relays" -> setter.hold("nip65", args)
                "classifyRelayEndpoints" ->
                    (args[0] as List<*>).map {
                        RelayEndpointClassificationFfi(it as String, it, RelayEndpointPolicyFfi.ALLOWED)
                    }
                "toString" -> "RelaysSwitchFake"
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

    private companion object {
        const val ACCOUNT_REF = "relays-account"
        const val OTHER_REF = "other-relays-account"
        val ACCOUNT_ID = "a1".repeat(32)
        const val POST = "wss://post.example.com"
        const val INBOX = "wss://inbox.example.com"
        val bothLists = relayLists(nip65 = listOf(POST, INBOX), inbox = listOf(INBOX, POST))
        val removal = AccountRelayRole.entries.map { RelayRoleEdit(it, INBOX, present = false) }.toTypedArray()
        const val WAIT_MILLIS = 5_000L
    }
}
