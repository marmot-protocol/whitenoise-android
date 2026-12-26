package dev.ipf.whitenoise.android.core

import dev.ipf.whitenoise.android.appMainKotlinFiles
import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.mainSource
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Invariant gate for #3547: every Android-owned HTTP, WebSocket, and DNS call outside MDK routes through
 * [AppNetworkPolicy] and [AppNetworkTransport], and `WhiteNoiseApplication.onCreate` binds the policy at startup.
 */
class AndroidNetworkProxyCoverageTest {
    /** Verifies `WhiteNoiseApplication.onCreate` attaches `AppNetworkPolicy` before background work runs. */
    @Test
    fun applicationOnCreateAttachesAppNetworkPolicy() {
        val onCreate = mainSource("WhiteNoiseApplication.kt").functionBody("onCreate")
        assertTrue(
            "WhiteNoiseApplication.onCreate must attach AppNetworkPolicy",
            "AppNetworkPolicy" in onCreate && ".attach(this)" in onCreate,
        )
    }

    /** Verifies every production OkHttpClient construction applies `applyAppNetworkPolicy`. */
    @Test
    fun everyProductionOkHttpBuilderAppliesAppNetworkPolicy() {
        val builderPattern = Regex("""OkHttpClient\s*\.\s*Builder\s*\(""")
        val directCtorPattern = Regex("""\bOkHttpClient\s*\(\s*\)""")
        val builders =
            allProductionKotlinFiles().filter { file ->
                val text = file.readText()
                file.name != "AppNetworkTransport.kt" &&
                    (builderPattern.containsMatchIn(text) || directCtorPattern.containsMatchIn(text))
            }
        assertTrue("Expected production OkHttpClient builders to cover", builders.size >= 4)
        val offenders =
            builders.mapNotNull { file ->
                val text = file.readText()
                val hasDirectCtor = directCtorPattern.containsMatchIn(text)
                if (hasDirectCtor || ".applyAppNetworkPolicy(" !in text) file.invariantSeparatorsPath else null
            }
        assertTrue(
            "Every production OkHttpClient must call applyAppNetworkPolicy(): $offenders",
            offenders.isEmpty(),
        )
    }

    /** Verifies no production source opens URL connections or resolves local DNS outside the approved chokepoints. */
    @Test
    fun noUnguardedUrlConnectionsOrDirectDnsCallsExistOutsideChokepoints() {
        val allowedOpenConnection = setOf("AppNetworkTransport.kt")
        val allowedLocalDns = setOf("AppNetworkTransport.kt", "RelayUrlPolicy.kt")

        val openConnectionOffenders =
            allProductionKotlinFiles().mapNotNull { file ->
                if (file.name in allowedOpenConnection) return@mapNotNull null
                if (".openConnection(" in file.readText()) file.invariantSeparatorsPath else null
            }
        assertTrue(
            "Production openConnection() calls must route through AppNetworkTransport: $openConnectionOffenders",
            openConnectionOffenders.isEmpty(),
        )

        val localDnsOffenders =
            allProductionKotlinFiles().mapNotNull { file ->
                if (file.name in allowedLocalDns) return@mapNotNull null
                if ("InetAddress.getAllByName(" in file.readText()) file.invariantSeparatorsPath else null
            }
        assertTrue(
            "Production InetAddress.getAllByName() must use AppNetworkTransport or RelayUrlPolicy: $localDnsOffenders",
            localDnsOffenders.isEmpty(),
        )

        val safeHttpsGet = mainSource("core/SafeHttpsGet.kt")
        assertTrue("AppNetworkTransport.resolveHost(" in safeHttpsGet)
        assertTrue("AppNetworkTransport.openHttpsConnection(" in safeHttpsGet)

        val relayResolve = mainSource("state/RelayUrlPolicy.kt").functionBody("relayUrlResolveTimeCheckResult")
        assertTrue("AppNetworkPolicy.currentRoute().skipsLocalRelayDns" in relayResolve)
    }

    private fun allProductionKotlinFiles(): List<File> {
        val zapstoreFiles =
            appModuleFile("src/zapstore/java")
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .toList()
        return (appMainKotlinFiles() + zapstoreFiles).sortedBy { it.invariantSeparatorsPath }
    }
}
