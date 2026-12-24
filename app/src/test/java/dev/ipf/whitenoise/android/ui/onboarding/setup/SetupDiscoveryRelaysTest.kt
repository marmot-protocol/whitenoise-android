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
