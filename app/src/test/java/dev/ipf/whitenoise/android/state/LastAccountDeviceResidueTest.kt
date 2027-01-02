package dev.ipf.whitenoise.android.state

import android.app.Application
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AttachmentDownloadPolicyFfi
import dev.ipf.marmotkit.LocalCleanupReportFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.WipeOutcomeFfi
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
import dev.ipf.whitenoise.android.notifications.PushTokenKeyRule
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.lang.reflect.Proxy
import java.util.UUID
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resumeWithException

/**
 * Verifies durable last-account device-residue reconciliation in the wipe journal across pre-removal refreshes,
 * stale cached inventories with deletion failures reported in the wipe receipt, late startup/DM diagnostic callbacks
 * after wipe, and active performance session shutdown (#5398).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LastAccountDeviceResidueTest {
    @get:Rule
    val pushTokenKey = PushTokenKeyRule()

    private val context: Application = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        clearAllDiagnosticDirs()
        unrecordedDeviceResidueCleanups.clear()
        File(context.noBackupFilesDir, "account-wipe-cleanup").deleteRecursively()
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
        unrecordedDeviceResidueCleanups.clear()
        File(context.noBackupFilesDir, "account-wipe-cleanup").deleteRecursively()
    }

    /**
     * An independent account refresh listing the departing account before native removal finishes must keep the
     * wipe-journal device-residue obligation intact so a restart before Android cleanup still deletes diagnostics.
     */
    @Test
    fun preRemovalRefreshPreservesWipeJournalObligationAcrossRestartBeforeAndroidCleanup() =
        runMainLooperTest {
            val dirs = seedAllDeviceDiagnostics()
            val beforeCrash = appStateWithEmptyPostWipeRuntime(listOf(account("only-account")))
            assertTrue(beforeCrash.prepareAccountWipeCleanup("only-account", shareAccount = null, retireSession = true))
            assertEqualsTrue(beforeCrash.readAccountWipeCleanup { pendingFor("only-account")?.deviceResiduePending })

            // Pre-removal refresh still sees the departing account; it must not clear the journal obligation.
            val refreshToken = beforeCrash.accountListLifetime.advance()
            beforeCrash.scheduleAccountResidueReconciliation(listOf(account("only-account")), refreshToken)
            assertTrue(beforeCrash.reconcilePendingLastAccountDeviceResidue(beforeCrash.accounts, refreshToken))
            assertEqualsTrue(beforeCrash.readAccountWipeCleanup { pendingFor("only-account")?.deviceResiduePending })
            assertTrue("pre-removal refresh must not delete active diagnostics", dirs.startupFiles.exists())

            // Stop after the native result returns and before the separate media cache cleanup can run.
            assertTrue(beforeCrash.wipeAccountAndPurgeVoiceDrafts("only-account").localCleanup.completed)
            assertEqualsTrue(beforeCrash.readAccountWipeCleanup { pendingFor("only-account")?.removed })
            val restarted =
                WhiteNoiseAppState(
                    context = context,
                    draftStore = DraftStore.forContext(context),
                    accountIdHexResolver = { null },
                    accounts = emptyList(),
                    activeAccountRef = null,
                )
            val restartToken = restarted.accountListLifetime.advance()
            restarted.scheduleAccountResidueReconciliation(emptyList(), restartToken)
            withTimeout(5_000) {
                while (restarted.readAccountWipeCleanup { pendingFor("only-account") } != null) delay(10)
            }
            assertFalse(dirs.dictation.exists())
            assertFalse(dirs.dmCreate.exists())
            assertFalse(dirs.performance.exists())
            assertFalse(dirs.startupFiles.exists())
            assertFalse(dirs.notificationEmoji.exists())
        }

    /**
     * When cached memory still holds a stale ghost account during Sign Out & Wipe and the native list confirms zero
     * accounts, a deletion failure surfaces in the wipe receipt and retains the wipe-journal record until retry.
     */
    @Test
    fun staleCachedInventoryDeletionFailureAppearsInWipeReceiptAndRetries() =
        runMainLooperTest {
            val dirs = seedAllDeviceDiagnostics()
            val state = appStateWithEmptyPostWipeRuntime(cachedAccounts = listOf(account("leaving"), account("ghost")))

            assertTrue(dirs.startupFiles.setWritable(false))
            val completion =
                try {
                    checkNotNull(state.signOutAndWipeActiveAccount())
                } finally {
                    assertTrue(dirs.startupFiles.setWritable(true))
                }

            assertTrue(completion.native.localCleanup.completed)
            assertFalse("failed deferred device-residue deletion must not yield a clean wipe", completion.report.clean)
            val localStage = completion.report.stages.single { it.stage == WipeStage.WipingLocalData }
            assertTrue("wipe receipt must report the local cleanup failure", localStage.failures.isNotEmpty())
            assertTrue("undeleted startup file remains until retry", dirs.startupFiles.exists())
            assertEqualsTrue(state.readAccountWipeCleanup { pendingFor("leaving")?.deviceResiduePending })

            val retryToken = state.accountListLifetime.advance()
            state.scheduleAccountResidueReconciliation(emptyList(), retryToken)
            withTimeout(5_000) {
                while (state.readAccountWipeCleanup { pendingFor("leaving") } != null) delay(10)
            }
            assertFalse(dirs.dictation.exists())
            assertFalse(dirs.dmCreate.exists())
            assertFalse(dirs.performance.exists())
            assertFalse(dirs.startupFiles.exists())
            assertFalse(dirs.notificationEmoji.exists())
            assertNull(state.readAccountWipeCleanup { pendingFor("leaving") })
        }

    /**
     * When stale cached accounts defer device cleanup and the journal record becomes unreadable before the native list
     * confirms zero accounts, reconciliation still cleans device diagnostics and preserves the unreadable record.
     */
    @Test
    fun unreadableJournalOnConfirmedEmptyInventoryStillCleansDiagnosticsAndPreservesRecord() =
        runMainLooperTest {
            val dirs = seedAllDeviceDiagnostics()
            val journalDir = File(context.noBackupFilesDir, "account-wipe-cleanup")
            val state =
                appStateWithEmptyPostWipeRuntime(
                    cachedAccounts = listOf(account("leaving"), account("ghost")),
                    onPostWipeListAccounts = { corruptAllJournalRecords(journalDir) },
                )

            val completion = checkNotNull(state.signOutAndWipeActiveAccount())

            assertTrue(completion.native.localCleanup.completed)
            assertTrue("successful confirmed-empty cleanup should keep wipe report clean", completion.report.clean)
            assertFalse(dirs.dictation.exists())
            assertFalse(dirs.dmCreate.exists())
            assertFalse(dirs.performance.exists())
            assertFalse(dirs.startupFiles.exists())
            assertFalse(dirs.notificationEmoji.exists())
            val scan = state.readAccountWipeCleanup { scan() }
            assertNotNull(scan)
            assertTrue("unreadable wipe-journal record must stay on disk for recovery", scan!!.hasUnreadable)
        }

    /**
     * When stale cached accounts defer device cleanup, the journal becomes unreadable, and confirmed-empty deletion
     * fails, the wipe receipt reports the failure and a later restart still cleans diagnostics via `scan()`.
     */
    @Test
    fun unreadableJournalDeletionFailureReportsInReceiptAndRetriesAfterRestart() =
        runMainLooperTest {
            val dirs = seedAllDeviceDiagnostics()
            val journalDir = File(context.noBackupFilesDir, "account-wipe-cleanup")
            val state =
                appStateWithEmptyPostWipeRuntime(
                    cachedAccounts = listOf(account("leaving"), account("ghost")),
                    onPostWipeListAccounts = { corruptAllJournalRecords(journalDir) },
                )

            assertTrue(dirs.startupFiles.setWritable(false))
            val completion =
                try {
                    checkNotNull(state.signOutAndWipeActiveAccount())
                } finally {
                    assertTrue(dirs.startupFiles.setWritable(true))
                }

            assertFalse("failed deletion with unreadable journal must not report a clean wipe", completion.report.clean)
            val localStage = completion.report.stages.single { it.stage == WipeStage.WipingLocalData }
            assertTrue("wipe receipt must report the local cleanup failure", localStage.failures.isNotEmpty())
            assertTrue("undeleted startup file remains until retry", dirs.startupFiles.exists())
            assertEqualsTrue(state.readAccountWipeCleanup { scan()?.hasUnreadable })

            // Simulate process restart with no in-memory fallback: scan() alone detects the unreadable record.
            unrecordedDeviceResidueCleanups.clear()
            val restarted =
                WhiteNoiseAppState(
                    context = context,
                    draftStore = DraftStore.forContext(context),
                    accountIdHexResolver = { null },
                    accounts = emptyList(),
                    activeAccountRef = null,
                )
            val token = restarted.accountListLifetime.advance()
            restarted.scheduleAccountResidueReconciliation(emptyList(), token)
            withTimeout(5_000) {
                while (dirs.startupFiles.exists()) delay(10)
            }
            assertFalse(dirs.dictation.exists())
            assertFalse(dirs.dmCreate.exists())
            assertFalse(dirs.performance.exists())
            assertFalse(dirs.startupFiles.exists())
            assertFalse(dirs.notificationEmoji.exists())
            assertEqualsTrue(restarted.readAccountWipeCleanup { scan()?.hasUnreadable })
        }

    /**
     * A same-process retry after a failed confirmed-empty deletion with an unreadable journal must clean device
     * diagnostics without letting `retryAccountWipeCleanup` overwrite or delete the unreadable private-data record.
     */
    @Test
    fun sameProcessRetryAfterUnreadableJournalDeletionFailureCleansDiagnosticsAndPreservesRecord() =
        runMainLooperTest {
            val dirs = seedAllDeviceDiagnostics()
            val journalDir = File(context.noBackupFilesDir, "account-wipe-cleanup")
            val state =
                appStateWithEmptyPostWipeRuntime(
                    cachedAccounts = listOf(account("leaving"), account("ghost")),
                    onPostWipeListAccounts = { corruptAllJournalRecords(journalDir) },
                )

            assertTrue(dirs.startupFiles.setWritable(false))
            val completion =
                try {
                    checkNotNull(state.signOutAndWipeActiveAccount())
                } finally {
                    assertTrue(dirs.startupFiles.setWritable(true))
                }

            assertFalse("failed deletion must not yield a clean wipe", completion.report.clean)
            assertTrue(
                "in-process fallback must record the failed device cleanup",
                "leaving" in unrecordedDeviceResidueCleanups,
            )
            assertTrue(
                "device-only fallback must stay out of private journal retries while record is unreadable",
                state.readAccountWipeCleanup { pendingAccountWipeRetryEntries().none { it.account == "leaving" } },
            )

            // Same-process empty-list reconciliation (retaining in-memory fallback): cleans diagnostics, keeps record.
            val retryToken = state.accountListLifetime.advance()
            state.scheduleAccountResidueReconciliation(emptyList(), retryToken)
            withTimeout(5_000) {
                while (dirs.startupFiles.exists() || "leaving" in unrecordedDeviceResidueCleanups) delay(10)
            }
            assertFalse(dirs.dictation.exists())
            assertFalse(dirs.dmCreate.exists())
            assertFalse(dirs.performance.exists())
            assertFalse(dirs.startupFiles.exists())
            assertFalse(dirs.notificationEmoji.exists())
            assertEqualsTrue(state.readAccountWipeCleanup { hasRecord("leaving") && scan()?.hasUnreadable == true })
        }

    /**
     * Empty-inventory reconciliation without a wipe-journal obligation clears stale `cacheDir/notification_emoji`
     * while preserving startup diagnostics for a fresh install.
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

    /** The cached and refreshed inventories may omit a survivor even though its recoverable files exist. */
    @Test
    fun apparentLastAccountDoesNotDeleteAnOmittedAccountsPhotoQueue() =
        runMainLooperTest {
            val state = appStateWithEmptyPostWipeRuntime(listOf(account("leaving")))
            val leaving = seedOutgoingMedia(context, "leaving")
            val survivor = seedOutgoingMedia(context, "omitted")
            val completion = checkNotNull(state.signOutAndWipeActiveAccount())

            assertTrue(completion.native.localCleanup.completed)
            assertTrue(leaving.journaled.none(File::exists))
            assertTrue(survivor.journaled.all(File::isFile))
        }

    /** A malformed survivor record must prevent broad deletion through both direct cleanup and startup replay. */
    @Test
    fun apparentLastAccountKeepsUnknownPhotosUntilItsSurvivorJournalCanBeRead() =
        runMainLooperTest {
            val state = appStateWithEmptyPostWipeRuntime(listOf(account("leaving")))
            val survivor = seedOutgoingMedia(context, "omitted")
            val root = attachmentCollectionJournalDirectory(context.noBackupFilesDir)
            val record = root.walkTopDown().single(File::isFile)
            val saved = record.readBytes()
            record.writeText("{truncated")
            val completion = checkNotNull(state.signOutAndWipeActiveAccount())

            assertTrue(completion.native.localCleanup.completed)
            assertFalse(completion.report.clean)
            assertTrue((survivor.journaled + survivor.loose).all(File::isFile))
            record.writeBytes(saved)
            val token = state.accountListLifetime.capture()
            withTimeout(5_000) { state.retryAccountWipeCleanup(emptyList(), token).join() }
            assertTrue(survivor.journaled.all(File::isFile))
        }

    /** Populates every device-wide diagnostic store and notification-emoji cache for wipe assertions. */
    private fun seedAllDeviceDiagnostics(): Dirs {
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
        return dirs
    }

    /** Builds an AppState backed by a fake runtime whose post-wipe `listAccounts()` confirms an empty device. */
    @Suppress("UNCHECKED_CAST")
    private fun appStateWithEmptyPostWipeRuntime(
        cachedAccounts: List<AccountSummaryFfi>,
        onPostWipeListAccounts: () -> Unit = {},
    ): WhiteNoiseAppState {
        var wiped = false
        val marmot =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { proxy, method, arguments ->
                when (method.name) {
                    "signOutAndWipe" -> {
                        wiped = true
                        WipeOutcomeFfi(
                            groupsLeft = 0u,
                            groupLeaveFailures = emptyList(),
                            keyPackagesDeleted = 1u,
                            keyPackageFailures = emptyList(),
                            localCleanup = LocalCleanupReportFfi(completed = true, reason = null),
                            groupsLeftToSiblings = 0u,
                            siblingsNotReached = false,
                        )
                    }
                    "listAccounts" ->
                        if (wiped) {
                            onPostWipeListAccounts()
                            emptyList<Any>()
                        } else {
                            cachedAccounts
                        }
                    "attachmentDownloadPolicy" -> AttachmentDownloadPolicyFfi(true, 2_000uL, 300uL, 40uL)
                    "accountUnreadSummary", "chatList" -> emptyList<Any>()
                    "toString" -> "LastAccountDeviceResidueMarmotFake"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === arguments?.firstOrNull()
                    else -> {
                        val failure = UnsupportedOperationException("Unexpected Marmot call: ${method.name}")
                        val continuation = arguments?.lastOrNull() as? Continuation<Any?> ?: throw failure
                        continuation.resumeWithException(failure)
                        COROUTINE_SUSPENDED
                    }
                }
            } as MarmotInterface
        return WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore.forContext(context),
            accountIdHexResolver = { null },
            accounts = cachedAccounts,
            activeAccountRef = cachedAccounts.first().label,
            initialMarmotRuntime = AppMarmotRuntime(rootPath = "test", marmot = marmot),
        )
    }

    private fun corruptAllJournalRecords(journalDir: File) {
        val records = journalDir.listFiles().orEmpty().filter { it.name.endsWith(".json") }
        assertTrue("expected persisted wipe-journal record before corruption", records.isNotEmpty())
        records.forEach { it.writeText("{corrupt-json") }
    }

    private fun assertEqualsTrue(value: Boolean?) {
        assertNotNull(value)
        assertTrue(value == true)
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
        ).forEach {
            it.setWritable(true)
            it.deleteRecursively()
        }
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
