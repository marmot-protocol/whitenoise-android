package dev.ipf.whitenoise.android.state

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AttachmentDownloadPolicyFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.Nip46SessionFfi
import dev.ipf.marmotkit.Nip46StateFfi
import dev.ipf.marmotkit.Nip46StatusFfi
import dev.ipf.marmotkit.NoPointer
import dev.ipf.marmotkit.OnboardingOptionsFfi
import dev.ipf.marmotkit.OnboardingSnapshotFfi
import dev.ipf.marmotkit.OnboardingStatusFfi
import dev.ipf.marmotkit.OnboardingSubscription
import dev.ipf.whitenoise.android.amber.AMBER_CERT
import dev.ipf.whitenoise.android.amber.AmberPublicKeyResult
import dev.ipf.whitenoise.android.amber.Nip55
import dev.ipf.whitenoise.android.amber.installSigner
import dev.ipf.whitenoise.android.core.MarmotClient
import dev.ipf.whitenoise.android.ui.onboarding.setup.setupSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

private val SIGN_IN_ACCOUNT_HEX = "dd".repeat(32)
private const val SIGN_IN_NSEC = "nsec1qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqq"
private const val SIGN_IN_TIMEOUT_MS = 3_000L

/**
 * Verifies how nsec, Amber and NIP-46 sign-ins choose discovery relays when the request is default (`false`)
 * versus when MDK already keeps the account restricted (`accountSelectedRelaysOnly == true`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SetupDiscoverySignInTest {
    /** Clears shared preferences so remembered remote-signer flags do not leak between tests. */
    @After
    fun clearPrefs() {
        ApplicationProvider
            .getApplicationContext<Context>()
            .getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    /** Default sign-in for a brand-new or unrestricted account hands MDK the public indexers to publish to. */
    @Test
    fun defaultSignInForUnrestrictedAccountHandsMdkThePublicIndexers() =
        runBlocking {
            val nsec = Fixture(savedRestricted = false, freshAttempt = true)
            val nsecUnreadable = Fixture(savedRestricted = null, freshAttempt = true)
            val amber = Fixture(savedRestricted = null, freshAttempt = true)
            val nip46 = Fixture(savedRestricted = false, freshAttempt = true)
            val nip46Unreadable = Fixture(savedRestricted = null, freshAttempt = true)
            try {
                runOnMain { nsec.state.identityImport.importIdentity(SIGN_IN_NSEC) }
                runOnMain { nsecUnreadable.state.identityImport.importIdentity(SIGN_IN_NSEC) }
                runOnMain { amber.state.identityImport.loginWithAmber() }
                runOnMain {
                    nip46.state.loginWithRemoteSigner(
                        allocateNip46Session(),
                        nip46.marmot,
                        accountIdHex = SIGN_IN_ACCOUNT_HEX,
                    )
                }
                runOnMain {
                    nip46Unreadable.state.loginWithRemoteSigner(
                        allocateNip46Session(),
                        nip46Unreadable.marmot,
                    )
                }
                val optionsList =
                    listOf(
                        nsec.callArguments.getValue("beginOnboarding")[1] as OnboardingOptionsFfi,
                        nsecUnreadable.callArguments.getValue("beginOnboarding")[1] as OnboardingOptionsFfi,
                        amber.callArguments.getValue("beginExternalSignerOnboarding")[2] as OnboardingOptionsFfi,
                        nip46.callArguments.getValue("beginNip46Onboarding")[1] as OnboardingOptionsFfi,
                        nip46Unreadable.callArguments.getValue("beginNip46Onboarding")[1] as OnboardingOptionsFfi,
                    )
                for (options in optionsList) {
                    assertEquals(MarmotClient.discoveryRelays, options.discoveryRelays)
                    assertTrue("wss://purplepag.es" in options.discoveryRelays)
                }
                for (fixture in listOf(nsec, nsecUnreadable, amber, nip46, nip46Unreadable)) {
                    fixture.awaitSetupRun()
                    assertTrue(fixture.calls.contains("runOnboarding"))
                    assertFalse(fixture.calls.contains("setOnboardingDiscoveryRelays"))
                }
            } finally {
                listOf(nsec, nsecUnreadable, amber, nip46, nip46Unreadable).forEach {
                    runOnMain { it.state.accountSetup.close() }
                }
            }
        }

    /**
     * After a restricted setup is cancelled, a default sign-in still keeps the account off the public indexers:
     * Amber and NIP-46 pass only White Noise relays into begin, and nsec (or NIP-46 without a pre-known account ID)
     * narrows the fresh attempt before running.
     */
    @Test
    fun defaultSignInAfterCancelledRestrictedSetupStaysOffPublicIndexers() =
        runBlocking {
            val nsec = Fixture(savedRestricted = true, freshAttempt = true)
            val amber = Fixture(savedRestricted = true, freshAttempt = true)
            val nip46 = Fixture(savedRestricted = true, freshAttempt = true)
            val nip46NoHint = Fixture(savedRestricted = true, freshAttempt = true)
            try {
                runOnMain { nsec.state.identityImport.importIdentity(SIGN_IN_NSEC) }
                runOnMain { amber.state.identityImport.loginWithAmber() }
                runOnMain {
                    nip46.state.loginWithRemoteSigner(
                        allocateNip46Session(),
                        nip46.marmot,
                        accountIdHex = SIGN_IN_ACCOUNT_HEX,
                    )
                }
                runOnMain {
                    nip46NoHint.state.loginWithRemoteSigner(
                        allocateNip46Session(),
                        nip46NoHint.marmot,
                    )
                }
                val amberOptions =
                    amber.callArguments.getValue("beginExternalSignerOnboarding")[2] as OnboardingOptionsFfi
                val nip46Options = nip46.callArguments.getValue("beginNip46Onboarding")[1] as OnboardingOptionsFfi
                assertEquals(MarmotClient.bootstrapRelays, amberOptions.discoveryRelays)
                assertEquals(MarmotClient.bootstrapRelays, nip46Options.discoveryRelays)
                for (fixture in listOf(nsec, amber, nip46, nip46NoHint)) {
                    fixture.awaitSetupRun()
                    assertTrue(fixture.calls.contains("setOnboardingDiscoveryRelays"))
                    assertEquals(
                        MarmotClient.bootstrapRelays,
                        fixture.callArguments.getValue("setOnboardingDiscoveryRelays")[1],
                    )
                }
            } finally {
                listOf(nsec, amber, nip46, nip46NoHint).forEach { runOnMain { it.state.accountSetup.close() } }
            }
        }

    /**
     * If a fresh default nsec sign-in to an already-restricted account is interrupted before its controller mounts,
     * resuming it through `routeIfPending` still narrows its discovery list before running; resuming an in-progress
     * restricted setup keeps any relay the person entered.
     */
    @Test
    fun interruptedFreshDefaultNsecSignInNarrowsOnResumeWhileInProgressKeepsSavedRelays() =
        runBlocking {
            val interrupted = Fixture(savedRestricted = true, freshAttempt = true)
            val inProgress = Fixture(savedRestricted = true, freshAttempt = false)
            try {
                var allowMount = true
                interrupted.onBeginOnboarding = { allowMount = false }
                assertTrue(
                    runCatching {
                        runOnMain {
                            interrupted.state.accountSetup.begin(SIGN_IN_NSEC, mayBegin = { allowMount })
                        }
                    }.isFailure,
                )
                assertFalse(interrupted.calls.contains("setOnboardingDiscoveryRelays"))
                assertFalse(interrupted.calls.contains("runOnboarding"))

                runOnMain { interrupted.state.accountSetup.routeIfPending(SIGN_IN_ACCOUNT_HEX) }
                interrupted.awaitSetupRun()
                assertTrue(interrupted.calls.contains("setOnboardingDiscoveryRelays"))
                assertEquals(
                    MarmotClient.bootstrapRelays,
                    interrupted.callArguments.getValue("setOnboardingDiscoveryRelays")[1],
                )

                runOnMain { inProgress.state.accountSetup.routeIfPending(SIGN_IN_ACCOUNT_HEX) }
                inProgress.awaitSetupRun()
                assertTrue(inProgress.calls.contains("runOnboarding"))
                assertFalse(inProgress.calls.contains("setOnboardingDiscoveryRelays"))
            } finally {
                listOf(interrupted, inProgress).forEach { runOnMain { it.state.accountSetup.close() } }
            }
        }

    /**
     * A default sign-in to an already-started restricted setup keeps any discovery relay the person entered,
     * instead of overwriting it with bootstrap relays.
     */
    @Test
    fun defaultSignInToInProgressRestrictedSetupPreservesEnteredDiscoveryRelay() =
        runBlocking {
            val nsec = Fixture(savedRestricted = true, freshAttempt = false)
            val amber = Fixture(savedRestricted = true, freshAttempt = false)
            val nip46 = Fixture(savedRestricted = true, freshAttempt = false)
            try {
                runOnMain { nsec.state.identityImport.importIdentity(SIGN_IN_NSEC) }
                runOnMain { amber.state.identityImport.loginWithAmber() }
                runOnMain {
                    nip46.state.loginWithRemoteSigner(
                        allocateNip46Session(),
                        nip46.marmot,
                        accountIdHex = SIGN_IN_ACCOUNT_HEX,
                    )
                }
                for (fixture in listOf(nsec, amber, nip46)) {
                    fixture.awaitSetupRun()
                    assertTrue(fixture.calls.contains("runOnboarding"))
                    assertFalse(fixture.calls.contains("setOnboardingDiscoveryRelays"))
                }
            } finally {
                listOf(nsec, amber, nip46).forEach { runOnMain { it.state.accountSetup.close() } }
            }
        }

    /** Runs [block] on Main.immediate while pumping Robolectric's looper across IO hops. */
    private suspend fun <T> runOnMain(block: suspend () -> T): T =
        coroutineScope {
            val call = async(Dispatchers.Main.immediate) { withTimeout(SIGN_IN_TIMEOUT_MS) { block() } }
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

    /** Allocates a ready inert [Nip46SessionFfi] without native resources for proxy handoff verification. */
    private fun allocateNip46Session(): Nip46SessionFfi = allocateInstance(InertNip46Session::class.java)

    /** Allocates an instance of [type] without running its native UniFFI cleaner constructor. */
    private fun <T> allocateInstance(type: Class<T>): T {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        @Suppress("UNCHECKED_CAST")
        return unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, type) as T
    }

    /** Native fake recording setup options and runs for a saved choice of [savedRestricted] (null throws unknown). */
    private class Fixture(
        private val savedRestricted: Boolean?,
        freshAttempt: Boolean,
    ) {
        val calls = ConcurrentLinkedQueue<String>()
        val callArguments = ConcurrentHashMap<String, List<Any?>>()
        var onBeginOnboarding: (() -> Unit)? = null
        private val existing = AccountSummaryFfi("existing", "aa".repeat(32), true, false, false, true, false)
        private val base = setupSnapshot(actions = emptyList()).copy(accountIdHex = SIGN_IN_ACCOUNT_HEX)
        private val pending: OnboardingSnapshotFfi =
            if (freshAttempt) {
                base.copy(steps = base.steps.map { it.copy(status = OnboardingStatusFfi.PENDING) }, proposal = null)
            } else {
                base
            }

        val marmot: MarmotInterface =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { proxy, method, arguments ->
                val name = method.name.substringBefore('-')
                // Arguments first, so a test that sees the call name can always read them.
                arguments?.let { callArguments[name] = it.toList() }
                calls += name
                when (name) {
                    "accountIdHex" -> SIGN_IN_ACCOUNT_HEX
                    "beginOnboarding" -> {
                        onBeginOnboarding?.invoke()
                        pending
                    }
                    "beginExternalSignerOnboarding", "beginNip46Onboarding" -> pending
                    "accountSelectedRelaysOnly" ->
                        savedRestricted ?: throw MarmotKitException.Runtime("unknown account")
                    "listAccounts" -> listOf(existing)
                    "attachmentDownloadPolicy" -> AttachmentDownloadPolicyFfi(true, 2_000uL, 300uL, 40uL)
                    "automaticFetchPolicy" -> NativeFetchPolicyFixture().policy
                    "setAutomaticFetchPolicy" -> Unit
                    "beginNetworkClassUpdate" -> "fixture-generation"
                    "setRuntimeNetworkClass" -> true
                    "accountUnreadSummary", "chatList" -> emptyList<Any>()
                    "onboardingRecoveryRequired" -> false
                    "onboardingSnapshot" -> pending
                    "subscribeOnboarding" -> subscription()
                    "runOnboarding", "setOnboardingDiscoveryRelays" -> pending
                    "toString" -> "SetupDiscoverySignInFake"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === arguments?.firstOrNull()
                    else -> error("Unexpected Marmot call: $name")
                }
            } as MarmotInterface

        val state: WhiteNoiseAppState

        init {
            val context = ApplicationProvider.getApplicationContext<Context>()
            Nip55.clearAllSignerPackages(context)
            context.installSigner(Nip55.AMBER_PACKAGE, AMBER_CERT)
            state =
                WhiteNoiseAppState(
                    context = context,
                    draftStore = DraftStore.forContext(context),
                    accountIdHexResolver = { null },
                    accounts = listOf(existing),
                    activeAccountRef = existing.label,
                    initialMarmotRuntime = AppMarmotRuntime("test", marmot),
                    profileReader = { null },
                    profileRefreshRequest = {},
                    notificationReceiverTimeoutMillis = { 100L },
                )
            state.amberPublicKeyRequest = { AmberPublicKeyResult("npub1reported", Nip55.AMBER_PACKAGE) }
        }

        /** Waits until the mounted setup controller runs either `runOnboarding` or `setOnboardingDiscoveryRelays`. */
        suspend fun awaitSetupRun() =
            withTimeout(SIGN_IN_TIMEOUT_MS) {
                while (!calls.contains("runOnboarding") && !calls.contains("setOnboardingDiscoveryRelays")) {
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1L))
                    delay(1L)
                }
            }

        /** Creates an inert subscription holding [pending] without allocating native memory. */
        private fun subscription(): OnboardingSubscription {
            val unsafeClass = Class.forName("sun.misc.Unsafe")
            val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
            val sub =
                unsafeClass
                    .getMethod("allocateInstance", Class::class.java)
                    .invoke(unsafe, InertOnboardingSubscription::class.java) as InertOnboardingSubscription
            return sub.apply { checkpoint = pending }
        }
    }

    /** Inert subscription backed by [checkpoint] with no native handle. */
    private class InertOnboardingSubscription : OnboardingSubscription(NoPointer) {
        lateinit var checkpoint: OnboardingSnapshotFfi

        /** Returns the initial snapshot captured on mount. */
        override fun snapshot() = checkpoint

        /** Ends immediately so the controller does not spin. */
        override suspend fun next(): OnboardingSnapshotFfi? = null

        /** No-op close for the inert fixture. */
        override fun close() = Unit
    }

    /** Inert NIP-46 session returning Ready status without touching native UniFFI state. */
    private class InertNip46Session : Nip46SessionFfi(NoPointer) {
        /** Returns a static Ready status for remote-signer adoption. */
        override fun status(): Nip46StatusFfi = Nip46StatusFfi(Nip46StateFfi.READY, null, null, null, 1u)
    }
}
