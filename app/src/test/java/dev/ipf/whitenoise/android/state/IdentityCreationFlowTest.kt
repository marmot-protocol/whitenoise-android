package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSetupReadinessFfi
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.IdentityCreationResultFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.core.MarmotClient
import dev.ipf.whitenoise.android.functionBody
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy

class IdentityCreationFlowTest {
    /** Direct creation retains the native receipt when qualification fails and accepts it exactly once later. */
    @Test
    fun directCreationRetriesPolicyForTheSameReceipt() =
        runTest {
            val coordinator = IdentityPolicyQualification()
            val account = account("created", "11")
            var creations = 0
            var qualifications = 0
            var accepts = 0
            val create = {
                creations += 1
                account
            }
            val qualify: suspend (AccountSummaryFfi) -> Unit = {
                qualifications += 1
                if (qualifications == 1) error("policy failed")
            }
            val accept: (AccountSummaryFfi) -> Unit = { accepts += 1 }

            assertTrue(runCatching { coordinator.createQualifyAndAccept(create, qualify, accept) }.isFailure)
            assertEquals(account, coordinator.createQualifyAndAccept(create, qualify, accept))
            assertEquals(1, creations)
            assertEquals(2, qualifications)
            assertEquals(1, accepts)
        }

    /** Both creation calls declare White Noise's NIP-65 and Inbox defaults and publish through the bootstrap relays. */
    @Test
    fun creationDeclaresWhiteNoiseRelayListsAndPublishesThroughBootstrapRelays() =
        runTest {
            val profile = UserProfileMetadataFfi("Alice", "Alice", null, null, null, null, null)
            val created = account("created", "11")
            val calls = mutableListOf<Pair<String, List<Any?>>>()
            val native =
                Proxy.newProxyInstance(
                    MarmotInterface::class.java.classLoader,
                    arrayOf(MarmotInterface::class.java),
                ) { _, method, arguments ->
                    // The last argument of a suspend call is its continuation.
                    calls += method.name to arguments.orEmpty().dropLast(1)
                    when (method.name) {
                        "createIdentity" -> created
                        "createIdentityWithInitialProfile" ->
                            IdentityCreationResultFfi(created, profile, AccountSetupReadinessFfi.LOCAL_READY)
                        else -> error("Unexpected native call: ${method.name}")
                    }
                } as MarmotInterface

            native.createIdentityWithBootstrapRelays()
            native.createNamedIdentity(profile)

            val relays = listOf(whiteNoiseNip65Relays, MarmotClient.bootstrapRelays, whiteNoiseInboxRelays)
            assertEquals(
                listOf("createIdentity" to relays, "createIdentityWithInitialProfile" to listOf(profile) + relays),
                calls,
            )
        }

    /** The profile save's readiness wait never holds the account lifetime, which teardown also needs. */
    @Test
    fun profileSaveWaitsForReadinessWithoutHoldingTheAccountLifetime() {
        val wait = appStateSource("AppProfileSignUp.kt").readText().functionBody("awaitOwnedNetworkReadiness")
        assertFalse(wait.contains("withAccountLifetime"))
    }

    /** Initial-profile creation returns at local readiness, so signup waits until relay publication completes. */
    @Test
    fun initialProfileCreationWaitsForNetworkReadiness() =
        runTest {
            val states =
                ArrayDeque(
                    listOf(
                        AccountSetupReadinessFfi.LOCAL_READY,
                        AccountSetupReadinessFfi.PUBLISHING,
                        AccountSetupReadinessFfi.NETWORK_READY,
                    ),
                )
            val asked = mutableListOf<String>()

            awaitAccountNetworkReady("created") { ref ->
                asked += ref
                states.removeFirst()
            }

            assertEquals(listOf("created", "created", "created"), asked)
        }

    @Test
    fun fastSetupCompletesWithoutWaitingForTheSteadyPollInterval() =
        runTest {
            val reads = mutableListOf<Long>()
            awaitAccountNetworkReady("created") {
                val now = testScheduler.currentTime
                reads += now
                if (now >= 40) AccountSetupReadinessFfi.NETWORK_READY else AccountSetupReadinessFfi.PUBLISHING
            }
            assertEquals(listOf(0L, 50L), reads)
        }

    @Test
    fun slowSetupReturnsToTheSteadyPollInterval() =
        runTest {
            val reads = mutableListOf<Long>()
            awaitAccountNetworkReady("created") {
                val now = testScheduler.currentTime
                reads += now
                if (now >= 700) AccountSetupReadinessFfi.NETWORK_READY else AccountSetupReadinessFfi.PUBLISHING
            }
            assertEquals(listOf(0L, 50L, 150L, 250L, 500L, 750L), reads)
        }

