package dev.ipf.whitenoise.android.ui.onboarding.setup

import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.core.MarmotClient
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import java.lang.reflect.Proxy

/**
 * Default setups hand MDK the public indexers so approved relay lists also publish to them, while restricted setups
 * (requested or saved) pass only White Noise relays.
 */
class SetupDiscoveryRelaysTest {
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

    /** Native setup preference changes must not overwrite a saved repair or mark default relays as manual. */
    @Test fun explicitChangesUseOnlyTheAccountPreference() =
        runTest {
            val calls = mutableListOf<Pair<String, List<Any?>>>()
            var limited = true
            val native =
                Proxy.newProxyInstance(
                    MarmotInterface::class.java.classLoader,
                    arrayOf(MarmotInterface::class.java),
                ) { _, method, args ->
                    calls.add(method.name to args.orEmpty().toList())
                    when (method.name) {
                        "setAccountSelectedRelaysOnly" -> limited = args[1] as Boolean
                        "accountSelectedRelaysOnly" -> return@newProxyInstance limited
                        else -> error(method.name)
                    }
                    null
                } as MarmotInterface
            val client = MarmotAccountSetupClient(native, "account")
            for (choice in listOf(false, true)) {
                client.changeDirectoryRestriction(choice)
                assertEquals(choice, client.selectedRelaysOnly())
            }
            assertEquals(
                listOf(
                    "setAccountSelectedRelaysOnly" to listOf("account", false),
                    "accountSelectedRelaysOnly" to listOf("account"),
                    "setAccountSelectedRelaysOnly" to listOf("account", true),
                    "accountSelectedRelaysOnly" to listOf("account"),
                ),
                calls,
            )
        }

    private companion object {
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
