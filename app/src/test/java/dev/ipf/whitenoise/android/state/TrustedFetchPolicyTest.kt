package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AttachmentAutomaticPermissionFfi
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.AutoFetchHostPolicyFfi
import dev.ipf.marmotkit.AutoFetchNetworkRuleFfi
import dev.ipf.marmotkit.AutoFetchSenderAudienceFfi
import dev.ipf.marmotkit.AutomaticFetchPolicyFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.RuntimeNetworkClassFfi
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.conversation.media.AttachmentMaterializationIntent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verifies MDK-backed automatic-fetch sender audience and trusted-people state: restricted-empty fails closed,
 * trusted vs untrusted separation in the same group, own-message exemption, account isolation, late-response
 * rejection, serialized policy updates, and calm `POLICY_BLOCKED` handling (#3375).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TrustedFetchPolicyTest {
    private val dispatcher = UnconfinedTestDispatcher()
    private val policies = ConcurrentHashMap<String, AutomaticFetchPolicyFfi>()
    private val trusted = ConcurrentHashMap<String, MutableSet<String>>()

    @Volatile private var failPolicyRead = false

    @Volatile private var failTrustedRead = false

    @Volatile private var failAudienceWrite = false

    @Volatile private var failSenderWrite = false

    @Volatile private var failClearAll = false

    @Volatile private var commitBeforeThrowSenderWrite = false

    @Volatile private var readGate: CompletableDeferred<Unit>? = null

    @Volatile private var readStarted: CompletableDeferred<Unit>? = null

    @Volatile private var writeGate: CompletableDeferred<Unit>? = null

    @Volatile private var writeStarted: CompletableDeferred<Unit>? = null

    @Volatile private var policyWriteGate: CompletableDeferred<Unit>? = null

    @Volatile private var policyWriteStarted: CompletableDeferred<Unit>? = null
    private val trustedReadCalls = AtomicInteger()
    private lateinit var appState: WhiteNoiseAppState

    private suspend fun awaitMirror(condition: () -> Boolean) {
        withContext(Dispatchers.Default) {
            withTimeout(5_000L) {
                while (!condition()) delay(10L)
            }
        }
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        policies[ACCOUNT_A] = defaultPolicy(AutoFetchSenderAudienceFfi.ALL_MEMBERS)
        policies[ACCOUNT_B] = defaultPolicy(AutoFetchSenderAudienceFfi.TRUSTED_ONLY)
        trusted[ACCOUNT_A] = linkedSetOf()
        trusted[ACCOUNT_B] = linkedSetOf(BOB_HEX)
        appState = buildAppState()
    }

    @After
    fun tearDown() {
        appState.runtimeMirrors.trustedFetch.stop()
        appState.mutationsScope.cancel()
        Dispatchers.resetMain()
    }

    /** Restricted mode with an empty allowlist blocks every remote sender while exempting own messages. */
    @Test
    fun restrictedEmptyBlocksAllRemoteSendersButNotSelf() =
        runTest(dispatcher) {
            policies[ACCOUNT_A] = defaultPolicy(AutoFetchSenderAudienceFfi.TRUSTED_ONLY)
            trusted[ACCOUNT_A] = linkedSetOf()

            appState.syncTrustedFetchPolicy(ACCOUNT_A)
            awaitMirror { appState.runtimeMirrors.trustedFetch.snapshot.status == TrustedFetchLoadStatus.Ready }

            val snap = appState.runtimeMirrors.trustedFetch.snapshot
            assertEquals(TrustedFetchLoadStatus.Ready, snap.status)
            assertTrue(snap.isRestricted)
            assertTrue(snap.trustedSenders.isEmpty())
            val mirror = appState.runtimeMirrors.trustedFetch
            assertTrue(mirror.isSenderUntrustedForAutoDownload(ACCOUNT_A, SELF_A_HEX, ALICE_HEX))
            assertFalse(mirror.isSenderUntrustedForAutoDownload(ACCOUNT_A, SELF_A_HEX, SELF_A_HEX))
            assertEquals(
                AutomaticAttachmentHold.UntrustedSender,
                appState.automaticAttachmentTrustedSenderHold(ACCOUNT_A, ALICE_HEX, requireSender = true),
            )
            assertNull(appState.automaticAttachmentTrustedSenderHold(ACCOUNT_A, SELF_A_HEX, requireSender = true))
        }

    /** In restricted mode, only trusted senders are permitted automatically while untrusted senders are held. */
    @Test
    fun trustedAndUntrustedSendersInSameGroupAreEvaluatedIndependently() =
        runTest(dispatcher) {
            policies[ACCOUNT_A] = defaultPolicy(AutoFetchSenderAudienceFfi.TRUSTED_ONLY)
            trusted[ACCOUNT_A] = linkedSetOf(ALICE_HEX)

            appState.syncTrustedFetchPolicy(ACCOUNT_A)
            awaitMirror { appState.runtimeMirrors.trustedFetch.snapshot.status == TrustedFetchLoadStatus.Ready }

            val mirror = appState.runtimeMirrors.trustedFetch
            assertFalse(mirror.isSenderUntrustedForAutoDownload(ACCOUNT_A, SELF_A_HEX, ALICE_HEX))
            assertTrue(mirror.isSenderUntrustedForAutoDownload(ACCOUNT_A, SELF_A_HEX, BOB_HEX))
            assertNull(appState.automaticAttachmentTrustedSenderHold(ACCOUNT_A, ALICE_HEX, requireSender = true))
            assertEquals(
                AutomaticAttachmentHold.UntrustedSender,
                appState.automaticAttachmentTrustedSenderHold(ACCOUNT_A, BOB_HEX, requireSender = true),
            )
        }

    /** Default `ALL_MEMBERS` audience permits remote senders without reading the trusted allowlist. */
    @Test
    fun allMembersPermitsRemoteSendersWithoutReadingAllowlist() =
        runTest(dispatcher) {
            policies[ACCOUNT_A] = defaultPolicy(AutoFetchSenderAudienceFfi.ALL_MEMBERS)
            assertNull(appState.automaticAttachmentTrustedSenderHold(ACCOUNT_A, ALICE_HEX, requireSender = true))
            assertEquals(0, trustedReadCalls.get())
        }

    /** Add, remove, and clear-all persist via MDK, and failed writes leave the mirror unchanged. */
    @Test
    fun addRemoveClearAllAndFailedWritesStayAuthoritative() =
        runTest(dispatcher) {
            appState.syncTrustedFetchPolicy(ACCOUNT_A)
            awaitMirror { appState.runtimeMirrors.trustedFetch.snapshot.status == TrustedFetchLoadStatus.Ready }

            assertTrue(appState.setAutomaticFetchSenderAudience(ACCOUNT_A, AutoFetchSenderAudienceFfi.TRUSTED_ONLY))
            assertEquals(AutoFetchSenderAudienceFfi.TRUSTED_ONLY, policies.getValue(ACCOUNT_A).senderAudience)
            assertEquals(
                AutoFetchSenderAudienceFfi.TRUSTED_ONLY,
                appState.runtimeMirrors.trustedFetch.snapshot.senderAudience,
            )

            assertTrue(appState.setTrustedFetchSender(ACCOUNT_A, ALICE_HEX.uppercase(), trusted = true))
            assertEquals(setOf(ALICE_HEX), trusted.getValue(ACCOUNT_A))
            assertTrue(
                appState.runtimeMirrors.trustedFetch.snapshot
                    .isSenderTrusted(ALICE_HEX),
            )

            failSenderWrite = true
            assertFalse(appState.setTrustedFetchSender(ACCOUNT_A, BOB_HEX, trusted = true))
            awaitMirror { appState.runtimeMirrors.trustedFetch.snapshot.status == TrustedFetchLoadStatus.Ready }
            assertFalse(
                appState.runtimeMirrors.trustedFetch.snapshot
                    .isSenderTrusted(BOB_HEX),
            )
            failSenderWrite = false

            assertTrue(appState.setTrustedFetchSender(ACCOUNT_A, BOB_HEX, trusted = true))
            assertTrue(appState.setTrustedFetchSender(ACCOUNT_A, ALICE_HEX, trusted = false))
            assertEquals(setOf(BOB_HEX), appState.runtimeMirrors.trustedFetch.snapshot.trustedSenders)

            failClearAll = true
            assertFalse(appState.clearTrustedFetchSenders(ACCOUNT_A))
            awaitMirror { appState.runtimeMirrors.trustedFetch.snapshot.status == TrustedFetchLoadStatus.Ready }
            assertEquals(setOf(BOB_HEX), appState.runtimeMirrors.trustedFetch.snapshot.trustedSenders)
            failClearAll = false

            assertTrue(appState.clearTrustedFetchSenders(ACCOUNT_A))
            assertTrue(
                appState.runtimeMirrors.trustedFetch.snapshot.trustedSenders
                    .isEmpty(),
            )
            assertTrue(trusted.getValue(ACCOUNT_A).isEmpty())

            failAudienceWrite = true
            assertFalse(appState.setAutomaticFetchSenderAudience(ACCOUNT_A, AutoFetchSenderAudienceFfi.ALL_MEMBERS))
            awaitMirror { appState.runtimeMirrors.trustedFetch.snapshot.status == TrustedFetchLoadStatus.Ready }
            assertEquals(
                AutoFetchSenderAudienceFfi.TRUSTED_ONLY,
                appState.runtimeMirrors.trustedFetch.snapshot.senderAudience,
            )
        }

    /** Serialized audience updates and concurrent network refreshes wait on one mutex without clobbering fields. */
    @Test
    fun serializedAudienceUpdatePreservesCategoryRulesAcrossConcurrentNetworkRefresh() =
        runTest(dispatcher) {
            val permissions = NativeAttachmentPermissions()
            val engine = requireNotNull(appState.marmotOrNull())
            policies[ACCOUNT_A] =
                defaultPolicy(AutoFetchSenderAudienceFfi.ALL_MEMBERS).copy(
                    images = AutoFetchNetworkRuleFfi.ALWAYS,
                    videos = AutoFetchNetworkRuleFfi.NEVER,
                    hostPolicy = AutoFetchHostPolicyFfi.TRUSTED_SERVERS_ONLY,
                )

            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            policyWriteStarted = started
            policyWriteGate = gate

            val audienceJob =
                async(Dispatchers.IO) {
                    engine.updateSenderAudienceSerialized(
                        permissions = permissions,
                        accountRef = ACCOUNT_A,
                        audience = AutoFetchSenderAudienceFfi.TRUSTED_ONLY,
                    )
                }
            started.await()

            val plan =
                NativeFetchPlan(
                    AttachmentAutomaticPermissionFfi(images = true, videos = true, audio = false, files = false),
                    RuntimeNetworkClassFfi.UNMETERED,
                )
            val refreshJob =
                async(Dispatchers.IO) {
                    permissions.lockPolicy { plan.prepare(engine, ACCOUNT_A) }
                }
            withContext(Dispatchers.Default) { delay(50L) }
            assertFalse(refreshJob.isCompleted)

            gate.complete(Unit)
            val updated = audienceJob.await()
            refreshJob.await()
            assertEquals(AutoFetchSenderAudienceFfi.TRUSTED_ONLY, updated.senderAudience)
            assertEquals(AutoFetchNetworkRuleFfi.ALWAYS, updated.images)
            assertEquals(AutoFetchNetworkRuleFfi.NEVER, updated.videos)
            assertEquals(AutoFetchHostPolicyFfi.TRUSTED_SERVERS_ONLY, updated.hostPolicy)
            assertEquals(AutoFetchSenderAudienceFfi.TRUSTED_ONLY, policies.getValue(ACCOUNT_A).senderAudience)
            assertEquals(AutoFetchNetworkRuleFfi.ALWAYS, policies.getValue(ACCOUNT_A).videos)
        }

    /** Switching accounts immediately clears the prior account's senders and rejects genuinely in-flight late reads. */
    @Test
    fun accountSwitchIsolatesAllowlistsAndRejectsLateReads() =
        runTest(dispatcher) {
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            readStarted = started
            readGate = gate
            policies[ACCOUNT_A] = defaultPolicy(AutoFetchSenderAudienceFfi.TRUSTED_ONLY)
            trusted[ACCOUNT_A] = linkedSetOf(ALICE_HEX)

            appState.syncTrustedFetchPolicy(ACCOUNT_A)
            started.await()
            assertEquals(TrustedFetchLoadStatus.Loading, appState.runtimeMirrors.trustedFetch.snapshot.status)

            // Switch to Account B while Account A's read is actively suspended in MDK.
            readGate = null
            readStarted = null
            appState.syncTrustedFetchPolicy(ACCOUNT_B)
            awaitMirror {
                val snap = appState.runtimeMirrors.trustedFetch.snapshot
                snap.accountRef == ACCOUNT_B && snap.status == TrustedFetchLoadStatus.Ready
            }
            assertEquals(ACCOUNT_B, appState.runtimeMirrors.trustedFetch.snapshot.accountRef)
            assertEquals(setOf(BOB_HEX), appState.runtimeMirrors.trustedFetch.snapshot.trustedSenders)

            // Complete Account A's late read; Account B's state must not be overwritten.
            gate.complete(Unit)
            withContext(Dispatchers.Default) { delay(50L) }
            assertEquals(ACCOUNT_B, appState.runtimeMirrors.trustedFetch.snapshot.accountRef)
            assertEquals(setOf(BOB_HEX), appState.runtimeMirrors.trustedFetch.snapshot.trustedSenders)
            assertFalse(
                appState.runtimeMirrors.trustedFetch.snapshot
                    .isSenderTrusted(ALICE_HEX),
            )
        }

    /** During A -> B -> A, a delayed write from visit 1 cannot corrupt A's reloading mirror or mark defaults Ready. */
    @Test
    fun lateWriteFromPriorAccountVisitIsFencedByBindingGeneration() =
        runTest(dispatcher) {
            policies[ACCOUNT_A] = defaultPolicy(AutoFetchSenderAudienceFfi.TRUSTED_ONLY)
            trusted[ACCOUNT_A] = linkedSetOf(ALICE_HEX)
            appState.syncTrustedFetchPolicy(ACCOUNT_A)
            awaitMirror { appState.runtimeMirrors.trustedFetch.snapshot.status == TrustedFetchLoadStatus.Ready }

            val writeStart = CompletableDeferred<Unit>()
            val writeHold = CompletableDeferred<Unit>()
            writeStarted = writeStart
            writeGate = writeHold

            val firstVisitWrite = launch { appState.setTrustedFetchSender(ACCOUNT_A, BOB_HEX, trusted = true) }
            writeStart.await()

            // Switch A -> B -> A, leaving A's second visit actively Loading.
            appState.syncTrustedFetchPolicy(ACCOUNT_B)
            awaitMirror {
                val snap = appState.runtimeMirrors.trustedFetch.snapshot
                snap.accountRef == ACCOUNT_B && snap.status == TrustedFetchLoadStatus.Ready
            }
            val secondReadStart = CompletableDeferred<Unit>()
            val secondReadHold = CompletableDeferred<Unit>()
            readStarted = secondReadStart
            readGate = secondReadHold
            appState.syncTrustedFetchPolicy(ACCOUNT_A)
            secondReadStart.await()
            assertEquals(TrustedFetchLoadStatus.Loading, appState.runtimeMirrors.trustedFetch.snapshot.status)

            // Visit 1's write completes while visit 2 is still Loading: triggers a fresh post-write read without
            // flipping defaults Ready prematurely.
            writeHold.complete(Unit)
            firstVisitWrite.join()
            secondReadHold.complete(Unit)
            awaitMirror {
                val snap = appState.runtimeMirrors.trustedFetch.snapshot
                snap.accountRef == ACCOUNT_A &&
                    snap.status == TrustedFetchLoadStatus.Ready &&
                    snap.trustedSenders == setOf(ALICE_HEX, BOB_HEX)
            }
            val finalSnap = appState.runtimeMirrors.trustedFetch.snapshot
            assertEquals(TrustedFetchLoadStatus.Ready, finalSnap.status)
            assertEquals(AutoFetchSenderAudienceFfi.TRUSTED_ONLY, finalSnap.senderAudience)
            assertEquals(setOf(ALICE_HEX, BOB_HEX), finalSnap.trustedSenders)
        }

    /** During A -> B -> A, a settled write after the returning read finishes must re-read MDK. */
    @Test
    fun lateWriteSettlingAfterReturningReadRefreshesAllowlistAndForegroundGate() =
        runTest(dispatcher) {
            policies[ACCOUNT_A] = defaultPolicy(AutoFetchSenderAudienceFfi.TRUSTED_ONLY)
            trusted[ACCOUNT_A] = linkedSetOf(ALICE_HEX)
            appState.syncTrustedFetchPolicy(ACCOUNT_A)
            awaitMirror { appState.runtimeMirrors.trustedFetch.snapshot.status == TrustedFetchLoadStatus.Ready }

            val writeStart = CompletableDeferred<Unit>()
            val writeHold = CompletableDeferred<Unit>()
            writeStarted = writeStart
            writeGate = writeHold

            val firstVisitWrite = launch { appState.setTrustedFetchSender(ACCOUNT_A, BOB_HEX, trusted = true) }
            writeStart.await()

            // Switch A -> B -> A and let A's returning read complete BEFORE visit 1's write commits.
            appState.syncTrustedFetchPolicy(ACCOUNT_B)
            awaitMirror {
                val snap = appState.runtimeMirrors.trustedFetch.snapshot
                snap.accountRef == ACCOUNT_B && snap.status == TrustedFetchLoadStatus.Ready
            }
            appState.syncTrustedFetchPolicy(ACCOUNT_A)
            awaitMirror {
                val snap = appState.runtimeMirrors.trustedFetch.snapshot
                snap.accountRef == ACCOUNT_A && snap.status == TrustedFetchLoadStatus.Ready
            }
            assertEquals(setOf(ALICE_HEX), appState.runtimeMirrors.trustedFetch.snapshot.trustedSenders)
            assertEquals(
                AutomaticAttachmentHold.UntrustedSender,
                appState.runtimeMirrors.trustedFetch.automaticTrustHoldFor(ACCOUNT_A, SELF_A_HEX, BOB_HEX),
            )

            // Visit 1's write commits with an older binding token; same active account/runtime must re-read MDK.
            writeHold.complete(Unit)
            firstVisitWrite.join()
            awaitMirror {
                val snap = appState.runtimeMirrors.trustedFetch.snapshot
                snap.accountRef == ACCOUNT_A &&
                    snap.status == TrustedFetchLoadStatus.Ready &&
                    snap.trustedSenders == setOf(ALICE_HEX, BOB_HEX)
            }
            assertNull(appState.runtimeMirrors.trustedFetch.automaticTrustHoldFor(ACCOUNT_A, SELF_A_HEX, BOB_HEX))
        }

    /** If MDK persists a mutation and then throws, the mirror reconciles via an authoritative re-read. */
    @Test
    fun commitThenThrowWriteReconcilesMirrorFromMdk() =
        runTest(dispatcher) {
            appState.syncTrustedFetchPolicy(ACCOUNT_A)
            awaitMirror { appState.runtimeMirrors.trustedFetch.snapshot.status == TrustedFetchLoadStatus.Ready }
            assertFalse(
                appState.runtimeMirrors.trustedFetch.snapshot
                    .isSenderTrusted(ALICE_HEX),
            )

            commitBeforeThrowSenderWrite = true
            assertFalse(appState.setTrustedFetchSender(ACCOUNT_A, ALICE_HEX, trusted = true))
            commitBeforeThrowSenderWrite = false
            awaitMirror {
                val snap = appState.runtimeMirrors.trustedFetch.snapshot
                snap.status == TrustedFetchLoadStatus.Ready && snap.isSenderTrusted(ALICE_HEX)
            }

            assertEquals(TrustedFetchLoadStatus.Ready, appState.runtimeMirrors.trustedFetch.snapshot.status)
            assertTrue(
                appState.runtimeMirrors.trustedFetch.snapshot
                    .isSenderTrusted(ALICE_HEX),
            )
        }

    /** Policy or allowlist read failure maps to distinct `Failed` UI status and retryable `TrustPolicyUnavailable`. */
    @Test
    fun unreadableTrustPolicySurfacesFailedStateAndFailsClosedWithRetryableHold() =
        runTest(dispatcher) {
            failPolicyRead = true
            appState.refreshTrustedFetchPolicy(ACCOUNT_A)
            awaitMirror { appState.runtimeMirrors.trustedFetch.snapshot.status == TrustedFetchLoadStatus.Failed }
            assertEquals(
                AutomaticAttachmentHold.TrustPolicyUnavailable,
                appState.runtimeMirrors.trustedFetch.automaticTrustHoldFor(ACCOUNT_A, SELF_A_HEX, ALICE_HEX),
            )
            assertEquals(
                AutomaticAttachmentHold.TrustPolicyUnavailable,
                appState.runtimeMirrors.trustedFetch.automaticTrustHoldFor(ACCOUNT_B, SELF_B_HEX, ALICE_HEX),
            )
            assertNull(
                appState.runtimeMirrors.trustedFetch.automaticTrustHoldFor(ACCOUNT_A, SELF_A_HEX, SELF_A_HEX),
            )
            assertNull(
                appState.runtimeMirrors.trustedFetch.automaticTrustHoldFor(ACCOUNT_B, SELF_B_HEX, SELF_B_HEX),
            )
            assertNull(
                appState.runtimeMirrors.trustedFetch.automaticTrustHoldFor(null, SELF_A_HEX, ALICE_HEX),
            )
            assertEquals(TrustedFetchLoadStatus.Failed, appState.runtimeMirrors.trustedFetch.snapshot.status)

            val policyHold = appState.automaticAttachmentTrustedSenderHold(ACCOUNT_A, ALICE_HEX, requireSender = true)
            assertEquals(AutomaticAttachmentHold.TrustPolicyUnavailable, policyHold)
            assertTrue(
                policyHold!!.toDurableException(MediaAutoDownloadType.Image) is AttachmentSourceUnavailableException,
            )

            failPolicyRead = false
            policies[ACCOUNT_A] = defaultPolicy(AutoFetchSenderAudienceFfi.TRUSTED_ONLY)
            failTrustedRead = true
            val allowlistHold =
                appState.automaticAttachmentTrustedSenderHold(ACCOUNT_A, ALICE_HEX, requireSender = true)
            assertEquals(AutomaticAttachmentHold.TrustPolicyUnavailable, allowlistHold)
            assertTrue(
                allowlistHold!!.toDurableException(MediaAutoDownloadType.Image) is AttachmentSourceUnavailableException,
            )

            failTrustedRead = false
            val untrustedHold =
                appState.automaticAttachmentTrustedSenderHold(ACCOUNT_A, ALICE_HEX, requireSender = true)
            assertEquals(AutomaticAttachmentHold.UntrustedSender, untrustedHold)
            val untrustedEx = untrustedHold!!.toDurableException(MediaAutoDownloadType.Image)
            assertTrue(untrustedEx is AttachmentAutomaticPolicyDeferredException)
        }

    /** Native `POLICY_BLOCKED` and host `UntrustedSender` deferrals stay calm `Remote`/`Idle`, never Failed. */
    @Test
    fun policyBlockedAndUntrustedDeferralNeverMarkTransferOrAutomaticMaterializationAsFailed() {
        val blocked = NativeAttachmentTerminalException(AttachmentTransferStateFfi.POLICY_BLOCKED)
        assertEquals(AttachmentTransferState.Remote, blocked.failedTransferState())

        val deferred =
            AttachmentAutomaticPolicyDeferredException(
                type = MediaAutoDownloadType.Image,
                hold = AutomaticAttachmentHold.UntrustedSender,
            )
        assertEquals(AttachmentTransferState.Remote, deferred.failedTransferState())

        var failed = false
        assertEquals(
            AttachmentMaterializationIntent.Idle,
            AttachmentMaterializationIntent.Automatic.afterMaterializationFailure(blocked) { failed = true },
        )
        assertEquals(
            AttachmentMaterializationIntent.Idle,
            AttachmentMaterializationIntent.Automatic.afterMaterializationFailure(deferred) { failed = true },
        )
        assertFalse(failed)

        val manualNext =
            AttachmentMaterializationIntent.Interactive.afterMaterializationFailure(blocked) { failed = true }
        assertEquals(AttachmentMaterializationIntent.Interactive, manualNext)
        assertTrue(failed)
    }

    private fun buildAppState(): WhiteNoiseAppState {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("trusted-fetch-policy-test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val accounts =
            listOf(
                UiOtherFixtures.account(ACCOUNT_A, SELF_A_HEX),
                UiOtherFixtures.account(ACCOUNT_B, SELF_B_HEX),
            )
        return WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(StateBNoDrafts),
            accountIdHexResolver = { null },
            accounts = accounts,
            activeAccountRef = ACCOUNT_A,
            preferences = prefs,
            marmotIoDispatcher = Dispatchers.IO,
        ).also { state ->
            val field = WhiteNoiseAppState::class.java.getDeclaredField("marmotRuntime")
            field.isAccessible = true
            field.set(state, AppMarmotRuntime("test", nativeProxy()))
        }
    }

    @Suppress("CyclomaticComplexMethod")
    private fun nativeProxy(): MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, args ->
            when (method.name.substringBefore('-')) {
                "automaticFetchPolicy" -> {
                    val account = args!![0] as String
                    readGate?.let { gate ->
                        if (account == ACCOUNT_A) {
                            readStarted?.complete(Unit)
                            kotlinx.coroutines.runBlocking { gate.await() }
                        }
                    }
                    if (failPolicyRead) error("policy read failed")
                    policies.getValue(account)
                }
                "setAutomaticFetchPolicy" -> {
                    policyWriteGate?.let { gate ->
                        policyWriteStarted?.complete(Unit)
                        kotlinx.coroutines.runBlocking { gate.await() }
                        policyWriteGate = null
                    }
                    if (failAudienceWrite) error("policy write failed")
                    policies[args!![0] as String] = args[1] as AutomaticFetchPolicyFfi
                    Unit
                }
                "trustedFetchSenders" -> {
                    trustedReadCalls.incrementAndGet()
                    if (failTrustedRead) error("trusted senders read failed")
                    trusted.getValue(args!![0] as String).toList()
                }
                "setTrustedFetchSender" -> {
                    writeGate?.let { gate ->
                        writeStarted?.complete(Unit)
                        kotlinx.coroutines.runBlocking { gate.await() }
                        writeGate = null
                    }
                    if (failSenderWrite) error("trusted sender write failed")
                    val set = trusted.getValue(args!![0] as String)
                    val hex = args[1] as String
                    if (args[2] as Boolean) set.add(hex) else set.remove(hex)
                    if (commitBeforeThrowSenderWrite) error("committed before post-write failure")
                    Unit
                }
                "clearTrustedFetchSenders" -> {
                    if (failClearAll) error("clear trusted senders failed")
                    trusted.getValue(args!![0] as String).clear()
                    Unit
                }
                "toString" -> "TrustedFetchNativeProxy"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                else -> error("Unexpected native method: ${method.name}")
            }
        } as MarmotInterface

    private companion object {
        const val ACCOUNT_A = "account-a"
        const val ACCOUNT_B = "account-b"
        val SELF_A_HEX = "11".repeat(32)
        val SELF_B_HEX = "22".repeat(32)
        val ALICE_HEX = "aa".repeat(32)
        val BOB_HEX = "bb".repeat(32)

        fun defaultPolicy(audience: AutoFetchSenderAudienceFfi) =
            AutomaticFetchPolicyFfi(
                images = AutoFetchNetworkRuleFfi.ALWAYS,
                videos = AutoFetchNetworkRuleFfi.UNMETERED_ONLY,
                audio = AutoFetchNetworkRuleFfi.ALWAYS,
                files = AutoFetchNetworkRuleFfi.NEVER,
                remoteAvatars = AutoFetchNetworkRuleFfi.ALWAYS,
                senderAudience = audience,
                hostPolicy = AutoFetchHostPolicyFfi.TRUSTED_SERVERS_ONLY,
            )
    }
}
