package dev.ipf.whitenoise.android.ui

import android.content.Context
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AuditDeliveryStatusV5Ffi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.ReInitSuccessorStatusFfi
import dev.ipf.marmotkit.RelayWarningKindFfi
import dev.ipf.marmotkit.UsageDiagnosticsDecisionFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.PeerKeyDecision
import dev.ipf.whitenoise.android.state.PeerKeyNotice
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.auditDiagnosticsSettings
import dev.ipf.whitenoise.android.state.observedPeerKey
import dev.ipf.whitenoise.android.state.peerKeyOwner
import dev.ipf.whitenoise.android.state.resolvePeerKey
import dev.ipf.whitenoise.android.ui.conversation.ConversationSettingsLayer
import dev.ipf.whitenoise.android.ui.conversation.composer.TerminalGroupComposerNotice
import dev.ipf.whitenoise.android.ui.settings.AccountRelayHealthState
import dev.ipf.whitenoise.android.ui.settings.PrivacyAuditFixture
import dev.ipf.whitenoise.android.ui.settings.health
import dev.ipf.whitenoise.android.ui.settings.privacyAppState
import dev.ipf.whitenoise.android.ui.settings.rememberRelayHealthEvents
import dev.ipf.whitenoise.android.ui.settings.warning
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_HEX
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.share.group
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn

