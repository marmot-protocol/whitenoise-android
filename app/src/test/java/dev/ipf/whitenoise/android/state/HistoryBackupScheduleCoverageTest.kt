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
import dev.ipf.whitenoise.android.media.sandbox.MediaDecodeTestApplication
import dev.ipf.whitenoise.android.propertyInitializerCall
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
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

/** Guards backup scheduling at the account inventory and first-frame ownership boundaries. */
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

    /** One account signing out leaves work for the other. The last sign-out cancels it and a new sign-in re-arms it. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun lastSignOutCancelsWorkAndSignInRearmsAfterFirstFrame() =
        runTest {
            val personal = signingAccount("personal")
            val other = signingAccount("other")
            val inventory = AccountInventory(listOf(personal, other))
            val firstFrame = MutableStateFlow(false)
            backgroundScope.launch {
                HistoryBackupWorker.observeAccountInventory(context, inventory.authoritativeAccounts, firstFrame)
            }
            runCurrent()
            assertTrue("scheduling is deferred before the first frame", activeWork().isEmpty())
            firstFrame.value = true
            runCurrent()
            val previous = activeWork().single()

            inventory.accounts = listOf(personal.copy(signedOut = true), other)
            runCurrent()
            assertEquals(previous.id, activeWork().single().id)
            inventory.loaded = false
            runCurrent()
            assertEquals("an unknown inventory preserves the schedule", previous.id, activeWork().single().id)

            inventory.accounts = listOf(personal.copy(signedOut = true), other.copy(signedOut = true))
            inventory.loaded = true
            runCurrent()
            assertTrue(activeWork().isEmpty())
            assertEquals(WorkInfo.State.CANCELLED, workManager.getWorkInfoById(previous.id).get()?.state)

            inventory.accounts = listOf(personal)
            runCurrent()
            assertNotEquals(previous.id, activeWork().single().id)
        }

    /** A headless process cancels previously persisted work on a definitive empty inventory. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun lastAccountRemovalCancelsPreviousScheduleBeforeFirstFrame() =
        runTest {
            HistoryBackupWorker.reconcileSchedule(context, eligible = true).result.get()
            val previous = activeWork().single()
            val inventory = AccountInventory(emptyList())
            backgroundScope.launch {
                HistoryBackupWorker.observeAccountInventory(
                    context,
                    inventory.authoritativeAccounts,
                    MutableStateFlow(false),
                )
            }
            runCurrent()
            assertEquals(previous.id, activeWork().single().id)
            inventory.loaded = true
            runCurrent()
            assertTrue(activeWork().isEmpty())
            assertEquals(WorkInfo.State.CANCELLED, workManager.getWorkInfoById(previous.id).get()?.state)
        }

    /** Work is driven by the account owner and released by the existing post-frame application handoff. */
    @Test
    fun applicationWiresBackupToTheAccountOwnerAndPostFrameHandoff() {
        val application = appModuleSource("src/main/java/dev/ipf/whitenoise/android/WhiteNoiseApplication.kt")
        val inventoryObserver = """
            HistoryBackupWorker.observeAccountInventory(
                this@WhiteNoiseApplication,
                state.authoritativeAccounts,
                historyBackupSchedulingReleased,
            )
        """.trimIndent()
        assertTrue(inventoryObserver.filterNot(Char::isWhitespace) in application.filterNot(Char::isWhitespace))
        val handoff = application.functionBody("ensurePeriodicWorkScheduled")
        assertTrue("historyBackupSchedulingReleased.value = true" in handoff)
        assertEquals("(false)", application.propertyInitializerCall("historyBackupSchedulingReleased"))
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
