package dev.ipf.whitenoise.android.ui.onboarding.setup

import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.OnboardingActionFfi
import dev.ipf.marmotkit.OnboardingSnapshotFfi
import dev.ipf.marmotkit.OnboardingStatusFfi
import dev.ipf.marmotkit.OnboardingStepFfi
import dev.ipf.whitenoise.android.core.MarmotClient
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED

/**
 * Default setups hand MDK the public indexers so approved relay lists also publish to them, while restricted setups
 * (requested or saved) pass only White Noise relays and replace stale saved indexer lists on first run.
 */
class SetupDiscoveryRelaysTest {
    private val calls = mutableListOf<Pair<String, List<Any?>>>()

    /** A default setup hands MDK the full discovery list including the five public indexers to publish repairs to. */
    @Test fun defaultSetupHandsMdkThePublicIndexers() {
        val options = setupOptions(selectedRelaysOnly = false)
        assertEquals(MarmotClient.discoveryRelays, options.discoveryRelays)
        assertEquals(PUBLIC_INDEXERS, PUBLIC_INDEXERS.filter { it in options.discoveryRelays })
    }

    /** Restricted setup options — whether from the request or MDK's saved choice — never name the public indexers. */
    @Test fun restrictedSetupNeverNamesThePublicIndexers() {
        for (options in listOf(
            setupOptions(selectedRelaysOnly = true),
            setupOptions(selectedRelaysOnly = false, restrictDiscovery = true),
        )) {
            assertEquals(MarmotClient.bootstrapRelays, options.discoveryRelays)
            assertEquals(emptyList<String>(), options.discoveryRelays.filter { it in PUBLIC_INDEXERS })
        }
    }

    /** Only a freshly created/reset all-PENDING attempt with no proposal counts as a fresh setup attempt. */
    @Test fun freshAttemptRequiresAllPendingStepsWithoutAProposal() {
        val inProgress = setupSnapshot()
        assertFalse(inProgress.isFreshSetupAttempt())
        val fresh =
            inProgress.copy(
                steps = inProgress.steps.map { it.copy(status = OnboardingStatusFfi.PENDING) },
                proposal = null,
            )
        assertTrue(fresh.isFreshSetupAttempt())
        assertFalse(fresh.copy(ready = true).isFreshSetupAttempt())
        assertFalse(fresh.copy(cancellationPending = true).isFreshSetupAttempt())
        assertFalse(fresh.copy(proposal = refusedPublicationSnapshot().proposal).isFreshSetupAttempt())
    }

    /**
     * The sign-in that turns the choice on replaces a saved list, which an earlier build saved with the indexers,
     * before its checks run, and only on that mount's first run.
     */
    @Test fun restrictedSignInReplacesTheSavedDiscoveryListOnce() =
        runTest {
            val native = native("sign-in", restricted = true)
            val client = MarmotAccountSetupClient(native, "sign-in", replaceSavedDiscovery = true)
            client.run()
            client.run()
            assertEquals(
                listOf(
                    "setOnboardingDiscoveryRelays" to listOf("sign-in", MarmotClient.bootstrapRelays),
                    "runOnboarding" to listOf("sign-in"),
                ),
                calls.filter { it.first in RUNS },
            )
        }

    /**
     * A restricted setup resumed after a restart, with no new sign-in, runs as saved, so a discovery relay the person
     * entered with Try another discovery relay is still asked.
     */
    @Test fun resumedRestrictedSetupKeepsAnEnteredDiscoveryRelay() =
        runTest {
            MarmotAccountSetupClient(native("resumed", restricted = true), "resumed").run()
            assertEquals(listOf("runOnboarding"), runs())
        }

    /** A choice MDK cannot read never replaces the list, so one failed read cannot turn the indexers off. */
    @Test fun unreadableChoiceNeverReplacesTheSavedList() =
        runTest {
            MarmotAccountSetupClient(native("unreadable", restricted = null), "unreadable").run()
            assertEquals(listOf("runOnboarding"), runs())
        }

    /** A default sign-in runs the saved setup as saved. */
    @Test fun defaultSignInRunsTheSavedSetup() =
        runTest {
            MarmotAccountSetupClient(native("open", restricted = false), "open").run()
            assertEquals(listOf("runOnboarding"), runs())
        }

    /**
     * The restricted sign-in replaces the list even under an unapproved proposal, which MDK discards, as it does when a
     * finished setup signs in again. Kept on a setup an earlier build saved, approving it would still ask the indexers.
     */
    @Test fun restrictedSignInDiscardsAnUnapprovedProposal() =
        runTest {
            val native = native("proposal", restricted = true, saved = refusedPublicationSnapshot())
            MarmotAccountSetupClient(native, "proposal", replaceSavedDiscovery = true).run()
            assertEquals(listOf("setOnboardingDiscoveryRelays"), runs())
        }

