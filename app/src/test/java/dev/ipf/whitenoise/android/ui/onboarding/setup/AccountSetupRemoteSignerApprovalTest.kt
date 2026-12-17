package dev.ipf.whitenoise.android.ui.onboarding.setup

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Looper
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.Nip46SessionFfi
import dev.ipf.marmotkit.Nip46StateFfi
import dev.ipf.marmotkit.Nip46StatusFfi
import dev.ipf.marmotkit.NoPointer
import dev.ipf.marmotkit.OnboardingActionFfi
import dev.ipf.marmotkit.OnboardingRepairProposalFfi
import dev.ipf.marmotkit.OnboardingSnapshotFfi
import dev.ipf.marmotkit.OnboardingStepFfi
import dev.ipf.marmotkit.OnboardingSubscription
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.loginWithRemoteSigner
import dev.ipf.whitenoise.android.ui.onboarding.remotesigner.RemoteSignerApprovalPrompt
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList

private val REMOTE_SETUP_HEX = "dd".repeat(32)
private const val APPROVAL_URL = "https://signer.example/approve"
private const val APPROVAL_HOST = "signer.example"
private const val REPLACEMENT_APPROVAL_URL = "https://auth2.signer.example/approve"
private const val REPLACEMENT_APPROVAL_HOST = "auth2.signer.example"
private const val APPROVAL_REQUEST_ID = "req-10002"

