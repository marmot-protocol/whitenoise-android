package dev.ipf.whitenoise.android.core

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.NetworkCheckOutcomeFfi
import dev.ipf.marmotkit.NetworkModeFfi
import dev.ipf.marmotkit.NetworkPolicyFfi
import dev.ipf.marmotkit.checkNetworkPolicy
import dev.ipf.marmotkit.loadNetworkPolicy
import dev.ipf.marmotkit.setNetworkPolicy
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID

/**
 * Verifies the packaged MarmotKit network-policy FFI on Android: saving and reloading Tor/SOCKS5
 * policies, rejecting hostname endpoints, and probing unreachable loopback proxies.
 */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class NetworkPolicyFfiIntegrationTest {
    /** Saving Tor and authenticated SOCKS5 policies round-trips through Android storage and clears on direct reset. */
    @Test
    fun packagedMdkSavesReloadsAndResetsNetworkPolicy() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        MarmotAndroid.initialize(context)
        val rootDir = File(context.cacheDir, "network-policy-ffi-${UUID.randomUUID()}").apply { mkdirs() }
        val keychainService = "dev.ipf.whitenoise.android.netpolicy.test.${UUID.randomUUID()}"
        try {
            val torPolicy =
                NetworkPolicyFfi(
                    mode = NetworkModeFfi.REQUIRED,
                    proxyEndpoint = "127.0.0.1:9050",
                    username = "",
                    password = "",
                    torEgress = true,
                )
            setNetworkPolicy(rootDir.absolutePath, keychainService, torPolicy)
            val savedTor = checkNotNull(loadNetworkPolicy(rootDir.absolutePath))
            assertEquals(NetworkModeFfi.REQUIRED, savedTor.mode)
            assertEquals("127.0.0.1:9050", savedTor.proxyEndpoint)
            assertTrue(savedTor.torEgress)
            assertFalse(savedTor.authenticated)

            val authSocksPolicy =
                NetworkPolicyFfi(
                    mode = NetworkModeFfi.REQUIRED,
                    proxyEndpoint = "127.0.0.1:1080",
                    username = "proxyuser",
                    password = "proxypassword",
                    torEgress = false,
                )
            setNetworkPolicy(rootDir.absolutePath, keychainService, authSocksPolicy)
            val savedAuth = checkNotNull(loadNetworkPolicy(rootDir.absolutePath))
            assertEquals(NetworkModeFfi.REQUIRED, savedAuth.mode)
            assertEquals("127.0.0.1:1080", savedAuth.proxyEndpoint)
            assertFalse(savedAuth.torEgress)
            assertTrue(savedAuth.authenticated)

            val directPolicy =
                NetworkPolicyFfi(
                    mode = NetworkModeFfi.OFF,
                    proxyEndpoint = "",
                    username = "",
                    password = "",
                    torEgress = false,
                )
            setNetworkPolicy(rootDir.absolutePath, keychainService, directPolicy)
            val savedDirect = checkNotNull(loadNetworkPolicy(rootDir.absolutePath))
            assertEquals(NetworkModeFfi.OFF, savedDirect.mode)
            assertFalse(savedDirect.authenticated)
        } finally {
            runCatching {
                setNetworkPolicy(
                    rootDir.absolutePath,
                    keychainService,
                    NetworkPolicyFfi(NetworkModeFfi.OFF, "", "", "", false),
                )
            }
            rootDir.deleteRecursively()
        }
    }

    /** Packaged MDK rejects hostname proxy endpoints and reports unreachable loopback proxies cleanly. */
    @Test
    fun packagedMdkRejectsHostnameEndpointAndProbesUnreachableLoopbackProxy() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        MarmotAndroid.initialize(context)
        val rootDir = File(context.cacheDir, "network-policy-invalid-${UUID.randomUUID()}").apply { mkdirs() }
        val keychainService = "dev.ipf.whitenoise.android.netpolicy.invalid.${UUID.randomUUID()}"
        try {
            val hostnamePolicy =
                NetworkPolicyFfi(
                    mode = NetworkModeFfi.REQUIRED,
                    proxyEndpoint = "proxy.example:1080",
                    username = "",
                    password = "",
                    torEgress = false,
                )
            val failure =
                runCatching { setNetworkPolicy(rootDir.absolutePath, keychainService, hostnamePolicy) }
                    .exceptionOrNull()
            assertTrue(
                "Expected InvalidNetworkPolicy for hostname proxy endpoint, got $failure",
                failure is MarmotKitException.InvalidNetworkPolicy,
            )

            val closedPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
            val probeOutcome =
                checkNetworkPolicy(
                    NetworkPolicyFfi(
                        mode = NetworkModeFfi.REQUIRED,
                        proxyEndpoint = "127.0.0.1:$closedPort",
                        username = "",
                        password = "",
                        torEgress = true,
                    ),
                )
            assertEquals(NetworkCheckOutcomeFfi.PROXY_UNREACHABLE, probeOutcome)
        } finally {
            rootDir.deleteRecursively()
        }
    }
}
