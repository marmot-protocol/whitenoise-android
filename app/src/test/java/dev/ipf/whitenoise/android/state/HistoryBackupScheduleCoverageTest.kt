package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.kotlinBlockFrom
import dev.ipf.whitenoise.android.media.sandbox.MediaDecodeTestApplication
import dev.ipf.whitenoise.android.propertyInitializerCall
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

/**
 * Guards backup scheduling at the account inventory, setup-eligibility, backup-settings, first-frame, and
 * invalidation-signal boundaries.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MediaDecodeTestApplication::class)
class HistoryBackupScheduleCoverageTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val workManager: WorkManager get() = WorkManager.getInstance(context)

    /** Installs an isolated scheduler without opening native account state. */
    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build(),
        )
    }

    /** Signed-in accounts with backups off never schedule work and cancel any stale persisted job after first frame. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun backupsOffCancelsStaleWorkAndDoesNotSchedule() =
        runTest {
            HistoryBackupWorker.reconcileSchedule(context, eligible = true).result.get()
            val previous = activeWork().single()
            val inventory = AccountInventory(listOf(signingAccount("personal")))
            val firstFrame = MutableStateFlow(false)
            val revisions = MutableStateFlow(0L)
            var settingsReads = 0
            backgroundScope.launch {
                HistoryBackupWorker.observeAccountInventory(
                    context = context,
                    authoritativeAccounts = inventory.authoritativeAccounts,
                    schedulingReleased = firstFrame,
                    revisions = revisions,
                    readBackupEnabled = {
                        settingsReads += 1
                        false
                    },
                )
            }
            runCurrent()
            assertEquals("settings reads wait for the first frame", 0, settingsReads)
            assertEquals(previous.id, activeWork().single().id)

            firstFrame.value = true
            runCurrent()
            assertEquals(1, settingsReads)
            assertTrue("backups off must cancel stale periodic work", activeWork().isEmpty())
            assertEquals(WorkInfo.State.CANCELLED, workManager.getWorkInfoById(previous.id).get()?.state)
        }

    /** Enabling backups arms the schedule, turning off or signing out the last enabled account cancels it. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun togglingBackupSettingsAndSigningOutEnabledAccountReconcilesSchedule() =
        runTest {
            val personal = signingAccount("personal")
            val other = signingAccount("other")
            val inventory = AccountInventory(listOf(personal, other))
            val firstFrame = MutableStateFlow(false)
            val revisions = MutableStateFlow(0L)
            val enabledByAccount = mutableMapOf<String, Boolean?>("personal" to false, "other" to false)
            var setupEligibility: (AccountSummaryFfi) -> Boolean? = { true }
            backgroundScope.launch {
                HistoryBackupWorker.observeAccountInventory(
                    context = context,
                    authoritativeAccounts = inventory.authoritativeAccounts,
                    schedulingReleased = firstFrame,
                    revisions = revisions,
                    setupEligibility = { setupEligibility(it) },
                    readBackupEnabled = { enabledByAccount[it] },
                )
            }
            runCurrent()
            assertTrue("scheduling is deferred before the first frame", activeWork().isEmpty())

            firstFrame.value = true
            runCurrent()
            assertTrue("backups off must not schedule periodic work", activeWork().isEmpty())

            enabledByAccount["personal"] = true
            revisions.value += 1
            runCurrent()
            val armed = activeWork().single()

            // A transient onboarding read failure preserves the armed schedule instead of cancelling it.
            setupEligibility = { if (it.label == "personal") null else true }
            revisions.value += 1
            runCurrent()
            assertEquals(armed.id, activeWork().single().id)
            setupEligibility = { true }

            // Unknown account inventory preserves the armed schedule.
            inventory.loaded = false
            runCurrent()
            assertEquals("an unknown inventory preserves the schedule", armed.id, activeWork().single().id)

            // Signing out the only enabled account cancels even while another signed-in account (backups off) remains.
            enabledByAccount["other"] = false
            inventory.accounts = listOf(personal.copy(signedOut = true), other)
            inventory.loaded = true
            runCurrent()
            assertTrue(activeWork().isEmpty())
            assertEquals(WorkInfo.State.CANCELLED, workManager.getWorkInfoById(armed.id).get()?.state)

            // Enabling backups on the remaining account re-arms a fresh periodic job.
            enabledByAccount["other"] = true
            revisions.value += 1
            runCurrent()
            val rearmed = activeWork().single()
            assertNotEquals(armed.id, rearmed.id)

            // Turning backups off cancels the periodic job while the account stays signed in.
            enabledByAccount["other"] = false
            revisions.value += 1
            runCurrent()
            assertTrue(activeWork().isEmpty())
            assertEquals(WorkInfo.State.CANCELLED, workManager.getWorkInfoById(rearmed.id).get()?.state)
        }

    /** A transient settings read failure retries with bounded backoff and recovers without another revision. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun transientSettingsFailureRetriesWithBoundedBackoffAndRecovers() =
        runTest {
            val inventory = AccountInventory(listOf(signingAccount("personal")))
            val firstFrame = MutableStateFlow(true)
            val revisions = MutableStateFlow(0L)
            var attempts = 0
            backgroundScope.launch {
                HistoryBackupWorker.observeAccountInventory(
                    context = context,
                    authoritativeAccounts = inventory.authoritativeAccounts,
                    schedulingReleased = firstFrame,
                    revisions = revisions,
                    readBackupEnabled = {
                        attempts += 1
                        if (attempts == 1) null else true
                    },
                )
            }
            runCurrent()
            assertEquals(1, attempts)
            assertTrue("first transient failure leaves no schedule yet", activeWork().isEmpty())

            advanceTimeBy(TimeUnit.SECONDS.toMillis(30))
            runCurrent()
            assertEquals(2, attempts)
            assertEquals(1, activeWork().size)
        }

    /** Persistent settings read failures stop after the bounded retry schedule instead of spinning forever. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun persistentSettingsFailuresStopAfterBoundedRetries() =
        runTest {
            val inventory = AccountInventory(listOf(signingAccount("personal")))
            val firstFrame = MutableStateFlow(true)
            val revisions = MutableStateFlow(0L)
            var attempts = 0
            backgroundScope.launch {
                HistoryBackupWorker.observeAccountInventory(
                    context = context,
                    authoritativeAccounts = inventory.authoritativeAccounts,
                    schedulingReleased = firstFrame,
                    revisions = revisions,
                    readBackupEnabled = {
                        attempts += 1
                        null
                    },
                )
            }
            runCurrent()
            advanceTimeBy(TimeUnit.HOURS.toMillis(2))
            runCurrent()
            assertEquals(1 + HistoryBackupWorker.DEFAULT_UNKNOWN_RETRY_DELAYS_MILLIS.size, attempts)
            assertTrue(activeWork().isEmpty())
        }

    /**
     * A headless process cancels previously persisted work on a definitive empty inventory without reading settings.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun lastAccountRemovalCancelsPreviousScheduleBeforeFirstFrame() =
        runTest {
            HistoryBackupWorker.reconcileSchedule(context, eligible = true).result.get()
            val previous = activeWork().single()
            val inventory = AccountInventory(emptyList())
            var settingsReads = 0
            backgroundScope.launch {
                HistoryBackupWorker.observeAccountInventory(
                    context = context,
                    authoritativeAccounts = inventory.authoritativeAccounts,
                    schedulingReleased = MutableStateFlow(false),
                    revisions = MutableStateFlow(0L),
                    readBackupEnabled = {
                        settingsReads += 1
                        true
                    },
                )
            }
            runCurrent()
            assertEquals(previous.id, activeWork().single().id)
            inventory.loaded = true
            runCurrent()
            assertEquals(0, settingsReads)
            assertTrue(activeWork().isEmpty())
            assertEquals(WorkInfo.State.CANCELLED, workManager.getWorkInfoById(previous.id).get()?.state)
        }

    /** Work is wired to account inventory, three-valued setup eligibility, backup settings, and post-frame handoff. */
    @Test
    fun applicationWiresBackupSchedulingToInventoryAndHandoff() {
        val application = appModuleSource("src/main/java/dev/ipf/whitenoise/android/WhiteNoiseApplication.kt")
        val observerCall =
            "HistoryBackupWorker.observeAccountInventory(" +
                "context=this@WhiteNoiseApplication," +
                "authoritativeAccounts=state.authoritativeAccounts," +
                "schedulingReleased=historyBackupSchedulingReleased," +
                "revisions=HistoryBackupScheduleSignals.revisions," +
                "setupEligibility=state.accountSetup.backupScheduleEligibility," +
                "readBackupEnabled=state::readHistoryBackupEnabled,)"
        assertTrue(observerCall in application.filterNot(Char::isWhitespace))
        val handoff = application.functionBody("ensurePeriodicWorkScheduled")
        assertTrue("historyBackupSchedulingReleased.value = true" in handoff)
        assertEquals("(false)", application.propertyInitializerCall("historyBackupSchedulingReleased"))
    }

    /** Local toggles, linked-device updates, reconnects, runtime attach, signer registration, and setup invalidate. */
    @Test
    fun backupLifecycleSignalsInvalidateSchedule() {
        val backupsSource = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AppStateHistoryBackups.kt")
        assertTrue(
            "confirmWords must notify backup schedule",
            "onSettingsChanged()" in backupsSource.functionBody("confirmWords"),
        )
        assertTrue(
            "turnOff must notify backup schedule",
            "onSettingsChanged()" in backupsSource.functionBody("turnOff"),
        )

        val controllerSource =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/HistoryBackupsController.kt")
        assertTrue(
            "turnOff must run uninterruptibly through settlement",
            "uninterruptible = true" in controllerSource.functionBody("turnOff"),
        )

        val notices = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/NotificationEventNotices.kt")
        assertTrue(
            "LinkedDevicesChanged must invalidate backup schedule",
            "LinkedDevicesChanged" in notices && "HistoryBackupScheduleSignals.invalidate()" in notices,
        )

        val syncSignals = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/RetentionSyncSignals.kt")
        assertTrue(
            "event-stream reconnect must invalidate backup schedule",
            "HistoryBackupScheduleSignals.invalidate()" in syncSignals.functionBody("refreshRetentionAndKeys"),
        )

        val conditions = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/HistoryBackupConditions.kt")
        assertTrue(
            "attaching a runtime must invalidate backup schedule",
            "HistoryBackupScheduleSignals.invalidate()" in conditions.functionBody("attach"),
        )
    }

    /** External-signer registration/reconnect and setup-eligibility transitions invalidate backup scheduling. */
    @Test
    fun externalSignerAndSetupSignalsInvalidateSchedule() {
        val signers = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AppStateExternalSigners.kt")
        assertTrue(
            "reregisterExternalSigners must invalidate backup schedule",
            "HistoryBackupScheduleSignals.invalidate()" in signers.functionBody("reregisterExternalSigners"),
        )
        assertTrue(
            "reconnectAmberSetupSigner must invalidate backup schedule",
            "HistoryBackupScheduleSignals.invalidate()" in signers.functionBody("reconnectAmberSetupSigner"),
        )
        val resumeSuccessStart = signers.indexOf("onSuccess = { session ->")
        assertTrue("resumeRemoteSigner onSuccess block missing", resumeSuccessStart >= 0)
        val resumeSuccessBlock =
            signers.kotlinBlockFrom(
                openDelimiter = resumeSuccessStart,
                description = "resumeRemoteSigner onSuccess",
                searchForOpening = true,
            )
        assertTrue(
            "resumeRemoteSigner must invalidate backup schedule",
            "HistoryBackupScheduleSignals.invalidate()" in resumeSuccessBlock,
        )
        assertTrue(
            "repairRemoteSigner must invalidate backup schedule",
            "HistoryBackupScheduleSignals.invalidate()" in signers.functionBody("repairRemoteSigner"),
        )

        val setup =
            appModuleSource(
                "src/main/java/dev/ipf/whitenoise/android/ui/onboarding/setup/AccountSetupCoordinator.kt",
            )
        assertTrue(
            "setup eligibility updates must invalidate backup schedule",
            "HistoryBackupScheduleSignals.invalidate()" in setup.functionBody("updateEligibility"),
        )
    }

    /** Lists only the current persisted backup schedule. */
    private fun activeWork(): List<WorkInfo> {
        val scheduled = workManager.getWorkInfosForUniqueWork("history_backup").get()
        return scheduled.filterNot { it.state.isFinished }
    }

    /** Supplies a locally signed-in account without constructing an MDK runtime. */
    private fun signingAccount(label: String): AccountSummaryFfi =
        AccountSummaryFfi(
            label = label,
            accountIdHex = "hex-$label",
            localSigning = true,
            externalSigning = false,
            signedOut = false,
            running = true,
            unlinked = false,
        )
}
