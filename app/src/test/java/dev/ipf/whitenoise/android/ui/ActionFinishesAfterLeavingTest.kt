package dev.ipf.whitenoise.android.ui

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountRelayWarningFfi
import dev.ipf.marmotkit.AuditDeliveryStatusV5Ffi
import dev.ipf.marmotkit.CompromiseWarningItemFfi
import dev.ipf.marmotkit.CompromiseWarningReasonFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.PeerPqKeyAlertSourceFfi
import dev.ipf.marmotkit.ReInitSuccessorStatusFfi
import dev.ipf.marmotkit.RelayEndpointClassificationFfi
import dev.ipf.marmotkit.RelayEndpointPolicyFfi
import dev.ipf.marmotkit.RelayWarningKindFfi
import dev.ipf.marmotkit.UsageDiagnosticsDecisionFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.PeerKeyDecision
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.observedPeerKey
import dev.ipf.whitenoise.android.state.resetSharedSignInAlertsForTest
import dev.ipf.whitenoise.android.state.signInAlerts
import dev.ipf.whitenoise.android.ui.common.PeerKeyWarningState
import dev.ipf.whitenoise.android.ui.common.rememberPeerKeyWarning
import dev.ipf.whitenoise.android.ui.conversation.composer.TerminalGroupComposerNotice
import dev.ipf.whitenoise.android.ui.devices.COMPROMISE_CARD_HIDE_TAG
import dev.ipf.whitenoise.android.ui.devices.SignInAlertChatListNotice
import dev.ipf.whitenoise.android.ui.settings.DiagnosticsImprovementsScreen
import dev.ipf.whitenoise.android.ui.settings.PrivacyAuditFixture
import dev.ipf.whitenoise.android.ui.settings.RELAY_HEALTH_RESTORE_TAG
import dev.ipf.whitenoise.android.ui.settings.RelaysScreen
import dev.ipf.whitenoise.android.ui.settings.health
import dev.ipf.whitenoise.android.ui.settings.privacyAppState
import dev.ipf.whitenoise.android.ui.settings.relayLists
import dev.ipf.whitenoise.android.ui.settings.warning
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_HEX
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.share.group
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn

