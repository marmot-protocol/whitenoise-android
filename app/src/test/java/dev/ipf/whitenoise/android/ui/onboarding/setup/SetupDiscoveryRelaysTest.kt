package dev.ipf.whitenoise.android.ui.onboarding.setup

import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.OnboardingSnapshotFfi
import dev.ipf.whitenoise.android.core.MarmotClient
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED

/**
 * Setup never names the public indexers as its own discovery relays, because MDK saves them with the setup and keeps
 * asking them after the account is restricted. MDK adds the indexers itself for unrestricted accounts.
 */
class SetupDiscoveryRelaysTest {
    private val calls = mutableListOf<Pair<String, List<Any?>>>()

    /**
     * Neither request names the indexers. A default setup that is resumed after the choice is turned on, and a default
     * sign-in after a cancelled restricted setup, both reuse or send these lists.
     */
    @Test fun newSetupsNeverNameThePublicIndexers() {
        for (restricted in listOf(false, true)) {
            val options = setupOptions(selectedRelaysOnly = restricted)
            assertEquals(MarmotClient.bootstrapRelays, options.discoveryRelays)
            assertEquals(emptyList<String>(), options.discoveryRelays.filter { it in PUBLIC_INDEXERS })
        }
    }

    /**
     * A restricted account's saved setup, which an earlier build saved with the indexers, gets the White Noise relays
     * before its checks run, and only once in this process.
     */
    @Test fun restrictedRunReplacesALegacySavedDiscoveryListOnce() =
        runTest {
            val native = native(account = "legacy-restricted", restricted = true)
            MarmotAccountSetupClient(native, "legacy-restricted").run()
            MarmotAccountSetupClient(native, "legacy-restricted").run()
            assertEquals(
                listOf(
                    "setOnboardingDiscoveryRelays" to listOf("legacy-restricted", MarmotClient.bootstrapRelays),
                    "runOnboarding" to listOf("legacy-restricted"),
                ),
                calls.filter { it.first in RUNS },
            )
        }

    /** An unreadable choice counts as restricted, as it does in MDK. */
    @Test fun unreadableChoiceAlsoReplacesTheSavedList() =
        runTest {
            val native = native(account = "unreadable", restricted = null)
            MarmotAccountSetupClient(native, "unreadable").run()
            assertEquals(listOf("setOnboardingDiscoveryRelays"), calls.map { it.first }.filter { it in RUNS })
        }

    /** An unrestricted account's saved setup runs as saved. */
    @Test fun unrestrictedRunKeepsTheSavedList() =
        runTest {
            MarmotAccountSetupClient(native(account = "open", restricted = false), "open").run()
            assertEquals(listOf("runOnboarding"), calls.map { it.first }.filter { it in RUNS })
        }

    /** A pending decision is kept: replacing the list would throw away the proposal the person is reviewing. */
    @Test fun pendingProposalIsNotDiscarded() =
        runTest {
            val native = native(account = "proposal", restricted = true, saved = refusedPublicationSnapshot())
            MarmotAccountSetupClient(native, "proposal").run()
            assertEquals(listOf("runOnboarding"), calls.map { it.first }.filter { it in RUNS })
        }

    /** When MDK refuses the replacement, for example once publication has started, the saved setup runs as before. */
    @Test fun refusedReplacementFallsBackToTheSavedSetup() =
        runTest {
            val native = native(account = "refused", restricted = true, refuse = true)
            MarmotAccountSetupClient(native, "refused").run()
            assertEquals(
                listOf("setOnboardingDiscoveryRelays", "runOnboarding"),
                calls.map { it.first }.filter { it in RUNS },
            )
        }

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
    private fun refuse(continuation: Any?): Any {
        @Suppress("UNCHECKED_CAST")
        val resume = continuation as Continuation<Any?>
        resume.resumeWith(Result.failure(MarmotKitException.OnboardingActionUnavailable()))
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
