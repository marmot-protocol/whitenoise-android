package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.NetworkCheckOutcomeFfi
import dev.ipf.marmotkit.NetworkModeFfi
import dev.ipf.marmotkit.NetworkPolicyFfi
import dev.ipf.marmotkit.NetworkPolicySaveFfi
import dev.ipf.marmotkit.NetworkStatusFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.DiagnosticFormatter
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkPolicyControllerTest {
    /** Rejects hostnames, partial credentials, and oversized credentials while accepting numeric IPv6 endpoints. */
    @Test fun validateCandidateRejectsHostnamesPartialAndOversizedCredentials() {
        val hostname =
            validateCandidatePolicy(
                option = NetworkProxyOption.CustomSocks5,
                customEndpoint = "proxy.example:1080",
                username = "",
                password = "",
                customTorEgress = false,
            )
        assertEquals(
            CandidatePolicyValidation.Invalid(R.string.network_proxy_error_invalid_endpoint),
            hostname,
        )

        val partial =
            validateCandidatePolicy(
                option = NetworkProxyOption.CustomSocks5,
                customEndpoint = "127.0.0.1:1080",
                username = "alice",
                password = "",
                customTorEgress = false,
            )
        assertEquals(
            CandidatePolicyValidation.Invalid(R.string.network_proxy_error_credentials_pair),
            partial,
        )

        val tooLong =
            validateCandidatePolicy(
                option = NetworkProxyOption.CustomSocks5,
                customEndpoint = "[::1]:1080",
                username = "u".repeat(120),
                password = "p".repeat(120),
                customTorEgress = true,
            )
        assertEquals(
            CandidatePolicyValidation.Invalid(R.string.network_proxy_error_credentials_length),
            tooLong,
        )

        val validIpv6 =
            validateCandidatePolicy(
                option = NetworkProxyOption.CustomSocks5,
                customEndpoint = "[::1]:9050",
                username = "alice",
                password = "secret",
                customTorEgress = true,
            ) as CandidatePolicyValidation.Valid
        assertEquals("[::1]:9050", validIpv6.policy.proxyEndpoint)
        assertEquals("alice", validIpv6.policy.username)
        assertEquals("secret", validIpv6.policy.password)
        assertTrue(validIpv6.policy.torEgress)
    }

    /** Reflects saved Orbot policy and flags restartRequired when live and saved policies diverge. */
    @Test fun loadReflectsSavedPolicyAndPendingRestartWhenLiveDiffers() =
        runBlocking {
            val live = NetworkStatusFfi(NetworkModeFfi.OFF, null, authenticated = false, torEgress = false)
            val saved =
                NetworkStatusFfi(
                    NetworkModeFfi.REQUIRED,
                    ORBOT_DEFAULT_ENDPOINT,
                    authenticated = false,
                    torEgress = true,
                )
            val gateway = FakeNetworkPolicyGateway(installed = live, saved = saved, orbotInstalled = true)
            val controller = NetworkPolicyController(gateway)

            controller.load()

            assertTrue(controller.uiState.loaded)
            assertEquals(NetworkProxyOption.TorOrbot, controller.uiState.selectedOption)
            assertTrue(controller.uiState.orbotInstalled)
            assertTrue(controller.uiState.restartRequired)
            assertEquals(R.string.network_proxy_summary_restart, networkProxySummaryRes(live, saved))
        }

    /** Applies a pre-client save immediately without requiring a process restart. */
    @Test fun saveBeforeClientInstallAppliesImmediatelyWithoutRestart() =
        runBlocking {
            val gateway =
                FakeNetworkPolicyGateway(
                    installed = null,
                    saved = null,
                    saveOutcome = NetworkPolicySaveFfi.INSTALLED,
                )
            val controller = NetworkPolicyController(gateway)
            controller.load()
            controller.selectOption(NetworkProxyOption.TorOrbot)

            val ok = controller.save(DEFAULT_CUSTOM_SOCKS5_ENDPOINT, "", "")

            assertTrue(ok)
            assertFalse(controller.uiState.restartRequired)
            assertTrue(controller.uiState.savedConfirmation)
            assertEquals(ORBOT_DEFAULT_ENDPOINT, gateway.lastSavedPolicy?.proxyEndpoint)
            assertEquals(true, gateway.lastSavedPolicy?.torEgress)
        }

    /** Marks restartRequired when saving while running and invokes gateway.restartProcess on restart. */
    @Test fun saveWhileRunningMarksRestartRequiredAndRestartInvokesGateway() =
        runBlocking {
            val direct = NetworkStatusFfi(NetworkModeFfi.OFF, null, authenticated = false, torEgress = false)
            val gateway =
                FakeNetworkPolicyGateway(
                    installed = direct,
                    saved = direct,
                    saveOutcome = NetworkPolicySaveFfi.SAVED_FOR_RESTART,
                )
            val controller = NetworkPolicyController(gateway)
            controller.load()
            controller.selectOption(NetworkProxyOption.TorOrbot)

            val ok = controller.save(DEFAULT_CUSTOM_SOCKS5_ENDPOINT, "", "")

            assertTrue(ok)
            assertTrue(controller.uiState.restartRequired)
            assertFalse(controller.uiState.savedConfirmation)
            assertFalse(gateway.restarted)

            controller.restartApp()
            assertTrue(gateway.restarted)
        }

    /** Maps Tor probe results and blocks invalid custom endpoints before invoking the gateway. */
    @Test fun testConnectionReportsAllOutcomesAndSkipsGatewayOnInvalidInput() =
        runBlocking {
            val gateway = FakeNetworkPolicyGateway(checkOutcome = NetworkCheckOutcomeFfi.TOR)
            val controller = NetworkPolicyController(gateway)
            controller.load()
            controller.selectOption(NetworkProxyOption.TorOrbot)

            controller.testConnection("", "", "")
            assertEquals(NetworkCheckOutcomeFfi.TOR, controller.uiState.checkOutcome)
            assertEquals(R.string.network_proxy_check_tor, NetworkCheckOutcomeFfi.TOR.messageRes())

            controller.selectOption(NetworkProxyOption.CustomSocks5)
            controller.testConnection("not-an-ip:1080", "", "")
            assertNull(controller.uiState.checkOutcome)
            assertEquals(R.string.network_proxy_error_invalid_endpoint, controller.uiState.saveErrorRes)
            assertEquals(1, gateway.checkCalls)
        }

    /** Opens Orbot when installed and falls back to its download page otherwise. */
    @Test fun orbotActionOpensAppWhenInstalledAndDownloadPageOtherwise() =
        runBlocking {
            val installedGateway = FakeNetworkPolicyGateway(orbotInstalled = true)
            val installedController = NetworkPolicyController(installedGateway)
            installedController.load()
            assertTrue(installedController.openOrInstallOrbot())
            assertTrue(installedGateway.openedOrbot)
            assertFalse(installedGateway.openedDownload)

            val missingGateway = FakeNetworkPolicyGateway(orbotInstalled = false)
            val missingController = NetworkPolicyController(missingGateway)
            missingController.load()
            assertTrue(missingController.openOrInstallOrbot())
            assertFalse(missingGateway.openedOrbot)
            assertTrue(missingGateway.openedDownload)
        }

    /** Marks NetworkPolicyUnavailable and InvalidNetworkPolicy bootstrap errors for direct-mode recovery. */
    @Test fun bootstrapFailureMarksNetworkPolicyUnavailableForRecovery() {
        val unavailable = MarmotKitException.NetworkPolicyUnavailable("keyring locked")
        val presentation = bootstrapFailure(unavailable)
        assertTrue(presentation.networkPolicyRecovery)
        assertEquals(AppText.Resource(R.string.network_proxy_startup_failure_message), presentation.message)
        assertEquals("PLATFORM_UNAVAILABLE", DiagnosticFormatter.errorCode(unavailable))

        val invalid = MarmotKitException.InvalidNetworkPolicy("bad port")
        assertTrue(bootstrapFailure(invalid).networkPolicyRecovery)
        assertEquals("INVALID_INPUT", DiagnosticFormatter.errorCode(invalid))
    }

    private class FakeNetworkPolicyGateway(
        var installed: NetworkStatusFfi? = null,
        var saved: NetworkStatusFfi? = null,
        var saveOutcome: NetworkPolicySaveFfi = NetworkPolicySaveFfi.INSTALLED,
        var checkOutcome: NetworkCheckOutcomeFfi = NetworkCheckOutcomeFfi.TOR,
        var orbotInstalled: Boolean = false,
    ) : NetworkPolicyGateway {
        var lastSavedPolicy: NetworkPolicyFfi? = null
        var checkCalls: Int = 0
        var openedOrbot: Boolean = false
        var openedDownload: Boolean = false
        var restarted: Boolean = false

        override suspend fun installedStatus(): NetworkStatusFfi? = installed

        override suspend fun loadSavedPolicy(): NetworkStatusFfi? = saved

        override suspend fun savePolicy(policy: NetworkPolicyFfi): NetworkPolicySaveFfi {
            lastSavedPolicy = policy
            val status =
                if (policy.mode == NetworkModeFfi.OFF) {
                    NetworkStatusFfi(NetworkModeFfi.OFF, null, authenticated = false, torEgress = false)
                } else {
                    NetworkStatusFfi(
                        mode = NetworkModeFfi.REQUIRED,
                        proxyEndpoint = policy.proxyEndpoint,
                        authenticated = policy.username.isNotEmpty() && policy.password.isNotEmpty(),
                        torEgress = policy.torEgress,
                    )
                }
            saved = status
            if (saveOutcome == NetworkPolicySaveFfi.INSTALLED) installed = status
            return saveOutcome
        }

        override suspend fun checkPolicy(policy: NetworkPolicyFfi): NetworkCheckOutcomeFfi {
            checkCalls++
            return checkOutcome
        }

        override suspend fun isOrbotInstalled(): Boolean = orbotInstalled

        override fun openOrbot(): Boolean {
            openedOrbot = true
            return true
        }

        override fun openOrbotDownload(): Boolean {
            openedDownload = true
            return true
        }

        override suspend fun restartProcess() {
            restarted = true
        }
    }
}
