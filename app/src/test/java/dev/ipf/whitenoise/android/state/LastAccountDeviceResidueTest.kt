package dev.ipf.whitenoise.android.state

import android.app.Application
import dev.ipf.whitenoise.android.audio.DictationDiagnostics
import dev.ipf.whitenoise.android.diagnostics.DmCreationDiagnostics
import dev.ipf.whitenoise.android.diagnostics.DmCreationInteraction
import dev.ipf.whitenoise.android.diagnostics.DmCreationOutcome
import dev.ipf.whitenoise.android.diagnostics.DmCreationPhase
import dev.ipf.whitenoise.android.diagnostics.PerformanceDiagnostics
import dev.ipf.whitenoise.android.diagnostics.PerformanceResult
import dev.ipf.whitenoise.android.diagnostics.StartupDiagnosticFileStore
import dev.ipf.whitenoise.android.diagnostics.StartupDiagnosticRecorder
import dev.ipf.whitenoise.android.diagnostics.StartupDiagnosticStage
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

/**
 * Verifies durable last-account device-residue reconciliation against stale cached account inventories, late
 * startup/DM diagnostic callbacks after wipe, and active performance session shutdown (#5398).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LastAccountDeviceResidueTest {
    private val context: Application = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        clearAllDiagnosticDirs()
        context
            .getSharedPreferences("whitenoise", android.content.Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @After
    fun tearDown() {
        DictationDiagnostics.setEnabled(false)
        DmCreationDiagnostics.setEnabled(false)
        PerformanceDiagnostics.stop()
        clearAllDiagnosticDirs()
    }

    /**
     * When cached memory still holds a stale ghost account during wipe, a confirmed empty native inventory finishes
     * clearing device-wide diagnostics and notification emoji artwork via the pending marker.
     */
    @Test
    fun staleCachedInventoryCompletesDeviceResidueWipeOnConfirmedEmptyList() =
        runBlocking {
            DictationDiagnostics.attach(context)
            DmCreationDiagnostics.attach(context)
            DictationDiagnostics.setEnabled(true)
            DmCreationDiagnostics.setEnabled(true)
            DictationDiagnostics.record("event=session_started session=1")
            DmCreationInteraction().nextAttempt().record(DmCreationPhase.CREATE, DmCreationOutcome.START)
            val dirs = allDirs()
            dirs.performance.mkdirs()
            File(dirs.performance, "performance-session.log").writeText("schema=2 op=app_start\n")
            dirs.startupFiles.mkdirs()
            File(dirs.startupFiles, "latest.txt").writeText("startup trace")
            dirs.notificationEmoji.mkdirs()
            File(dirs.notificationEmoji, "${UUID.randomUUID()}.png").writeBytes(byteArrayOf(1))

            // Cached accounts still contain a ghost account, so direct wipe defers device-wide deletion.
            val state =
                WhiteNoiseAppState(
                    context = context,
                    draftStore = DraftStore.forContext(context),
                    accountIdHexResolver = { null },
                    accounts = listOf(account("leaving"), account("ghost")),
                    activeAccountRef = "leaving",
                )
            state.clearWipedAccountResidue("leaving", wipedShareAccount = null, knownGroupIds = emptySet())
            assertTrue("ghost cached account defers startup wipe", dirs.startupFiles.exists())

            // Confirmed empty native inventory completes the pending device-wide cleanup.
            assertTrue(state.reconcilePendingLastAccountDeviceResidue(emptyList()) { true })
            assertFalse(dirs.dictation.exists())
            assertFalse(dirs.dmCreate.exists())
            assertFalse(dirs.performance.exists())
            assertFalse(dirs.startupFiles.exists())
            assertFalse(dirs.notificationEmoji.exists())
        }

    /**
     * Empty-inventory reconciliation without a pending wipe marker clears stale `cacheDir/notification_emoji` while
     * preserving startup diagnostics for a fresh install.
     */
    @Test
    fun emptyInventoryReconciliationClearsNotificationEmojiAndPreservesFreshStartupDiagnostics() =
        runBlocking {
            val dirs = allDirs()
            dirs.startupFiles.mkdirs()
            val latest = File(dirs.startupFiles, "latest.txt").apply { writeText("fresh launch") }
            dirs.notificationEmoji.mkdirs()
            File(dirs.notificationEmoji, "${UUID.randomUUID()}.png").writeBytes(byteArrayOf(1))

            val state =
                WhiteNoiseAppState(
                    context = context,
                    draftStore = DraftStore.forContext(context),
                    accountIdHexResolver = { null },
                    accounts = emptyList(),
                    activeAccountRef = null,
                )
            val token = state.accountListLifetime.advance()
            state.scheduleAccountResidueReconciliation(emptyList(), token)
            withTimeout(5_000) {
                while (dirs.notificationEmoji.exists()) delay(10)
            }
            assertFalse("empty inventory must clear notification emoji cache", dirs.notificationEmoji.exists())
            assertTrue("fresh install without pending wipe keeps startup diagnostics", latest.isFile)
        }

    /** A startup stage started before wipe cannot recreate `filesDir/startup_diagnostics/latest.txt` on late exit. */
    @Test
    fun lateStartupStageExitAfterResetDoesNotRecreateStartupDiagnosticsFile() =
        runBlocking {
            val startupDir = File(context.filesDir, "startup_diagnostics")
            val store = StartupDiagnosticFileStore(startupDir)
            var persistedAfterClear = false
            var cleared = false
            val recorder =
                StartupDiagnosticRecorder({ 1_000L }) { snapshot ->
                    if (cleared) persistedAfterClear = true
                    store.offer(snapshot)
                }
            val inFlightToken = recorder.enter(StartupDiagnosticStage.UNREAD_AGGREGATE_REFRESH)
            withTimeout(5_000) {
                while (!File(startupDir, "latest.txt").isFile) delay(10)
            }

            cleared = true
            recorder.reset()
            assertTrue(store.clear())
            assertFalse(startupDir.exists())

            recorder.exit(inFlightToken, PerformanceResult.SUCCESS)
            delay(50)
            assertFalse("reset must prevent late stage exit from persisting", persistedAfterClear)
            assertFalse("late stage exit must not recreate startup_diagnostics", startupDir.exists())
        }

    /** A DM-creation interaction created before wipe cannot recreate `dm-create-diagnostics` on late callback. */
    @Test
    fun lateDmCreationCallbackAfterWipeDoesNotRecreateDiagnostics() {
        DmCreationDiagnostics.attach(context)
        DmCreationDiagnostics.setEnabled(true)
        val dmDir = File(context.noBackupFilesDir, "dm-create-diagnostics")
        val preWipeAttempt = DmCreationInteraction().nextAttempt()
        preWipeAttempt.record(DmCreationPhase.CREATE, DmCreationOutcome.START)
        assertTrue(DmCreationDiagnostics.snapshot().keys.any { it.endsWith(".jsonl") })

        assertTrue(DmCreationDiagnostics.wipe(context.noBackupFilesDir))
        assertFalse(dmDir.exists())

        preWipeAttempt.ownerReplaced()
        assertFalse("late pre-wipe attempt must not recreate dm-create-diagnostics", dmDir.exists())
    }

    /** Wiping performance diagnostics stops an active session and removes `filesDir/diagnostics`. */
    @Test
    fun performanceDiagnosticsWipeStopsSessionAndRemovesDirectory() {
        PerformanceDiagnostics.bind(context)
        val perfDir = File(context.filesDir, "diagnostics").apply { mkdirs() }
        File(perfDir, "performance-session.log").writeText("schema=2 op=app_start\n")
        PerformanceDiagnostics.start()

        assertTrue(PerformanceDiagnostics.clearStoredLog(context.filesDir))
        assertFalse(PerformanceDiagnostics.isActive())
        assertFalse(perfDir.exists())
    }

    private class Dirs(
        val dictation: File,
        val dmCreate: File,
        val performance: File,
        val startupFiles: File,
        val startupCache: File,
        val notificationEmoji: File,
    )

    private fun allDirs() =
        Dirs(
            dictation = File(context.noBackupFilesDir, "dictation-diagnostics"),
            dmCreate = File(context.noBackupFilesDir, "dm-create-diagnostics"),
            performance = File(context.filesDir, "diagnostics"),
            startupFiles = File(context.filesDir, "startup_diagnostics"),
            startupCache = File(context.cacheDir, "startup_diagnostics"),
            notificationEmoji = File(context.cacheDir, "notification_emoji"),
        )

    private fun clearAllDiagnosticDirs() {
        val dirs = allDirs()
        listOf(
            dirs.dictation,
            dirs.dmCreate,
            dirs.performance,
            dirs.startupFiles,
            dirs.startupCache,
            dirs.notificationEmoji,
        ).forEach { it.deleteRecursively() }
    }

    private fun account(label: String) =
        StateRecords.accountSummary(
            label = label,
            accountIdHex =
                label
                    .hashCode()
                    .toUInt()
                    .toString(16)
                    .padStart(8, '0'),
            signedOut = false,
            running = true,
        )
}