/** Whatever the reader confirmed on a page still reaches MDK, or reports its failure, after that page closes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h2400dp-mdpi")
class ActionFinishesAfterLeavingTest {
    @get:Rule val compose = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val answer = CompletableDeferred<Unit>()
    private val started = CopyOnWriteArrayList<String>()
    private val finished = CopyOnWriteArrayList<String>()
    private val auditRead = HeldAuditRead()
    private var open by mutableStateOf(true)

    /** Starts without another test's sign-in alerts. */
    @Before fun forgetSignInAlerts() = resetSharedSignInAlertsForTest()

    /** Frees a read a failed test still holds, and forgets this test's alerts. */
    @After fun release() {
        auditRead.release()
        resetSharedSignInAlertsForTest()
    }

    /** Hiding the sign-in warning finishes after the chat list closes. */
    @Test fun hidingTheSignInWarningFinishes() {
        hideSignInWarning(appState())

        leave()
        answer.complete(Unit)

        await { finished.isNotEmpty() }
        assertEquals(listOf(HIDE_WARNING), finished)
    }

    /** A sign-in warning that could not be hidden says so, even though the chat list is gone. */
    @Test fun aFailedHideIsReported() {
        val state = appState()
        hideSignInWarning(state)

        leave()
        assertNull(state.toast)
        answer.completeExceptionally(MarmotKitException.TransportClosed())

        await { state.toast != null }
        assertEquals(AppText.Resource(R.string.compromise_warning_hide_failed), state.toast?.title)
    }

    /** Dismissals of two relay warnings run one after the other; closing Relays loses neither. */
    @Test fun bothRelayWarningDismissalsFinish() {
        val kinds = listOf(RelayWarningKindFfi.INBOX_RELAY_FAILING, RelayWarningKindFfi.NIP65_RELAY_UNREACHABLE)
        val warnings = kinds.map { warning(kind = it, relays = listOf(RELAY)) }
        val state = appState { method, _ -> relayAnswer(method, warnings) }
        show { RelaysScreen(appState = state, onBack = {}) }
        val buttons = kinds.map { "relay-warning.${it.name}.dismiss" }
        await { buttons.all { compose.onAllNodesWithTag(it).fetchSemanticsNodes().isNotEmpty() } }
        buttons.forEach { compose.onNodeWithTag(it).performScrollTo().performClick() }
        await { started.isNotEmpty() }

        leave()
        answer.complete(Unit)

        await { finished.size == warnings.size }
        assertEquals(List(warnings.size) { DISMISS_RELAY }, finished)
    }

    /** Restoring dismissed relay warnings finishes after Relays closes. */
    @Test fun showingDismissedRelayWarningsFinishes() {
        val warning = warning(kind = RelayWarningKindFfi.INBOX_RELAY_FAILING, relays = listOf(RELAY))
        val dismissed = listOf(warning.copy(dismissed = true))
        val state = appState { method, _ -> relayAnswer(method, dismissed) }
        show { RelaysScreen(appState = state, onBack = {}) }
        await { compose.onAllNodesWithTag(RELAY_HEALTH_RESTORE_TAG).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(RELAY_HEALTH_RESTORE_TAG).performScrollTo().performClick()
        await { started.isNotEmpty() }

        leave()
        answer.complete(Unit)

        await { finished.isNotEmpty() }
        assertEquals(listOf(RESTORE_RELAYS), finished)
    }

    /** Dismissals queued before reopening Relays run before a later Show dismissed warnings tap, which wins. */
    @Test fun queuedDismissalDoesNotUndoLaterRestoreAfterReopen() {
        val kinds = listOf(RelayWarningKindFfi.INBOX_RELAY_FAILING, RelayWarningKindFfi.NIP65_RELAY_UNREACHABLE)
        val initialWarnings = kinds.map { warning(kind = it, relays = listOf(RELAY)) }
        var shownWarnings = initialWarnings
        val state = appState { method, _ -> relayAnswer(method, shownWarnings) }
        show { RelaysScreen(appState = state, onBack = {}) }
        val buttons = kinds.map { "relay-warning.${it.name}.dismiss" }
        await { buttons.all { compose.onAllNodesWithTag(it).fetchSemanticsNodes().isNotEmpty() } }
        buttons.forEach { compose.onNodeWithTag(it).performScrollTo().performClick() }
        await { started.size == 1 }

        leave()
        shownWarnings = listOf(initialWarnings.first().copy(dismissed = true), initialWarnings.last())
        compose.runOnIdle { open = true }
        await { compose.onAllNodesWithTag(RELAY_HEALTH_RESTORE_TAG).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(RELAY_HEALTH_RESTORE_TAG).performScrollTo().performClick()

        answer.complete(Unit)

        await { RESTORE_RELAYS in finished }
        assertEquals(listOf(DISMISS_RELAY, DISMISS_RELAY, RESTORE_RELAYS), finished)
    }

    /** Saying that a chat's upgrade will not arrive finishes after the chat closes. */
    @Test fun stoppingTheWaitForAnUpgradeFinishes() {
        val state = appState()
        val controller = ConversationController(state, retiredGroup())
        try {
            show { TerminalGroupComposerNotice(controller) }
            compose.onNodeWithText(context.getString(R.string.group_upgrade_stop_waiting)).performClick()
            compose.onNodeWithTag("confirmation.confirm").performClick()
            await { started.isNotEmpty() }

            leave()
            answer.complete(Unit)

            await { finished.isNotEmpty() }
            assertEquals(listOf(DISMISS_UPGRADE), finished)
        } finally {
            controller.onCleared()
        }
    }

    /** Confirming a contact's new key finishes after the chat closes. */
    @Test fun confirmingAContactsKeyFinishes() {
        val alert = observedPeerKey().copy(groupIdHex = GROUP, source = PeerPqKeyAlertSourceFfi.WELCOME)
        val state =
            appState { method, _ ->
                when (method) {
                    "peerPqKeyAlerts" -> listOf(alert)
                    "npub" -> "npub1" + "a".repeat(58)
                    else -> unscripted(method)
                }
            }
        var shown: PeerKeyWarningState? = null
        show { shown = rememberPeerKeyWarning(state, ACCOUNT_REF, group = GROUP) }
        await { shown?.presentation != null }
        compose.runOnIdle { checkNotNull(shown).decide(PeerKeyDecision.CONFIRM) {} }
        await { started.isNotEmpty() }

        leave()
        answer.complete(Unit)

        await { finished.isNotEmpty() }
        assertEquals(listOf(CONFIRM_KEY), finished)
    }

    /** A request to resume uploads that waits for a status read is made after Diagnostics closes. */
    @Test fun resumingUploadsWaitsForTheReadAndRuns() {
        val paused = listOf(pausedDelivery())
        val audit = PrivacyAuditFixture(enabled = true, statuses = paused, beforeRead = auditRead::hold)
        showDiagnostics(audit)
        compose.onNodeWithTag("settings.list").performScrollToNode(hasText("Resume delivery"))
        auditRead.holdNext("auditDeliveryStatusV5")
        compose.onNodeWithText("Refresh").performScrollTo().performClick()
        await { auditRead.held }
        compose.onNodeWithText("Resume delivery").performScrollTo().performClick()
        compose.waitForIdle()

        leave()
        assertEquals(0, audit.resumeCalls)
        auditRead.release()

        await { audit.resumeCalls == 1 }
    }

    /** A new storage period that waits for a read is saved after Diagnostics closes. */
    @Test fun choosingAStoragePeriodWaitsForTheReadAndIsSaved() {
        val audit = PrivacyAuditFixture(enabled = true, beforeRead = auditRead::hold)
        val lifecycle = showDiagnostics(audit)
        compose.onNodeWithTag("settings.list").performScrollToNode(hasText("Keep audit logs for"))
        // Returning to the page reads the period again while the old one stays shown.
        auditRead.holdNext("auditLogRetention")
        compose.runOnIdle {
            lifecycle.currentState = Lifecycle.State.CREATED
            lifecycle.currentState = Lifecycle.State.RESUMED
        }
        await { auditRead.held }
        compose.onNodeWithText("Keep audit logs for").performClick()
        compose.onNodeWithText("7 days").performClick()
        compose.onNodeWithText("Delete older logs").performClick()
        compose.waitForIdle()

        leave()
        assertEquals(0, audit.retentionWrites)
        auditRead.release()

        await { audit.retentionWrites == 1 }
        assertEquals(7u, audit.retention.maxAgeDays)
    }

    /** Reopening Diagnostics while a storage-period save is still in flight shows the new period once it finishes. */
    @Test fun reopeningDiagnosticsShowsCompletedRetention() {
        val audit = PrivacyAuditFixture(enabled = true, beforeRead = auditRead::hold)
        val lifecycle = showDiagnostics(audit)
        compose.onNodeWithTag("settings.list").performScrollToNode(hasText("Keep audit logs for"))
        auditRead.holdNext("auditLogRetention")
        compose.runOnIdle {
            lifecycle.currentState = Lifecycle.State.CREATED
            lifecycle.currentState = Lifecycle.State.RESUMED
        }
        await { auditRead.held }
        compose.onNodeWithText("Keep audit logs for").performClick()
        compose.onNodeWithText("7 days").performClick()
        compose.onNodeWithText("Delete older logs").performClick()
        compose.waitForIdle()

        leave()
        open = true
        compose.waitForIdle()
        assertEquals(0, audit.retentionWrites)
        auditRead.release()

        await {
            audit.retentionWrites == 1 && compose.onAllNodesWithText("7 days").fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(7u, audit.retention.maxAgeDays)
    }

    /** Opens the chat list notice with a warning, taps Hide and waits until MDK has the request. */
    private fun hideSignInWarning(state: WhiteNoiseAppState) {
        val item = CompromiseWarningItemFfi(CompromiseWarningReasonFfi.REJECTED_SIGN_IN, "slot", null, 1u)
        state.signInAlerts.publish(ACCOUNT_REF, ACCOUNT_HEX, emptyList(), listOf(item))
        show { SignInAlertChatListNotice(state) }
        compose.onNodeWithTag(COMPROMISE_CARD_HIDE_TAG).performClick()
        await { started.isNotEmpty() }
    }

    /** Shows Diagnostics under a lifecycle the test controls, once both audit settings are read. */
    private fun showDiagnostics(audit: PrivacyAuditFixture): LifecycleRegistry {
        val state =
            privacyAppState(
                UsageDiagnosticsDecisionFfi.DECLINED,
                preferencesName = "action-finishes-after-leaving",
                seedPreferences = { putInt("audit_upload_disclosure_revision", 2) },
                audit = audit,
            )
        val owner = PageLifecycle()
        compose.runOnUiThread { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
        show {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                DiagnosticsImprovementsScreen(state, onBack = {})
            }
        }
        await {
            audit.deliveryReads > 0 && compose.onAllNodesWithText("30 days").fetchSemanticsNodes().isNotEmpty()
        }
        return owner.lifecycle
    }

    /** Shows [page] until [leave]. */
    private fun show(page: @Composable () -> Unit) {
        compose.setUiOtherContent { if (open) page() }
        compose.waitForIdle()
    }

    /** Takes the page away, which ends every scope it owns. */
    private fun leave() {
        assertEquals("nothing may finish before the page closes", emptyList<String>(), finished)
        open = false
        compose.waitForIdle()
    }

    /** Runs main-thread work until [condition] holds. */
    private fun await(condition: () -> Boolean) =
        compose.waitUntil(WAIT_MS) {
            Snapshot.sendApplyNotifications()
            ShadowLooper.idleMainLooper()
            condition()
        }

    /** A signed-in app whose reads get their value from [read] and whose changes wait for [answer]. */
    private fun appState(read: (String, Array<out Any?>) -> Any? = { method, _ -> unscripted(method) }) =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(UiOtherFixtures.NoDrafts),
            accountIdHexResolver = { ACCOUNT_HEX },
            accounts = listOf(UiOtherFixtures.account(ACCOUNT_REF, ACCOUNT_HEX)),
            activeAccountRef = ACCOUNT_REF,
            initialMarmotRuntime = AppMarmotRuntime("test", heldNative(read)),
            marmotIoDispatcher = Dispatchers.Unconfined,
        )

    /** Records each of [HELD] when it starts and when it ends; a caller cancelled first never sees it end. */
    private fun heldNative(read: (String, Array<out Any?>) -> Any?) =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, arguments ->
            val args = arguments.orEmpty()
            when (val name = method.name.substringBefore('-')) {
                "toString" -> "HeldNative"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args.firstOrNull()
                in HELD -> {
                    val change: suspend () -> Any? = {
                        started += name
                        answer.await()
                        finished += name
                        if (name == DISMISS_RELAY || name == RESTORE_RELAYS) health() else Unit
                    }
                    @Suppress("UNCHECKED_CAST")
                    change.startCoroutineUninterceptedOrReturn(args.last() as Continuation<Any?>)
                }
                else -> read(name, args)
            }
        } as MarmotInterface

    /** Answers the reads Relays makes, with [warnings] about the inbox. */
    private fun relayAnswer(
        method: String,
        warnings: List<AccountRelayWarningFfi>,
    ): Any? {
        val relays = listOf(RELAY)
        return when (method) {
            "accountRelayLists" -> relayLists(nip65 = relays, inbox = relays)
            "accountSelectedRelaysOnly" -> false
            "accountNip65Relays" -> relays
            "accountRelayHealth" -> health(warnings = warnings)
            "classifyRelayEndpoints" ->
                relays.map { RelayEndpointClassificationFfi(it, it, RelayEndpointPolicyFfi.ALLOWED) }
            else -> unscripted(method)
        }
    }

    /** Fails a native call the test does not script; reads then keep what is shown. */
    private fun unscripted(method: String): Nothing = throw UnsupportedOperationException("Unused test call: $method")

    /** A chat replaced by an upgraded one whose invitation never arrived. */
    private fun retiredGroup() =
        group(GROUP).copy(
            reinitialized = true,
            successorGroupIdHex = "upgraded",
            successorStatus = ReInitSuccessorStatusFfi.NOT_RECEIVED,
        )

    /** Upload status of an account MDK stopped sending for. */
    private fun pausedDelivery() =
        AuditDeliveryStatusV5Ffi(
            accountRef = "account",
            destinationConfigured = true,
            lastSuccessAtMs = null,
            lastFailure = null,
            consecutiveFailures = 2uL,
            rejectedBatches = 0uL,
            paused = true,
            backlog = null,
        )

    /** A page lifecycle the test moves itself. */
    private class PageLifecycle : LifecycleOwner {
        override val lifecycle = LifecycleRegistry(this)
    }

    /** Holds one audit read on its background thread until [release]. */
    private class HeldAuditRead {
        private val gate = CountDownLatch(1)

        @Volatile private var next: String? = null

        @Volatile var held = false
            private set

        /** Makes the next read of [method] wait. */
        fun holdNext(method: String) {
            next = method
        }

        /** Waits here when [method] is the read to hold. */
        fun hold(method: String) {
            if (method != next) return
            next = null
            held = true
            check(gate.await(WAIT_MS, TimeUnit.MILLISECONDS)) { "held read was never released" }
        }

        /** Lets the held read end. */
        fun release() = gate.countDown()
    }

    private companion object {
        const val WAIT_MS = 15_000L
        const val GROUP = "invite"
        const val RELAY = "wss://relay.example.com"
        const val HIDE_WARNING = "dismissCompromiseWarning"
        const val DISMISS_RELAY = "dismissRelayWarning"
        const val RESTORE_RELAYS = "clearDismissedRelayWarnings"
        const val DISMISS_UPGRADE = "dismissReinitSuccessorNotice"
        const val CONFIRM_KEY = "confirmPeerPqKey"
        val HELD = setOf(HIDE_WARNING, DISMISS_RELAY, RESTORE_RELAYS, DISMISS_UPGRADE, CONFIRM_KEY)
    }
}