    /** When MDK refuses the replacement, for example once a repair is approved, the saved setup runs as before. */
    @Test fun refusedReplacementFallsBackToTheSavedSetup() =
        runTest {
            val native = native("refused", restricted = true, refuse = true)
            MarmotAccountSetupClient(native, "refused", replaceSavedDiscovery = true).run()
            assertEquals(listOf("setOnboardingDiscoveryRelays", "runOnboarding"), runs())
        }

    /**
     * A manual discovery-relay edit clears a pending initial replacement even if the first run threw, so a later
     * reconnect never overwrites the relay the person entered.
     */
    @Test fun manualDiscoveryRelayEditClearsPendingReplacement() =
        runTest {
            var failFirstReplace = true
            val done = setupSnapshot(ready = true)
            val customRelays = listOf("wss://custom.example")
            val native =
                Proxy.newProxyInstance(
                    MarmotInterface::class.java.classLoader,
                    arrayOf(MarmotInterface::class.java),
                ) { proxy, method, arguments ->
                    val args = arguments.orEmpty().filterNot { it is Continuation<*> }
                    calls += method.name to args
                    when (method.name) {
                        "setOnboardingDiscoveryRelays" ->
                            if (failFirstReplace) {
                                failFirstReplace = false
                                fail(arguments.last(), MarmotKitException.Runtime("transient failure"))
                            } else {
                                done
                            }
                        "runOnboarding" -> done
                        "toString" -> "SetupDiscoveryManualEditFake"
                        "hashCode" -> System.identityHashCode(proxy)
                        "equals" -> proxy === args.firstOrNull()
                        else -> error("unexpected native call ${method.name}")
                    }
                } as MarmotInterface
            val client = MarmotAccountSetupClient(native, "manual", replaceSavedDiscovery = true)
            assertTrue(runCatching { client.run() }.isFailure)
            client.execute(
                SetupRequest(
                    revision = 3uL,
                    step = OnboardingStepFfi.PROFILE,
                    action = OnboardingActionFfi.EDIT_DISCOVERY_RELAYS,
                    readRelays = customRelays,
                ),
            )
            client.run()
            assertEquals(
                listOf(
                    "setOnboardingDiscoveryRelays" to listOf("manual", MarmotClient.bootstrapRelays),
                    "setOnboardingDiscoveryRelays" to listOf("manual", customRelays),
                    "runOnboarding" to listOf("manual"),
                ),
                calls.filter { it.first in RUNS },
            )
        }

    /** The native setup runs this test asked for, in order. */
    private fun runs() = calls.map { it.first }.filter { it in RUNS }

    /**
     * A MarmotKit fake for [account] whose saved choice is [restricted] (null fails the read), whose saved setup is
     * [saved], and which refuses a new discovery list when [refuse] is set. Every call is recorded.
     */
    private fun native(
        account: String,
        restricted: Boolean?,
        saved: OnboardingSnapshotFfi = setupSnapshot(),
        refuse: Boolean = false,
    ): MarmotInterface {
        val done = setupSnapshot(ready = true)
        val handler =
            InvocationHandler { proxy, method, arguments ->
                val args = arguments.orEmpty().filterNot { it is Continuation<*> }
                calls += method.name to args
                when (method.name) {
                    "accountSelectedRelaysOnly" -> checkNotNull(restricted) { "unreadable choice" }
                    "onboardingSnapshot" -> saved
                    "setOnboardingDiscoveryRelays" ->
                        if (refuse) refuse(arguments.last()) else done
                    "runOnboarding" -> done
                    "toString" -> "SetupDiscoveryFake($account)"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args.firstOrNull()
                    else -> error("unexpected native call ${method.name}")
                }
            }
        return Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
            handler,
        ) as MarmotInterface
    }

    /** Fails the suspended native call through its continuation, as a Kotlin suspend function throws. */
    private fun refuse(continuation: Any?): Any = fail(continuation, MarmotKitException.OnboardingActionUnavailable())

    /** Fails the suspended native call with [error] through its continuation. */
    private fun fail(
        continuation: Any?,
        error: Throwable,
    ): Any {
        @Suppress("UNCHECKED_CAST")
        val resume = continuation as Continuation<Any?>
        resume.resumeWith(Result.failure(error))
        return COROUTINE_SUSPENDED
    }

    private companion object {
        val RUNS = setOf("setOnboardingDiscoveryRelays", "runOnboarding")
        val PUBLIC_INDEXERS =
            listOf(
                "wss://purplepag.es",
                "wss://relay.vertexlab.io",
                "wss://nos.lol",
                "wss://relay.ditto.pub",
                "wss://relay.primal.net",
            )
    }
}