/**
 * An accepted action that waits behind a read or another write still reaches MDK only for whoever asked for it, and
 * only while their consent stands.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h2400dp-mdpi")
class AcceptedActionAdmissionTest {
    @get:Rule val compose = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val gate = CompletableDeferred<Unit>()
    private val started = CopyOnWriteArrayList<String>()
    private val ended = CopyOnWriteArrayList<String>()
    private val first = UiOtherFixtures.account(ACCOUNT_REF, ACCOUNT_HEX)
    private val second = UiOtherFixtures.account(OTHER_REF, OTHER_HEX)
    private var layerActive by mutableStateOf(true)
    private var composerShown by mutableStateOf(true)

    /** Switching accounts while the alert is read again still applies the choice made on the first account. */
    @Test fun aKeyDecisionSurvivesAnAccountSwitch() {
        val applied = decideKey { state -> state.delegate<MutableState<String?>>("activeAccountRef").value = OTHER_REF }

        assertEquals(true, applied)
        assertEquals(listOf(CONFIRM_KEY), ended.filter { it == CONFIRM_KEY })
    }

    /** Signing the account out while the alert is read again blocks the write. */
    @Test fun signingOutBlocksAWaitingKeyDecision() {
        val applied =
            decideKey { state ->
                state.publishRefreshedAccountList(Result.success(listOf(first.copy(signedOut = true), second)))
            }

        assertEquals(false, applied)
        assertEquals(emptyList<String>(), started.filter { it == CONFIRM_KEY })
    }

    /** A wipe while the alert is read again blocks the write. */
    @Test fun aWipeBlocksAWaitingKeyDecision() {
        val applied = decideKey { state -> state.advanceRuntimeGeneration() }

        assertEquals(false, applied)
        assertEquals(emptyList<String>(), started.filter { it == CONFIRM_KEY })
    }

    /** A queued Show dismissed warnings never clears the warnings of an identity that reuses the label. */
    @Test fun aQueuedRestoreSkipsAReusedAccountLabel() {
        val state = queueRelayChanges()

        state.publishRefreshedAccountList(Result.success(listOf(first.copy(accountIdHex = OTHER_HEX))))
        gate.complete(Unit)
        compose.waitForIdle()

        assertEquals(listOf(DISMISS_RELAY), started.toList())
    }

    /** Wiping a different account leaves a queued Show dismissed warnings to run. */
    @Test fun aQueuedRestoreSurvivesAnotherAccountsWipe() {
        val state = queueRelayChanges()

        state.publishRefreshedAccountList(Result.success(listOf(first)))
        state.advanceRuntimeGeneration()
        gate.complete(Unit)

        await { RESTORE_RELAYS in ended }
        assertEquals(listOf(DISMISS_RELAY, RESTORE_RELAYS), started.toList())
    }

    /** A Show dismissed warnings that fails leaves every dismissal tapped before it in effect. */
    @Test fun aFailedRestoreKeepsEarlierDismissals() {
        val dismissed = CopyOnWriteArrayList<RelayWarningKindFfi>()
        val relayState =
            AccountRelayHealthState(
                account = ACCOUNT_REF,
                read = { health() },
                inboxCheck = { health() },
                dismissWarning = {
                    gate.await()
                    dismissed += it.kind
                    health()
                },
                restoreWarnings = { throw MarmotKitException.TransportClosed() },
            )
        val kinds = listOf(RelayWarningKindFfi.INBOX_RELAY_FAILING, RelayWarningKindFfi.NIP65_RELAY_UNREACHABLE)

        runBlocking {
            kinds.forEach { kind ->
                launch(Dispatchers.Unconfined) { relayState.dismiss(warning(kind = kind, relays = listOf(RELAY))) }
            }
            launch(Dispatchers.Unconfined) { relayState.restoreDismissed() }
            gate.complete(Unit)
        }

        assertEquals(kinds, dismissed.toList())
    }

    /** A wipe while the stored period is read blocks the new period. */
    @Test fun aWipeDuringTheRetentionReadWritesNothing() {
        var onRead: () -> Unit = {}
        val audit = PrivacyAuditFixture(enabled = true, beforeRead = { onRead() })
        val state = auditState(audit)
        val settings = state.auditDiagnosticsSettings()
        onRead = { state.advanceRuntimeGeneration() }

        // The replaced screen's request ends as cancelled.
        runBlocking { runCatching { settings.chooseRetention(7u, confirmedShortening = true) } }

        assertEquals(0, audit.retentionWrites)
    }

    /** Withdrawing upload consent while the delivery status is read blocks the retry. */
    @Test
    fun revokingConsentDuringTheStatusReadRetriesNothing() {
        assertNoRetryAfter { state -> state.auditUploadConsent.choose(false) }
    }

    /** A wipe while the delivery status is read blocks the retry. */
    @Test fun aWipeDuringTheStatusReadRetriesNothing() = assertNoRetryAfter { it.advanceRuntimeGeneration() }

    /** A failed Stop waiting is reported while its composer is still in view. */
    @Test fun aFailedStopWaitingIsReportedInView() {
        val state = stopWaiting { }

        assertNotNull(state.toast)
    }

    /** A page covering the composer, which stays composed beneath it, gets no late failure. */
    @Test fun aFailedStopWaitingStaysQuietBeneathACoveringPage() {
        val state = stopWaiting { layerActive = false }

        assertNull(state.toast)
    }

    /** A composer that left gets no late failure. */
    @Test fun aFailedStopWaitingStaysQuietAfterTheComposerLeaves() {
        val state = stopWaiting { composerShown = false }

        assertNull(state.toast)
    }

    /** Confirms a contact's key, runs [whileReading] during the second alert read, and returns whether it applied. */
    private fun decideKey(whileReading: (WhiteNoiseAppState) -> Unit): Boolean {
        val alert = observedPeerKey()
        val state =
            appState { name, continuation ->
                if (name != "peerPqKeyAlerts") unscripted(name)
                suspending(continuation) {
                    gate.await()
                    listOf(alert)
                }
            }
        return runBlocking {
            val owner = checkNotNull(state.peerKeyOwner(ACCOUNT_REF))
            val notice = PeerKeyNotice(alert, held = false)
            val decision =
                async(Dispatchers.Unconfined) { state.resolvePeerKey(owner, notice, PeerKeyDecision.CONFIRM) }
            whileReading(state)
            gate.complete(Unit)
            decision.await()
        }
    }

    /** Holds a dismissal in MDK with a Show dismissed warnings queued behind it. */
    private fun queueRelayChanges(): WhiteNoiseAppState {
        val state =
            appState { name, _ ->
                if (name == "accountRelayHealth") health() else unscripted(name)
            }
        var holder: AccountRelayHealthState? = null
        compose.setUiOtherContent { holder = rememberRelayHealthEvents(state, ACCOUNT_REF) }
        compose.waitForIdle()
        val relays = checkNotNull(holder)
        val warning = warning(kind = RelayWarningKindFfi.INBOX_RELAY_FAILING, relays = listOf(RELAY))
        compose.runOnIdle {
            state.launchMutation { relays.dismiss(warning) }
            state.launchMutation { relays.restoreDismissed() }
        }
        await { DISMISS_RELAY in started }
        return state
    }

    /** Resumes delivery, runs [duringRead] while its status is read, and expects no retry. */
    private fun assertNoRetryAfter(duringRead: (WhiteNoiseAppState) -> Unit) {
        var onRead: () -> Unit = {}
        val audit =
            PrivacyAuditFixture(enabled = true, statuses = listOf(pausedDelivery()), beforeRead = { onRead() })
        val state = auditState(audit)
        val settings = state.auditDiagnosticsSettings()
        runBlocking {
            settings.refreshDelivery()
            onRead = {
                onRead = {}
                duringRead(state)
            }
            runCatching { settings.resumeDelivery() }
        }

        assertEquals("the status must have been read to resume", true, audit.deliveryReads >= 2)
        assertEquals(0, audit.resumeCalls)
    }

    /** A diagnostics app with upload consent granted. */
    private fun auditState(audit: PrivacyAuditFixture) =
        privacyAppState(
            UsageDiagnosticsDecisionFfi.DECLINED,
            preferencesName = "accepted-action-admission",
            seedPreferences = { putInt("audit_upload_disclosure_revision", 2) },
            audit = audit,
        )

    /** Confirms Stop waiting, runs [beforeFailure], then fails the held request. */
    private fun stopWaiting(beforeFailure: () -> Unit): WhiteNoiseAppState {
        val state = appState { name, _ -> unscripted(name) }
        val retired =
            group("retired").copy(
                reinitialized = true,
                successorGroupIdHex = "upgraded",
                successorStatus = ReInitSuccessorStatusFfi.NOT_RECEIVED,
            )
        val controller = ConversationController(state, retired)
        try {
            compose.setUiOtherContent {
                ConversationSettingsLayer(Modifier, active = layerActive) {
                    if (composerShown) TerminalGroupComposerNotice(controller)
                }
            }
            compose.onNodeWithText(context.getString(R.string.group_upgrade_stop_waiting)).performClick()
            compose.onNodeWithTag("confirmation.confirm").performClick()
            await { DISMISS_UPGRADE in started }

            compose.runOnIdle(beforeFailure)
            compose.waitForIdle()
            gate.completeExceptionally(MarmotKitException.TransportClosed())

            await { DISMISS_UPGRADE in ended }
            compose.waitForIdle()
            return state
        } finally {
            controller.onCleared()
        }
    }

    /** A signed-in app with two accounts, holding each change until [gate] opens and reading through [read]. */
    private fun appState(read: (String, Continuation<Any?>) -> Any?) =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(UiOtherFixtures.NoDrafts),
            accountIdHexResolver = { ACCOUNT_HEX },
            accounts = listOf(first, second),
            activeAccountRef = ACCOUNT_REF,
            initialMarmotRuntime = AppMarmotRuntime("test", native(read)),
            marmotIoDispatcher = Dispatchers.Unconfined,
        )

    /** Holds the changes this suite queues and hands every other call to [read]. */
    private fun native(read: (String, Continuation<Any?>) -> Any?) =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, arguments ->
            val args = arguments.orEmpty()

            @Suppress("UNCHECKED_CAST")
            val continuation = args.lastOrNull() as? Continuation<Any?>
            when (val name = method.name.substringBefore('-')) {
                "toString" -> "AdmissionNative"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args.firstOrNull()
                DISMISS_RELAY, RESTORE_RELAYS, DISMISS_UPGRADE, CONFIRM_KEY ->
                    suspending(checkNotNull(continuation)) {
                        started += name
                        try {
                            gate.await()
                            if (name == DISMISS_RELAY || name == RESTORE_RELAYS) health() else Unit
                        } finally {
                            ended += name
                        }
                    }
                else -> read(name, checkNotNull(continuation))
            }
        } as MarmotInterface

    /** Runs [body] as the suspend call that owns [continuation]. */
    private fun suspending(
        continuation: Continuation<Any?>,
        body: suspend () -> Any?,
    ): Any? = body.startCoroutineUninterceptedOrReturn(continuation)

    /** Fails a native call the test does not script; reads then keep what is shown. */
    private fun unscripted(method: String): Nothing = throw UnsupportedOperationException("Unused test call: $method")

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

    /** The Compose state behind the app's private-set [property]. */
    private inline fun <reified T> WhiteNoiseAppState.delegate(property: String): T =
        WhiteNoiseAppState::class.java
            .getDeclaredField("$property\$delegate")
            .apply { isAccessible = true }
            .get(this) as T

    /** Advances the generation as wiping any account does. */
    private fun WhiteNoiseAppState.advanceRuntimeGeneration() {
        delegate<MutableIntState>("runtimeGeneration").intValue += 1
    }

    /** Runs main-thread work until [condition] holds. */
    private fun await(condition: () -> Boolean) =
        compose.waitUntil(WAIT_MS) {
            Snapshot.sendApplyNotifications()
            ShadowLooper.idleMainLooper()
            condition()
        }

    private companion object {
        const val WAIT_MS = 15_000L
        const val OTHER_REF = "other"
        val OTHER_HEX = "ef".repeat(32)
        const val RELAY = "wss://relay.example.com"
        const val DISMISS_RELAY = "dismissRelayWarning"
        const val RESTORE_RELAYS = "clearDismissedRelayWarnings"
        const val DISMISS_UPGRADE = "dismissReinitSuccessorNotice"
        const val CONFIRM_KEY = "confirmPeerPqKey"
    }
}