    /** Recovery is MDK's typed setup failure, never a ready account. */
    @Test
    fun recoveryRequiredFailsTheWait() =
        runTest {
            val failure =
                runCatching {
                    awaitAccountNetworkReady("created") { AccountSetupReadinessFfi.RECOVERY_REQUIRED }
                }.exceptionOrNull()

            assertTrue(failure is MarmotKitException.AccountSetupRecoveryRequired)
        }

    /** A stalled publication fails with MDK's typed retry error rather than reporting a ready account. */
    @Test
    fun stalledPublicationAsksForRetry() =
        runTest {
            val failure =
                runCatching {
                    awaitAccountNetworkReady("created", timeoutMillis = 1_000) { AccountSetupReadinessFfi.PUBLISHING }
                }.exceptionOrNull()

            assertTrue(failure is MarmotKitException.AccountSetupRetryRequired)
        }

    /** A retry resumes MDK's stopped setup once, only while the first read still shows local or publishing setup. */
    @Test
    fun retryResumesStalledSetupOnceBeforePolling() =
        runTest {
            val states = ArrayDeque(listOf(AccountSetupReadinessFfi.PUBLISHING, AccountSetupReadinessFfi.NETWORK_READY))
            var resumes = 0

            awaitAccountNetworkReady("created", resume = { resumes++ }) { states.removeFirst() }

            assertEquals(1, resumes)
        }

    /** A setup that is already ready, or still initializing, is never restarted. */
    @Test
    fun retryDoesNotResumeReadyOrInitializingSetup() =
        runTest {
            var resumes = 0
            awaitAccountNetworkReady("created", resume = { resumes++ }) { AccountSetupReadinessFfi.NETWORK_READY }
            val initializing =
                ArrayDeque(listOf(AccountSetupReadinessFfi.INITIALIZING, AccountSetupReadinessFfi.NETWORK_READY))
            awaitAccountNetworkReady("created", resume = { resumes++ }) { initializing.removeFirst() }

            assertEquals(0, resumes)
        }

    @Test
    fun readyStatePrecedesPostCreateWarmup() {
        val body = appStateSource("AppProfileSignUp.kt").readText().functionBody("createIdentityWithoutProfile")
        val ready = body.indexOf("markReady()")
        val warmup = body.indexOf("launchIdentityPostCreateWarmup(summary)")

        assertTrue("identity must become ready before best-effort warm-up starts", ready >= 0 && warmup > ready)
    }

    /** Post create warmup is best effort and account scoped. */
    @Test
    fun postCreateWarmupIsBestEffortAndAccountScoped() {
        val body = appStateSource("AppProfileSignUp.kt").readText().functionBody("launchIdentityPostCreateWarmup")

        assertTrue(body.contains("runBestEffortPostCommitSteps("))
        assertTrue(body.contains("activeAccountRef == summary.label"))
        assertTrue(body.contains("refreshAccounts()"))
        assertTrue(body.contains("syncNativePushRegistrationIfEnabled()"))
    }

    @Test
    fun createdIdentityIsAppendedWithoutRefreshingAllAccounts() {
        val existing = account("alice", "aa")
        val created = account("bob", "bb")

        assertEquals(
            listOf(existing, created),
            accountSummariesWithCreatedIdentity(listOf(existing), created),
        )
    }

    @Test
    fun createdIdentityReplacesMatchingLabel() {
        val stale = account("alice", "aa", running = false)
        val created = account("alice", "bb", running = true)

        assertEquals(
            listOf(created),
            accountSummariesWithCreatedIdentity(listOf(stale), created),
        )
    }

    @Test
    fun createdIdentityReplacesMatchingHexCaseInsensitively() {
        val stale = account("old-label", "AABB", running = false)
        val created = account("new-label", "aabb", running = true)

        assertEquals(
            listOf(created),
            accountSummariesWithCreatedIdentity(listOf(stale), created),
        )
    }

    /** Builds an account fixture. */
    private fun account(
        label: String,
        accountIdHex: String,
        running: Boolean = true,
    ) = AccountSummaryFfi(
        label = label,
        accountIdHex = accountIdHex,
        localSigning = true,
        externalSigning = false,
        signedOut = false,
        running = running,
        unlinked = false,
    )

    /** The AppState source file under either working directory. */
    private fun appStateSource(name: String = "AppState.kt"): File =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/state/$name"),
            File("app/src/main/java/dev/ipf/whitenoise/android/state/$name"),
        ).firstOrNull { it.exists() }
            ?: error("Missing $name source file")
}
