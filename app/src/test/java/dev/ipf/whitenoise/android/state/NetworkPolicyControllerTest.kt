package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.NetworkCheckOutcomeFfi
import dev.ipf.marmotkit.NetworkModeFfi
import dev.ipf.marmotkit.NetworkPolicyFfi
import dev.ipf.marmotkit.NetworkPolicySaveFfi
import dev.ipf.marmotkit.NetworkStatusFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AppNetworkPolicy
import dev.ipf.whitenoise.android.core.DiagnosticFormatter
import dev.ipf.whitenoise.android.ui.settings.loadNetworkProxySummaryRes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class NetworkPolicyControllerTest {
    @After
    fun tearDown() {
        AppNetworkPolicy.restartPending = false
    }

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

    /** Preserves Restart required across controller recreation when rotating credentials at the same endpoint. */
    @Test fun credentialRotationAtSameEndpointPreservesRestartRequiredAcrossRecreation() =
        runBlocking {
            val authStatus =
                NetworkStatusFfi(NetworkModeFfi.REQUIRED, "10.0.0.2:1080", authenticated = true, torEgress = false)
            val gateway =
                FakeNetworkPolicyGateway(
                    installed = authStatus,
                    saved = authStatus,
                    saveOutcome = NetworkPolicySaveFfi.SAVED_FOR_RESTART,
                )
            val first = NetworkPolicyController(gateway)
            first.load()
            assertFalse(first.uiState.restartRequired)

            assertTrue(first.save("10.0.0.2:1080", "newuser", "newpass"))
            assertTrue(first.uiState.restartRequired)

            val reopened = NetworkPolicyController(gateway)
            reopened.load()
            assertTrue(reopened.uiState.restartRequired)
            assertEquals(
                R.string.network_proxy_summary_restart,
                networkProxySummaryRes(authStatus, authStatus, gateway.isRestartPending()),
            )
        }

    /** Requires re-entering credentials before probing a saved authenticated proxy. */
    @Test fun testConnectionForSavedAuthenticatedProxyRequiresReenteringCredentials() =
        runBlocking {
            val authStatus =
                NetworkStatusFfi(NetworkModeFfi.REQUIRED, "10.0.0.2:1080", authenticated = true, torEgress = false)
            val gateway = FakeNetworkPolicyGateway(installed = authStatus, saved = authStatus)
            val controller = NetworkPolicyController(gateway)
            controller.load()

            controller.testConnection("10.0.0.2:1080", "", "")
            assertEquals(0, gateway.checkCalls)
            assertEquals(R.string.network_proxy_error_reenter_credentials, controller.uiState.saveErrorRes)
            assertNull(controller.uiState.checkOutcome)
        }

    /** Returns Couldn't read instead of Off when reading the saved or installed network policy fails. */
    @Test fun loadNetworkProxySummaryReturnsUnavailableOnGatewayError() =
        runBlocking {
            val failingGateway = FakeNetworkPolicyGateway().apply { failReads = true }
            assertEquals(R.string.network_proxy_summary_unavailable, loadNetworkProxySummaryRes(failingGateway))
        }

    /** Completes teardown and process exit even when the screen scope cancels mid-shutdown. */
    @Test fun processRestartCompletesEvenIfScreenScopeCancelsDuringTeardown() =
        runBlocking {
            val shutdownStarted = CompletableDeferred<Unit>()
            val allowShutdownFinish = CompletableDeferred<Unit>()
            val relaunchCount = AtomicInteger(0)
            val exitCount = AtomicInteger(0)
            val exited = CountDownLatch(1)
            val processScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val gateway =
                AndroidNetworkPolicyGateway(
                    context = StubRestartContext(),
                    marmotOrNull = { null },
                    shutdownRuntime = {
                        shutdownStarted.complete(Unit)
                        allowShutdownFinish.await()
                    },
                    exitProcess = {
                        exitCount.incrementAndGet()
                        exited.countDown()
                    },
                    restartScope = processScope,
                    stopSyncService = {},
                    hasLaunchComponent = { true },
                    relaunchAppTask = {
                        relaunchCount.incrementAndGet()
                        true
                    },
                )
            val screenScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                screenScope.launch { gateway.restartProcess() }
                shutdownStarted.await()
                screenScope.cancel()
                allowShutdownFinish.complete(Unit)
                assertTrue(exited.await(2, TimeUnit.SECONDS))
                assertEquals(1, relaunchCount.get())
                assertEquals(1, exitCount.get())
            } finally {
                processScope.cancel()
            }
        }

    /** Refuses teardown and process exit when no launcher activity exists to reopen the app. */
    @Test fun processRestartAbortsBeforeTeardownWhenLaunchComponentIsMissing() =
        runBlocking {
            val shutdownCalled = AtomicInteger(0)
            val exitCount = AtomicInteger(0)
            val gateway =
                AndroidNetworkPolicyGateway(
                    context = StubRestartContext(),
                    marmotOrNull = { null },
                    shutdownRuntime = { shutdownCalled.incrementAndGet() },
                    exitProcess = { exitCount.incrementAndGet() },
                    stopSyncService = {},
                    hasLaunchComponent = { false },
                    relaunchAppTask = { false },
                )
            assertFalse(gateway.restartProcess())
            assertEquals(0, shutdownCalled.get())
            assertEquals(0, exitCount.get())
        }

    /** Requires credential re-entry when toggling Tor DNS on the same saved authenticated proxy endpoint. */
    @Test fun torDnsEditOnSavedAuthenticatedProxyRequiresCredentialReentry() =
        runBlocking {
            val savedAuth =
                NetworkStatusFfi(
                    mode = NetworkModeFfi.REQUIRED,
                    proxyEndpoint = "10.0.0.2:1080",
                    authenticated = true,
                    torEgress = false,
                )
            val gateway = FakeNetworkPolicyGateway(installed = savedAuth, saved = savedAuth)
            val controller = NetworkPolicyController(gateway)
            controller.load()
            controller.setCustomTorEgress(true)

            val saved = controller.save("10.0.0.2:1080", "", "")
            assertFalse(saved)
            assertNull(gateway.lastSavedPolicy)
            assertEquals(R.string.network_proxy_error_reenter_credentials, controller.uiState.saveErrorRes)
        }

    /** Clears saved credentials on the same endpoint only when Remove saved credentials is toggled on. */
    @Test fun explicitCredentialRemovalClearsSavedCredentialsOnSameEndpoint() =
        runBlocking {
            val savedAuth =
                NetworkStatusFfi(
                    mode = NetworkModeFfi.REQUIRED,
                    proxyEndpoint = "10.0.0.2:1080",
                    authenticated = true,
                    torEgress = false,
                )
            val gateway =
                FakeNetworkPolicyGateway(
                    installed = savedAuth,
                    saved = savedAuth,
                    saveOutcome = NetworkPolicySaveFfi.SAVED_FOR_RESTART,
                )
            val controller = NetworkPolicyController(gateway)
            controller.load()
            assertFalse(controller.uiState.hasUnsavedChanges("10.0.0.2:1080", "", ""))

            controller.setRemoveSavedCredentials(true)
            assertTrue(controller.uiState.hasUnsavedChanges("10.0.0.2:1080", "", ""))
            assertTrue(controller.save("10.0.0.2:1080", "", ""))
            assertEquals("", gateway.lastSavedPolicy?.username)
            assertEquals("", gateway.lastSavedPolicy?.password)
            assertFalse(controller.uiState.savedAuthenticated)
            assertFalse(controller.uiState.removeSavedCredentials)
            assertTrue(controller.uiState.restartRequired)
        }

    /** Treats equivalent endpoint spellings as the same saved proxy so a second save cannot erase credentials. */
    @Test fun equivalentEndpointSpellingDoesNotBypassCredentialReentry() =
        runBlocking {
            val direct = NetworkStatusFfi(NetworkModeFfi.OFF, null, false, false)
            val gateway = FakeNetworkPolicyGateway(installed = direct, saved = direct)
            val controller = NetworkPolicyController(gateway)
            controller.load()
            controller.selectOption(NetworkProxyOption.CustomSocks5)

            assertTrue(controller.save("127.0.0.1:01080", "alice", "secret"))
            assertEquals("127.0.0.1:1080", controller.uiState.savedStatus?.proxyEndpoint)
            assertFalse(controller.uiState.hasUnsavedChanges("127.0.0.1:01080", "", ""))

            assertFalse(controller.save("127.0.0.1:01080", "", ""))
            assertEquals(R.string.network_proxy_error_reenter_credentials, controller.uiState.saveErrorRes)
            assertEquals("alice", gateway.lastSavedPolicy?.username)

            assertTrue(controller.save("[2001:db8::1]:1080", "alice", "secret"))
            val expandedIpv6 = "[2001:0db8:0000:0000:0000:0000:0000:0001]:01080"
            assertFalse(controller.uiState.hasUnsavedChanges(expandedIpv6, "", ""))
            assertFalse(controller.save(expandedIpv6, "", ""))
            assertEquals(R.string.network_proxy_error_reenter_credentials, controller.uiState.saveErrorRes)
        }

    /** Allows probing a new unauthenticated proxy endpoint even when the saved proxy uses credentials. */
    @Test fun testConnectionOnDifferentUnauthenticatedEndpointSucceedsWhenSavedIsAuthenticated() =
        runBlocking {
            val savedAuth =
                NetworkStatusFfi(
                    mode = NetworkModeFfi.REQUIRED,
                    proxyEndpoint = "10.0.0.2:1080",
                    authenticated = true,
                    torEgress = false,
                )
            val gateway =
                FakeNetworkPolicyGateway(
                    installed = savedAuth,
                    saved = savedAuth,
                    checkOutcome = NetworkCheckOutcomeFfi.NOT_TOR,
                )
            val controller = NetworkPolicyController(gateway)
            controller.load()

            controller.testConnection("10.0.0.9:1080", "", "")
            assertEquals(1, gateway.checkCalls)
            assertEquals(NetworkCheckOutcomeFfi.NOT_TOR, controller.uiState.checkOutcome)
            assertNull(controller.uiState.saveErrorRes)
        }

    /** Ignores restart requests while a replacement policy save is still running. */
    @Test fun restartAppIsIgnoredWhilePolicySaveIsInFlight() =
        runBlocking {
            val saveStarted = CompletableDeferred<Unit>()
            val allowSaveFinish = CompletableDeferred<Unit>()
            val direct = NetworkStatusFfi(NetworkModeFfi.OFF, null, false, false)
            val gateway =
                FakeNetworkPolicyGateway(
                    installed = direct,
                    saved = direct,
                    saveOutcome = NetworkPolicySaveFfi.SAVED_FOR_RESTART,
                ).apply {
                    beforeSave = {
                        saveStarted.complete(Unit)
                        allowSaveFinish.await()
                    }
                }
            val controller = NetworkPolicyController(gateway)
            controller.load()
            controller.selectOption(NetworkProxyOption.TorOrbot)

            val saveJob = launch { controller.save(ORBOT_DEFAULT_ENDPOINT, "", "") }
            saveStarted.await()
            controller.restartApp()
            assertFalse(gateway.restarted)
            assertFalse(controller.uiState.restarting)
            allowSaveFinish.complete(Unit)
            saveJob.join()
            assertTrue(controller.uiState.restartRequired)
        }

    /** Preserves restart-required state when SAVED_FOR_RESTART succeeds but the follow-up status read throws. */
    @Test fun savedForRestartPreservesRestartRequiredWhenPostSaveStatusReadFails() =
        runBlocking {
            val direct = NetworkStatusFfi(NetworkModeFfi.OFF, null, false, false)
            val gateway =
                FakeNetworkPolicyGateway(
                    installed = direct,
                    saved = direct,
                    saveOutcome = NetworkPolicySaveFfi.SAVED_FOR_RESTART,
                )
            gateway.beforeSave = { gateway.failReads = true }
            val controller = NetworkPolicyController(gateway)
            controller.load()
            controller.selectOption(NetworkProxyOption.TorOrbot)

            assertTrue(controller.save(ORBOT_DEFAULT_ENDPOINT, "", ""))
            assertTrue(controller.uiState.restartRequired)
            assertNull(controller.uiState.saveErrorRes)
            assertFalse(controller.uiState.savedConfirmation)
        }

    /** Surfaces an inline error when neither Orbot nor a browser can open the Orbot action. */
    @Test fun openOrInstallOrbotShowsErrorWhenIntentCannotLaunch() =
        runBlocking {
            val direct = NetworkStatusFfi(NetworkModeFfi.OFF, null, false, false)
            val gateway = FakeNetworkPolicyGateway(installed = direct, saved = direct).apply { canLaunchOrbot = false }
            val controller = NetworkPolicyController(gateway)
            controller.load()

            assertFalse(controller.openOrInstallOrbot())
            assertEquals(R.string.network_proxy_error_open_orbot, controller.uiState.saveErrorRes)
        }

    /** Preserves live proxy status when saved-policy read fails so Direct can be saved and load can be retried. */
    @Test fun savedPolicyReadFailurePreservesLivePolicyAllowsDirectSaveAndRetry() =
        runBlocking {
            val liveTor = NetworkStatusFfi(NetworkModeFfi.REQUIRED, ORBOT_DEFAULT_ENDPOINT, false, true)
            val gateway =
                FakeNetworkPolicyGateway(
                    installed = liveTor,
                    saved = liveTor,
                    saveOutcome = NetworkPolicySaveFfi.SAVED_FOR_RESTART,
                    orbotInstalled = true,
                ).apply { failSavedRead = true }
            val controller = NetworkPolicyController(gateway)

            controller.load()
            assertEquals(R.string.network_proxy_load_error, controller.uiState.loadErrorRes)
            assertEquals(liveTor, controller.uiState.liveStatus)
            assertEquals(NetworkProxyOption.TorOrbot, controller.uiState.selectedOption)
            assertTrue(controller.uiState.orbotInstalled)

            controller.selectOption(NetworkProxyOption.Direct)
            assertTrue(controller.uiState.hasUnsavedChanges(DEFAULT_CUSTOM_SOCKS5_ENDPOINT, "", ""))
            assertTrue(controller.save(DEFAULT_CUSTOM_SOCKS5_ENDPOINT, "", ""))
            assertEquals(NetworkModeFfi.OFF, gateway.lastSavedPolicy?.mode)
            assertNull(controller.uiState.loadErrorRes)
            assertTrue(controller.uiState.restartRequired)

            gateway.failSavedRead = false
            controller.load()
            assertNull(controller.uiState.loadErrorRes)
            assertEquals(NetworkProxyOption.Direct, controller.uiState.selectedOption)
        }

    /** Requires credential re-entry or explicit removal after a failed saved-policy read on an auth custom proxy. */
    @Test fun failedSavedReadOnAuthenticatedCustomProxyDoesNotEraseCredentialsOnTorDnsToggle() =
        runBlocking {
            val liveAuth = NetworkStatusFfi(NetworkModeFfi.REQUIRED, "10.0.0.2:1080", authenticated = true, false)
            val gateway =
                FakeNetworkPolicyGateway(
                    installed = liveAuth,
                    saved = liveAuth,
                    saveOutcome = NetworkPolicySaveFfi.SAVED_FOR_RESTART,
                ).apply { failSavedRead = true }
            val controller = NetworkPolicyController(gateway)

            controller.load()
            assertEquals(R.string.network_proxy_load_error, controller.uiState.loadErrorRes)
            assertEquals(NetworkProxyOption.CustomSocks5, controller.uiState.selectedOption)
            assertTrue(controller.uiState.savedAuthenticated)

            controller.setCustomTorEgress(true)
            assertFalse(controller.save("10.0.0.2:1080", "", ""))
            assertEquals(R.string.network_proxy_error_reenter_credentials, controller.uiState.saveErrorRes)
            assertNull(gateway.lastSavedPolicy)

            controller.setRemoveSavedCredentials(true)
            assertTrue(controller.save("10.0.0.2:1080", "", ""))
            assertEquals("", gateway.lastSavedPolicy?.username)
            assertEquals("", gateway.lastSavedPolicy?.password)
            assertEquals(true, gateway.lastSavedPolicy?.torEgress)
        }

    private class StubRestartContext : android.content.ContextWrapper(null) {
        override fun getApplicationContext(): android.content.Context = this

        override fun getFilesDir(): java.io.File = java.io.File(System.getProperty("java.io.tmpdir"))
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
        var restartPending: Boolean = false
        var failReads: Boolean = false
        var failSavedRead: Boolean = false
        var canLaunchOrbot: Boolean = true
        var beforeSave: (suspend () -> Unit)? = null

        override fun isRestartPending(): Boolean = restartPending

        override suspend fun installedStatus(): NetworkStatusFfi? = if (failReads) error("read failed") else installed

        override suspend fun loadSavedPolicy(): NetworkStatusFfi? {
            if (failReads || failSavedRead) error("read failed")
            return saved
        }

        override suspend fun savePolicy(policy: NetworkPolicyFfi): NetworkPolicySaveFfi {
            beforeSave?.invoke()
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
            if (saveOutcome == NetworkPolicySaveFfi.INSTALLED) {
                installed = status
                restartPending = false
            } else {
                restartPending = true
            }
            return saveOutcome
        }

        override suspend fun checkPolicy(policy: NetworkPolicyFfi): NetworkCheckOutcomeFfi {
            checkCalls++
            return checkOutcome
        }

        override suspend fun isOrbotInstalled(): Boolean = orbotInstalled

        override fun openOrbot(): Boolean {
            openedOrbot = true
            return canLaunchOrbot
        }

        override fun openOrbotDownload(): Boolean {
            openedDownload = true
            return canLaunchOrbot
        }

        override suspend fun restartProcess(): Boolean {
            restarted = true
            return true
        }
    }
}
