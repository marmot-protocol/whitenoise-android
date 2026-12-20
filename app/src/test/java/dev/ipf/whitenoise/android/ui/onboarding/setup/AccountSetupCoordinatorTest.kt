package dev.ipf.whitenoise.android.ui.onboarding.setup

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.OnboardingSnapshotFfi
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

/** Covers account-isolated setup eligibility reads at the startup boundary. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AccountSetupCoordinatorTest {
    /** One unreadable checkpoint fails closed without hiding valid states for sibling accounts. */
    @Test fun setupReadFailuresStayAccountScopedAndFailClosed() =
        runTest {
            val accounts = listOf("recovery", "pending", "broken-recovery", "broken-snapshot", "ready").map(::account)
            val appState = appState(accounts, setupMarmot())
            val state = appState.accountSetup.accountsState(accounts)
            appState.accountSetup.acceptAccounts(state)
            val keys = { labels: List<String> -> labels.flatMap { accountSummaryKeys(account(it)) }.toSet() }
            assertEquals(keys(listOf("recovery")), state.recoveryRequired)
            assertEquals(keys(listOf("pending", "broken-recovery", "broken-snapshot")), state.pending)
            assertTrue(appState.accountSetup.needsRecovery("recovery"))
            assertFalse(appState.accountSetup.eligible(account("broken-recovery")))
            assertFalse(appState.accountSetup.eligible(account("broken-snapshot")))
            assertTrue(appState.accountSetup.eligible(account("ready")))
        }

    /** A transient startup failure cannot bypass a recovery marker discovered at activation time. */
    @Test fun activationRechecksRecoveryAfterStartupReadFailure() =
        runTest {
            val account = account("flaky-recovery")
            var recoveryReads = 0
            val appState =
                appState(
                    listOf(account),
                    setupMarmot(
                        recoveryRequired = {
                            recoveryReads += 1
                            if (recoveryReads == 1) error("transient recovery read failure")
                            true
                        },
                        onboardingSnapshot = { error("recovery-required accounts must not read a snapshot") },
                    ),
                )
            val state = appState.accountSetup.accountsState(listOf(account))
            appState.accountSetup.acceptAccounts(state)
            assertFalse(appState.accountSetup.needsRecovery(account.label))
            assertTrue(appState.accountSetup.routeIfPending(account.label))
            assertTrue(appState.accountSetup.needsRecovery(account.label))
            assertFalse(appState.accountSetup.eligible(account))
            assertEquals(2, recoveryReads)
        }

    /** A repeated recovery-status failure keeps ordinary account activation blocked. */
    @Test fun activationFailsClosedWhileRecoveryReadIsUnavailable() =
        runTest {
            val account = account("unreadable-recovery")
            val appState =
                appState(
                    listOf(account),
                    setupMarmot(
                        recoveryRequired = { error("unreadable recovery marker") },
                        onboardingSnapshot = { error("failed recovery reads must not fall through") },
                    ),
                )
            val state = appState.accountSetup.accountsState(listOf(account))
            appState.accountSetup.acceptAccounts(state)
            assertTrue(appState.accountSetup.routeIfPending(account.label))
            assertFalse(appState.accountSetup.needsRecovery(account.label))
            assertFalse(appState.accountSetup.eligible(account))
        }

    /** Backup eligibility retry rereads onboarding state and recovers ready accounts without an external refresh. */
    @Test fun backupEligibilityRetryRecoversReadyAccountAfterTransientReadFailure() =
        runTest {
            val account = account("flaky-ready")
            var recoveryReads = 0
            val appState =
                appState(
                    listOf(account),
                    setupMarmot(
                        recoveryRequired = {
                            recoveryReads += 1
                            if (recoveryReads == 1) error("transient recovery read failure")
                            false
                        },
                        onboardingSnapshot = { null },
                    ),
                )
            appState.accountSetup.acceptAccounts(appState.accountSetup.accountsState(listOf(account)))
            assertFalse(appState.accountSetup.eligible(account))

            assertEquals(true, appState.accountSetup.resolveBackupScheduleEligibility(account))
            assertTrue(appState.accountSetup.eligible(account))
            assertEquals(2, recoveryReads)
        }

    /** Backup eligibility retry preserves recovery and unfinished-setup guards when reread succeeds. */
    @Test fun backupEligibilityRetryPreservesRecoveryAndPendingSetupGuards() =
        runTest {
            val recoveryAccount = account("flaky-recovery")
            val pendingAccount = account("flaky-pending")
            var recoveryReads = 0
            var pendingReads = 0
            val appState =
                appState(
                    listOf(recoveryAccount, pendingAccount),
                    setupMarmot(
                        recoveryRequired = { ref ->
                            when (ref) {
                                recoveryAccount.label -> {
                                    recoveryReads += 1
                                    if (recoveryReads == 1) error("transient recovery read error")
                                    true
                                }
                                else -> false
                            }
                        },
                        onboardingSnapshot = { ref ->
                            when (ref) {
                                recoveryAccount.label -> error("recovery-required accounts must not read a snapshot")
                                pendingAccount.label -> {
                                    pendingReads += 1
                                    if (pendingReads == 1) error("transient snapshot read error")
                                    setupSnapshot()
                                }
                                else -> null
                            }
                        },
                    ),
                )
            appState.accountSetup.acceptAccounts(
                appState.accountSetup.accountsState(listOf(recoveryAccount, pendingAccount)),
            )

            assertEquals(false, appState.accountSetup.resolveBackupScheduleEligibility(recoveryAccount))
            assertTrue(appState.accountSetup.needsRecovery(recoveryAccount.label))
            assertFalse(appState.accountSetup.eligible(recoveryAccount))

            assertEquals(false, appState.accountSetup.resolveBackupScheduleEligibility(pendingAccount))
            assertFalse(appState.accountSetup.eligible(pendingAccount))
            assertEquals(false, appState.accountSetup.resolveBackupScheduleEligibility(pendingAccount))
            assertEquals("confirmed pending account must not keep rereading", 2, pendingReads)
        }

    /** Replacing the runtime mid-reread rejects the stale onboarding result and leaves setup state untouched. */
    @Test fun backupEligibilityRetryRejectsStaleResultAfterRuntimeReplacement() =
        runTest {
            val account = account("replaced-runtime")
            var stateRef: WhiteNoiseAppState? = null
            var reads = 0
            val replacement = setupMarmot(recoveryRequired = { true })
            val initial =
                setupMarmot(
                    recoveryRequired = {
                        reads += 1
                        if (reads == 1) error("transient read failure")
                        WhiteNoiseAppState::class.java
                            .getDeclaredField("marmotRuntime")
                            .apply { isAccessible = true }
                            .set(stateRef, AppMarmotRuntime(rootPath = "replacement", marmot = replacement))
                        false
                    },
                    onboardingSnapshot = { null },
                )
            val appState = appState(listOf(account), initial).also { stateRef = it }
            appState.accountSetup.acceptAccounts(appState.accountSetup.accountsState(listOf(account)))

            assertNull(appState.accountSetup.resolveBackupScheduleEligibility(account))
            assertFalse(appState.accountSetup.eligible(account))
        }

    /** Supplies deterministic native outcomes for every setup eligibility branch. */
    private fun setupMarmot(
        recoveryRequired: (String?) -> Boolean = ::recoveryRequired,
        onboardingSnapshot: (String?) -> OnboardingSnapshotFfi? = ::onboardingSnapshot,
    ): MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, arguments ->
            val accountRef = arguments?.firstOrNull() as? String
            when (method.name) {
                "onboardingRecoveryRequired" -> recoveryRequired(accountRef)
                "onboardingSnapshot" -> onboardingSnapshot(accountRef)
                "toString" -> "AccountSetupCoordinatorMarmotFake"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === arguments?.firstOrNull()
                else -> error("Unexpected Marmot call: ${method.name}")
            }
        } as MarmotInterface

    /** Returns the default recovery fixture outcome for an account label. */
    private fun recoveryRequired(accountRef: String?): Boolean =
        when (accountRef) {
            "recovery" -> true
            "broken-recovery" -> error("unreadable recovery marker")
            else -> false
        }

    /** Returns the default onboarding snapshot fixture outcome for an account label. */
    private fun onboardingSnapshot(accountRef: String?): OnboardingSnapshotFfi? =
        when (accountRef) {
            "pending" -> setupSnapshot()
            "broken-snapshot" -> error("unreadable checkpoint")
            else -> null
        }

    /** Attaches the fake runtime without starting Android platform services. */
    private fun appState(
        accounts: List<AccountSummaryFfi>,
        marmot: MarmotInterface,
    ): WhiteNoiseAppState {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return UiOtherFixtures.appState(context, "ready", accounts = accounts).also { state ->
            WhiteNoiseAppState::class.java
                .getDeclaredField("marmotRuntime")
                .apply { isAccessible = true }
                .set(state, AppMarmotRuntime(rootPath = "test", marmot = marmot))
        }
    }

    /** Creates one local signer account with a stable synthetic identity. */
    private fun account(label: String) = UiOtherFixtures.account(label, label.padEnd(64, 'a').take(64))
}