/**
 * Covers remote-signer browser authorization during account setup, including after a first-run cold restart when
 * approving a relay repair triggers an `auth_url` challenge while signing is in flight.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class AccountSetupRemoteSignerApprovalTest {
    @get:Rule val composeRule = createComposeRule()

    /** Clears shared preferences so remembered remote-signer state never leaks between tests. */
    @After
    fun clearPrefs() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context
            .getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    /**
     * Mirrors MDK's `nip46_onboarding_restart_mid_flow_restores_session_and_completes`: after a first-run restart
     * before `nip46Resume` has run, approving a relay repair triggers an `auth_url`, setup resumes the session,
     * shows the HTTPS approval controls while busy, surfaces a replacement HTTPS URL for the same request ID when the
     * signer challenges again before Android reads a cleared status, acknowledges both, and advances past Relays.
     */
    @Test
    fun firstRunRestartRelayApprovalSurfacesHttpsAuthorizationWhileBusyAndAdvances() {
        val initialRelayProposal = relayRepairApprovalSnapshot()
        val firstRunFixture = RestartFixture(initialSnapshot = initialRelayProposal)
        val initialSession = allocateSession()
        runWithMainLooperPumping {
            firstRunFixture.state.loginWithRemoteSigner(initialSession, firstRunFixture.marmot)
            firstRunFixture.state.accountSetup.close()
        }

        // Cold restart: new WhiteNoiseAppState & runtime without prior nip46Resume in memory.
        val resumedSession = allocateRestartedSession()
        val approveRelease = CompletableDeferred<OnboardingSnapshotFfi>()
        val restartedFixture =
            RestartFixture(
                initialSnapshot = initialRelayProposal,
                resumedSession = resumedSession,
                approveReply = approveRelease,
                onApproveStarted = {
                    resumedSession.statusValue =
                        Nip46StatusFfi(Nip46StateFfi.APPROVAL, null, APPROVAL_URL, APPROVAL_REQUEST_ID, 2u)
                },
            )
        assertNull(
            "cold restart before resume has no in-memory session handle",
            restartedFixture.state.remoteSigners.session(restartedFixture.marmot, REMOTE_SETUP_HEX),
        )
        assertTrue(runWithMainLooperPumping { restartedFixture.state.accountSetup.routeIfPending(REMOTE_SETUP_HEX) })
        val controller = checkNotNull(restartedFixture.state.accountSetup.controller)
        val launchedIntents = mountRestartedSetupScreen(controller)

        try {
            composeRule.waitUntil(timeoutMillis = 5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                val state = controller.state.value
                state.snapshot != null && !state.busy
            }
            composeRule.onNodeWithTag("setup-action-APPROVE_REPAIR").assertIsDisplayed().performClick()
            awaitApprovalPromptVisible(restartedFixture, controller)

            // Controls stay visible and enabled while signing is in flight; replacement URL resets launch state.
            assertTrue("signing must still be in flight while awaiting browser approval", controller.state.value.busy)
            completeBrowserApprovalWhileBusy(launchedIntents, resumedSession, APPROVAL_HOST, APPROVAL_URL, 1)
            assertTrue("signing remains in flight for replacement approval URL", controller.state.value.busy)
            completeBrowserApprovalWhileBusy(
                launchedIntents,
                resumedSession,
                REPLACEMENT_APPROVAL_HOST,
                REPLACEMENT_APPROVAL_URL,
                2,
            )
            finishRelayRepairAndAssertInboxStep(restartedFixture, controller, approveRelease)
        } finally {
            approveRelease.cancel()
            runWithMainLooperPumping { restartedFixture.state.accountSetup.close() }
        }
    }

    /** Completes the blocked relay repair and verifies setup advances to Inbox Relays without approval buttons. */
    private fun finishRelayRepairAndAssertInboxStep(
        fixture: RestartFixture,
        controller: AccountSetupController,
        approveRelease: CompletableDeferred<OnboardingSnapshotFfi>,
    ) {
        val afterRelays =
            setupSnapshot(
                step = OnboardingStepFfi.INBOX_RELAYS,
                actions = listOf(OnboardingActionFfi.USE_RECOMMENDED_RELAYS),
            ).copy(accountIdHex = REMOTE_SETUP_HEX, revision = 4uL)
        fixture.currentSnapshot = afterRelays
        approveRelease.complete(afterRelays)
        composeRule.waitUntil(timeoutMillis = 5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            val state = controller.state.value
            !state.busy && state.currentStep?.step == OnboardingStepFfi.INBOX_RELAYS
        }
        composeRule.onNodeWithTag("remote_signer.approval.open").assertDoesNotExist()
        composeRule.onNodeWithTag("remote_signer.approval.done").assertDoesNotExist()
    }

    /** Runs [block] on Main.immediate while pumping Robolectric's paused main looper across IO hops. */
    private fun <T> runWithMainLooperPumping(block: suspend () -> T): T =
        runBlocking {
            coroutineScope {
                val call = async(Dispatchers.Main.immediate) { withTimeout(5_000) { block() } }
                try {
                    while (!call.isCompleted) {
                        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1L))
                        delay(1L)
                    }
                    call.await()
                } finally {
                    call.cancel()
                }
            }
        }

    /** Verifies browser approval launch and acknowledgement for one [url]/[host] challenge while busy. */
    private fun completeBrowserApprovalWhileBusy(
        launchedIntents: CopyOnWriteArrayList<Intent>,
        resumedSession: ScriptedApprovalSession,
        host: String,
        url: String,
        expectedCount: Int,
    ) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            runCatching {
                composeRule
                    .onNodeWithText(context.getString(R.string.remote_signer_approval_body, host))
                    .assertIsDisplayed()
            }.isSuccess
        }
        composeRule.onNodeWithTag("remote_signer.approval.done").assertDoesNotExist()

        composeRule.onNodeWithTag("remote_signer.approval.open").assertIsEnabled().performClick()
        assertEquals(expectedCount, launchedIntents.size)
        assertEquals(url, launchedIntents.last().dataString)
        assertTrue(launchedIntents.last().hasCategory(Intent.CATEGORY_BROWSABLE))

        composeRule
            .onNodeWithTag("remote_signer.approval.done")
            .assertIsDisplayed()
            .assertIsEnabled()
            .performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            resumedSession.completedAuth.count { it == APPROVAL_REQUEST_ID } == expectedCount
        }
    }

    /** Mounts [AccountSetupScreen] with a capturing browser host and returns its recorded intents. */
    private fun mountRestartedSetupScreen(controller: AccountSetupController): CopyOnWriteArrayList<Intent> {
        val launchedIntents = CopyOnWriteArrayList<Intent>()
        composeRule.setContent {
            val base = LocalContext.current
            val browserHost =
                object : ContextWrapper(base) {
                    /** Captures browser authorization intents launched by the approval control. */
                    override fun startActivity(intent: Intent) {
                        launchedIntents += intent
                    }
                }
            CompositionLocalProvider(LocalContext provides browserHost) {
                WhiteNoiseTheme {
                    AccountSetupScreen(controller, { "Quiet Otter" }) {}
                }
            }
        }
        return launchedIntents
    }

    /** Waits until relay approval is in flight, `nip46Resume` ran, and the Open approval button is visible. */
    private fun awaitApprovalPromptVisible(
        fixture: RestartFixture,
        controller: AccountSetupController,
    ) {
        runCatching {
            composeRule.waitUntil(timeoutMillis = 5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                fixture.calls.contains("approveOnboardingRepair") &&
                    fixture.calls.contains("nip46Resume") &&
                    controller.state.value.busy
            }
        }.onFailure { failure ->
            throw AssertionError(
                "Approval did not enter in-flight state: calls=${fixture.calls}, " +
                    "busy=${controller.state.value.busy}, error=${controller.state.value.error}, " +
                    "stale=${controller.state.value.staleDecision}",
                failure,
            )
        }
        composeRule.mainClock.advanceTimeBy(600L)
        composeRule.waitUntil(timeoutMillis = 5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            composeRule.mainClock.advanceTimeBy(600L)
            runCatching { composeRule.onNodeWithTag("remote_signer.approval.open").assertIsDisplayed() }.isSuccess
        }
    }

    /** A non-HTTPS approval URL shows the unsupported callout and exposes neither Open nor Done controls. */
    @Test
    fun nonHttpsApprovalUrlShowsUnsupportedNoticeWithoutActionButtons() {
        val state = AccountSetupState(snapshot = relayRepairApprovalSnapshot(), busy = true)
        composeRule.setContent {
            WhiteNoiseTheme {
                AccountSetupContent(
                    state = state,
                    onAction = {},
                    onEdit = { _, _, _ -> },
                    onEditorChange = {},
                    onSaveEditor = {},
                    onDismissEditor = {},
                    onReconnect = {},
                    onOpenChats = {},
                    onLater = {},
                    randomName = { "Quiet Otter" },
                    signerApproval = RemoteSignerApprovalPrompt("http://insecure.example/a", null, "req-bad"),
                )
            }
        }
        composeRule.onNodeWithTag("remote_signer.approval.unsupported").assertIsDisplayed()
        composeRule.onNodeWithTag("remote_signer.approval.open").assertDoesNotExist()
        composeRule.onNodeWithTag("remote_signer.approval.done").assertDoesNotExist()
    }

    /** A failed browser launch reports the error inline and withholds I've finished so nothing completes unseen. */
    @Test
    fun failedBrowserLaunchReportsErrorAndWithholdsFinishButton() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val state = AccountSetupState(snapshot = relayRepairApprovalSnapshot(), busy = true)
        var finished = false
        composeRule.setContent {
            val base = LocalContext.current
            val noBrowser =
                object : ContextWrapper(base) {
                    /** Simulates a device with no browser able to handle the approval URL. */
                    override fun startActivity(intent: Intent): Unit = throw ActivityNotFoundException()
                }
            CompositionLocalProvider(LocalContext provides noBrowser) {
                WhiteNoiseTheme {
                    AccountSetupContent(
                        state = state,
                        onAction = {},
                        onEdit = { _, _, _ -> },
                        onEditorChange = {},
                        onSaveEditor = {},
                        onDismissEditor = {},
                        onReconnect = {},
                        onOpenChats = {},
                        onLater = {},
                        randomName = { "Quiet Otter" },
                        signerApproval = RemoteSignerApprovalPrompt(APPROVAL_URL, APPROVAL_HOST, APPROVAL_REQUEST_ID),
                        onOpenSignerApproval = { false },
                        onFinishSignerApproval = { finished = true },
                    )
                }
            }
        }
        composeRule.onNodeWithTag("remote_signer.approval.open").assertIsDisplayed().performClick()
        composeRule
            .onNodeWithText(context.getString(R.string.remote_signer_approval_open_failed))
            .assertIsDisplayed()
        composeRule.onNodeWithTag("remote_signer.approval.done").assertDoesNotExist()
        assertFalse(finished)
    }

    /** Builds a relay-repair proposal checkpoint ready for explicit user approval. */
    private fun relayRepairApprovalSnapshot(): OnboardingSnapshotFfi =
        setupSnapshot(
            step = OnboardingStepFfi.RELAYS,
            actions = listOf(OnboardingActionFfi.APPROVE_REPAIR, OnboardingActionFfi.CANCEL_REPAIR),
        ).copy(
            accountIdHex = REMOTE_SETUP_HEX,
            revision = 3uL,
            proposal =
                OnboardingRepairProposalFfi(
                    OnboardingStepFfi.RELAYS,
                    3uL,
                    null,
                    listOf("wss://relay.example"),
                    listOf("wss://relay.example"),
                    null,
                    null,
                    relayRepair = null,
                ),
        )

    private class RestartFixture(
        initialSnapshot: OnboardingSnapshotFfi,
        private val resumedSession: ScriptedApprovalSession? = null,
        private val approveReply: CompletableDeferred<OnboardingSnapshotFfi>? = null,
        private val onApproveStarted: (() -> Unit)? = null,
    ) {
        val calls = ConcurrentLinkedQueue<String>()
        private val account = AccountSummaryFfi(REMOTE_SETUP_HEX, REMOTE_SETUP_HEX, false, true, false, false, false)

        @Volatile
        var currentSnapshot: OnboardingSnapshotFfi = initialSnapshot

        val marmot: MarmotInterface =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { proxy, method, arguments ->
                val name = method.name.substringBefore('-')
                calls += name
                when (name) {
                    "beginNip46Onboarding" -> currentSnapshot
                    "nip46Resume" -> checkNotNull(resumedSession) { "unexpected nip46Resume without session" }
                    "listAccounts" -> listOf(account)
                    "onboardingRecoveryRequired" -> false
                    "onboardingSnapshot" -> currentSnapshot
                    "subscribeOnboarding" -> subscription()
                    "runOnboarding" -> currentSnapshot
                    "approveOnboardingRepair" -> blockApprove()
                    "toString" -> "SetupRemoteSignerApprovalMarmotFake"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === arguments?.firstOrNull()
                    else -> error("Unexpected Marmot call: $name")
                }
            } as MarmotInterface

        val state: WhiteNoiseAppState

        init {
            val context = ApplicationProvider.getApplicationContext<Context>()
            state =
                WhiteNoiseAppState(
                    context = context,
                    draftStore = DraftStore.forContext(context),
                    accountIdHexResolver = { null },
                    accounts = listOf(account),
                    activeAccountRef = null,
                    initialMarmotRuntime = AppMarmotRuntime("test", marmot),
                    profileReader = { null },
                )
            WhiteNoiseAppState::class.java
                .getDeclaredMethod("setPhase", AppPhase::class.java)
                .apply { isAccessible = true }
                .invoke(state, AppPhase.Onboarding)
        }

        /** Blocks `approveOnboardingRepair` on IO until [approveReply] completes, matching a waiting remote signer. */
        private fun blockApprove(): OnboardingSnapshotFfi {
            onApproveStarted?.invoke()
            return runBlocking { checkNotNull(approveReply).await() }
        }

        /** Allocates an open fake subscription for the current setup checkpoint. */
        private fun subscription(): OnboardingSubscription =
            allocateWithoutConstructor(InertSubscription::class.java).apply {
                checkpoint = currentSnapshot
                closed = CompletableDeferred()
            }
    }

    private class InertSubscription : OnboardingSubscription(NoPointer) {
        lateinit var checkpoint: OnboardingSnapshotFfi
        lateinit var closed: CompletableDeferred<Unit>

        /** Supplies the initial scripted checkpoint. */
        override fun snapshot() = checkpoint

        /** Keeps the stream open until [close] completes it, matching a live native subscription. */
        override suspend fun next(): OnboardingSnapshotFfi? {
            closed.await()
            return null
        }

        /** Ends the fake subscription stream cleanly when the controller closes. */
        override fun close() {
            closed.complete(Unit)
        }
    }

    private class ScriptedApprovalSession : Nip46SessionFfi(NoPointer) {
        @Volatile
        lateinit var statusValue: Nip46StatusFfi
        lateinit var completedAuth: CopyOnWriteArrayList<String>

        @Volatile
        var onCompleteAuth: ((Int) -> Unit)? = null

        /** Returns the scripted session status. */
        override fun status(): Nip46StatusFfi = statusValue

        /** Records acknowledgement of [requestId] from the approval control. */
        override fun completeAuth(requestId: String) {
            completedAuth += requestId
            onCompleteAuth?.invoke(completedAuth.size)
        }
    }

    companion object {
        /** Allocates a ready scripted NIP-46 session without native cleaner registration. */
        private fun allocateSession(): ScriptedApprovalSession =
            allocateWithoutConstructor(ScriptedApprovalSession::class.java).apply {
                statusValue = Nip46StatusFfi(Nip46StateFfi.READY, null, null, null, 1u)
                completedAuth = CopyOnWriteArrayList()
            }

        /** Allocates a restarted session that replaces the approval URL for the same request ID after the first ack. */
        private fun allocateRestartedSession(): ScriptedApprovalSession =
            allocateSession().apply {
                onCompleteAuth = { count ->
                    statusValue =
                        if (count == 1) {
                            Nip46StatusFfi(
                                Nip46StateFfi.APPROVAL,
                                null,
                                REPLACEMENT_APPROVAL_URL,
                                APPROVAL_REQUEST_ID,
                                2u,
                            )
                        } else {
                            Nip46StatusFfi(Nip46StateFfi.READY, null, null, null, 2u)
                        }
                }
            }

        /** Allocates a UniFFI fake subclass via Unsafe for Robolectric unit tests. */
        @Suppress("UNCHECKED_CAST")
        private fun <T : Any> allocateWithoutConstructor(type: Class<T>): T {
            val unsafeClass = Class.forName("sun.misc.Unsafe")
            val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
            return unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, type) as T
        }
    }
}
