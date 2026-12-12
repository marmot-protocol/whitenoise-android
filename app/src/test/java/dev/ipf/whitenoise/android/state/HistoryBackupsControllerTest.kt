package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.BackupRestorePhaseFfi
import dev.ipf.marmotkit.BackupRestoreStatusFfi
import dev.ipf.marmotkit.BackupSettingsFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.RecoveryWordsFfi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryBackupsControllerTest {
    @Test fun confirmationFeedbackMatchesCompleteAsciiWords() {
        val setup = RecoveryWordsSetup(listOf("ripple", "river"), listOf(1, 2)).confirming()
        assertNull(setup.matchesAnswer(0, "rip"))
        assertEquals(true, setup.matchesAnswer(0, " RIPPLE "))
        assertEquals(false, setup.matchesAnswer(0, "rıpple"))
        assertEquals(false, setup.matchesAnswer(0, "river"))
        assertEquals(true, setup.matchesAnswer(1, "river"))
    }

    @Test fun statusFollowsMdkSettings() =
        runTest {
            val fake = FakeBackups()
            val controller = controller(fake)
            listOf(
                BackupSettingsFfi(false, false) to HistoryBackupStatus.Off,
                BackupSettingsFfi(true, false) to HistoryBackupStatus.On(thisDeviceWrites = false),
                BackupSettingsFfi(true, true) to HistoryBackupStatus.On(thisDeviceWrites = true),
            ).forEach { (settings, expected) ->
                fake.settings = settings
                refresh(controller)
                assertEquals(expected, controller.state.value.status)
            }
        }

    @Test fun withoutAnEligibleAccountTheScreenStaysLoadingAndSendsNothing() =
        runTest {
            val controller = HistoryBackupsController(access = null, scope = this)
            controller.refresh()
            controller.beginSetup()
            runCurrent()
            assertEquals(HistoryBackupsState(), controller.state.value)
        }

    @Test fun aBuildWithoutDeviceGroupsShowsUnavailableRatherThanAFailure() =
        runTest {
            val fake = FakeBackups().apply { settingsError = refused("roster_unsupported") }
            val controller = controller(fake)
            refresh(controller)
            assertEquals(HistoryBackupStatus.Unavailable, controller.state.value.status)
            fake.settingsError = MarmotKitException.Runtime("io")
            refresh(controller)
            assertEquals(HistoryBackupStatus.LoadFailed, controller.state.value.status)
        }

    @Test fun wrongWordsKeepTheSetupAndARightAnswerTurnsBackupsOn() =
        runTest {
            val fake = FakeBackups()
            val controller = controllerInSetup(fake)
            val setup = controller.state.value.setup!!
            assertEquals(WORDS, setup.words)
            assertEquals(listOf(3, 9), setup.confirmPositions)
            controller.continueToConfirm()
            val confirming = controller.state.value.setup!!
            assertTrue(confirming.confirming)
            assertTrue(confirming.words.isEmpty())
            assertEquals(listOf(3, 9), confirming.confirmPositions)
            fake.confirmError = refused("recovery_words_mismatch")
            confirm(controller, listOf("nope", "nope"))
            assertEquals(HistoryBackupProblem.WrongWords, controller.state.value.problem)
            assertTrue(
                controller.state.value.setup!!
                    .confirming,
            )
            assertNull(controller.state.value.running)
            fake.confirmError = null
            fake.settings = BackupSettingsFfi(enabled = true, thisDeviceWrites = true)
            confirm(controller, listOf(" Gamma ", "india"))
            assertEquals(listOf("Gamma", "india"), fake.confirmed.last())
            assertNull(controller.state.value.setup)
            assertNull(controller.state.value.problem)
            assertEquals(HistoryBackupStatus.On(thisDeviceWrites = true), controller.state.value.status)
            assertEquals(0, fake.cancelledWords)
        }

    @Test fun cancellingOrLeavingSetupForgetsTheWordsHereAndInMdk() =
        runTest {
            val fake = FakeBackups()
            val controller = controllerInSetup(fake)
            controller.cancelSetup()
            runCurrent()
            assertNull(controller.state.value.setup)
            assertEquals(1, fake.cancelledWords)
            assertEquals(0, fake.turnedOff)
            controller.beginSetup()
            runCurrent()
            controller.close()
            runCurrent()
            assertNull(controller.state.value.setup)
            assertEquals(2, fake.cancelledWords)
            controller.beginSetup()
            runCurrent()
            assertEquals(2, fake.begun)
        }

    @Test fun leavingWhileWordsAreBeingMadeStillForgetsThem() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val fake = FakeBackups().apply { beginGate = gate }
            val controller = controllerInSetup(fake)
            controller.close()
            runCurrent()
            assertEquals(0, fake.cancelledWords)
            gate.complete(Unit)
            runCurrent()
            assertTrue(fake.cancelledWords >= 1)
            assertNull(controller.state.value.setup)
        }

    @Test fun setupCannotBeCancelledWhileAConfirmationIsSent() =
        runTest {
            val fake = FakeBackups()
            val controller = controllerInSetup(fake)
            controller.continueToConfirm()
            val gate = CompletableDeferred<Unit>()
            fake.confirmGate = gate
            confirm(controller)
            controller.cancelSetup()
            runCurrent()
            assertEquals(0, fake.cancelledWords)
            assertNotNull(controller.state.value.setup)
            gate.complete(Unit)
            runCurrent()
            assertNull(controller.state.value.setup)
            assertEquals(0, fake.cancelledWords)
        }

    @Test fun anAcceptedConfirmationEndsSetupEvenIfTheFollowUpReadFails() =
        runTest {
            val fake = FakeBackups()
            val controller = controllerInSetup(fake)
            fake.settingsError = MarmotKitException.Runtime("io")
            confirm(controller)
            assertNull(controller.state.value.setup)
            assertEquals(HistoryBackupStatus.LoadFailed, controller.state.value.status)
        }

    @Test fun leavingDuringAConfirmationLetsItSettleBeforeForgetting() =
        runTest {
            val fake = FakeBackups()
            val controller = controllerInSetup(fake)
            val gate = CompletableDeferred<Unit>()
            fake.confirmGate = gate
            confirm(controller)
            controller.close()
            runCurrent()
            assertEquals(0, fake.cancelledWords)
            gate.complete(Unit)
            runCurrent()
            assertEquals(1, fake.confirmed.size)
            assertEquals(1, fake.cancelledWords)
        }

    @Test fun wordsMadeForARetiredOwnerAreForgottenAtOnce() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val fake = FakeBackups().apply { beginGate = gate }
            var current = true
            val controller = controller(fake, isCurrent = { current })
            controller.beginSetup()
            runCurrent()
            current = false
            gate.complete(Unit)
            runCurrent()
            assertNull(controller.state.value.setup)
            assertEquals(1, fake.cancelledWords)
        }

    @Test fun anExpiredSetupIsDroppedAndBusyKeepsIt() =
        runTest {
            val fake = FakeBackups()
            val controller = controllerInSetup(fake)
            fake.confirmError = refused("device_group_busy")
            confirm(controller)
            assertEquals(HistoryBackupProblem.Busy, controller.state.value.problem)
            assertNotNull(controller.state.value.setup)
            fake.confirmError = refused("recovery_words_not_started")
            confirm(controller)
            assertEquals(HistoryBackupProblem.SetupExpired, controller.state.value.problem)
            assertNull(controller.state.value.setup)
        }

    @Test fun oneActionRunsAtATime() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val fake = FakeBackups().apply { beginGate = gate }
            val controller = controllerInSetup(fake)
            assertEquals(HistoryBackupAction.BeginSetup, controller.state.value.running)
            controller.turnOff()
            controller.beginSetup()
            runCurrent()
            gate.complete(Unit)
            runCurrent()
            assertEquals(1, fake.begun)
            assertEquals(0, fake.turnedOff)
            assertNull(controller.state.value.running)
        }

    @Test fun aRetiredOwnerNeverAppliesLateAnswers() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val fake = FakeBackups().apply { beginGate = gate }
            var current = true
            val controller = controller(fake, isCurrent = { current })
            controller.beginSetup()
            runCurrent()
            current = false
            gate.complete(Unit)
            runCurrent()
            assertNull(controller.state.value.setup)
            assertNull(controller.state.value.problem)
        }

    @Test fun restoreReportsProgressRefusalsAndCancellation() =
        runTest {
            val fake = FakeBackups()
            val controller = controller(fake)
            fake.restoreError = refused("backup_recovery_words")
            controller.beginRestore("not words")
            runCurrent()
            assertEquals(HistoryBackupProblem.InvalidRestoreWords, controller.state.value.problem)
            assertNull(controller.state.value.restore)
            fake.restoreError = null
            fake.restoreStatus = status(BackupRestorePhaseFfi.DISCOVERING, operation = "ab", revision = 2u)
            controller.beginRestore(WORDS.joinToString(" "))
            runCurrent()
            assertEquals(WORDS.joinToString(" "), fake.restoredWith.last())
            val progress = controller.state.value.restore!!
            assertTrue(progress.running)
            assertEquals("ab", progress.operation)
            fake.restoreStatus = status(BackupRestorePhaseFfi.CANCELLED, operation = null, revision = 3u, events = 4u)
            controller.cancelRestore()
            runCurrent()
            assertEquals(listOf("ab"), fake.cancelledRestores)
            val cancelled = controller.state.value.restore!!
            assertEquals(BackupRestorePhaseFfi.CANCELLED, cancelled.phase)
            assertEquals(4L, cancelled.importedMessages)
            assertFalse(cancelled.running)
        }

    @Test fun recoveryWordsNeverAppearInStateText() =
        runTest {
            val controller = controllerInSetup(FakeBackups())
            val text = controller.state.value.toString()
            WORDS.forEach { word -> assertFalse("state text leaked $word", text.contains(word)) }
            assertTrue(text.contains("12 redacted"))
        }

    @Test fun refusalCodesMapToTheirAdvice() {
        listOf(
            refused("roster_unsupported") to HistoryBackupProblem.Unavailable,
            refused("roster_unavailable") to HistoryBackupProblem.RosterUnavailable,
            refused("backup_restore_busy") to HistoryBackupProblem.RestoreBusy,
            refused("backup_recovery_key") to HistoryBackupProblem.InvalidRestoreWords,
            refused("something_new") to HistoryBackupProblem.Failed,
            MarmotKitException.Runtime("roster_unsupported") to HistoryBackupProblem.Failed,
            IllegalStateException("device group refused: roster_unsupported") to HistoryBackupProblem.Failed,
        ).forEach { (error, expected) -> assertEquals(expected, historyBackupProblem(error)) }
    }

    @Test fun aVisitRunsEveryAccountWithinOneBudgetAndReportsFailures() =
        runTest {
            val passes = mutableListOf<String>()
            assertTrue(runDueHistoryBackupPasses(listOf("a", "b"), BUDGET) { passes += it })
            assertEquals(listOf("a", "b"), passes)
            val failing: suspend (String) -> Unit = { if (it == "a") error("closed") else passes += it }
            assertFalse(runDueHistoryBackupPasses(listOf("a", "b"), BUDGET, failing))
            assertEquals(listOf("a", "b", "b"), passes)
            assertFalse(runDueHistoryBackupPasses(listOf("a"), BUDGET) { CompletableDeferred<Unit>().await() })
        }

    private fun TestScope.controller(
        fake: FakeBackups,
        isCurrent: () -> Boolean = { true },
    ) = HistoryBackupsController(fake.apply { current = isCurrent }, scope = this)

    private fun TestScope.refresh(controller: HistoryBackupsController) {
        controller.refresh()
        runCurrent()
    }

    private fun TestScope.confirm(
        controller: HistoryBackupsController,
        words: List<String> = listOf("gamma", "india"),
    ) {
        controller.confirm(words)
        runCurrent()
    }

    private fun TestScope.controllerInSetup(fake: FakeBackups) =
        controller(fake).also {
            it.beginSetup()
            runCurrent()
        }

    private class FakeBackups : HistoryBackupsAccess {
        var current: () -> Boolean = { true }
        var settings = BackupSettingsFfi(enabled = false, thisDeviceWrites = false)
        var settingsError: Exception? = null
        var confirmError: Exception? = null
        var restoreError: Exception? = null
        var beginGate: CompletableDeferred<Unit>? = null
        var confirmGate: CompletableDeferred<Unit>? = null
        var restoreStatus = status(BackupRestorePhaseFfi.IDLE, operation = null, revision = 0u)
        var begun = 0
        var cancelledWords = 0
        var turnedOff = 0
        val confirmed = mutableListOf<List<String>>()
        val restoredWith = mutableListOf<String>()
        val cancelledRestores = mutableListOf<String>()

        override fun isCurrent(): Boolean = current()

        override suspend fun settings(): BackupSettingsFfi {
            settingsError?.let { throw it }
            return settings
        }

        override suspend fun beginWords(): RecoveryWordsFfi {
            begun++
            beginGate?.await()
            return RecoveryWordsFfi(WORDS, listOf(3u, 9u))
        }

        override suspend fun confirmWords(answers: List<String>) {
            confirmed += answers
            confirmGate?.await()
            confirmError?.let { throw it }
        }

        override suspend fun forgetWords() {
            cancelledWords++
        }

        override suspend fun turnOff() {
            turnedOff++
        }

        override suspend fun beginRestore(words: String): BackupRestoreStatusFfi {
            restoredWith += words
            restoreError?.let { throw it }
            return restoreStatus
        }

        override suspend fun cancelRestore(operation: String) {
            cancelledRestores += operation
        }

        override suspend fun restoreStatus(): BackupRestoreStatusFfi = restoreStatus

        override suspend fun followRestore(onStatus: (BackupRestoreStatusFfi) -> Unit) = Unit
    }

    private companion object {
        const val BUDGET = 60_000L
        val WORDS = "alpha beta Gamma delta echo foxtrot golf hotel india juliet kilo lima".split(' ')

        fun refused(code: String) = MarmotKitException.Runtime("device group refused: $code")

        fun status(
            phase: BackupRestorePhaseFfi,
            operation: String?,
            revision: ULong,
            events: ULong = 0u,
        ) = BackupRestoreStatusFfi(operation, phase, 0u, events, 0u, 0u, 0u, revision)
    }
}
