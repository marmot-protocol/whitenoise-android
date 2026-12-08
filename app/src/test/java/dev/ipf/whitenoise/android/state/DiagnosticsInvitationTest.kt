package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AuditLogDeleteResultFfi
import dev.ipf.marmotkit.AuditLogFileFfi
import dev.ipf.marmotkit.AuditLogSettingsFfi
import dev.ipf.marmotkit.AuditOtlpConfigV5Ffi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.UsageDiagnosticsDecisionFfi
import dev.ipf.marmotkit.UsageDiagnosticsSettingsFfi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

/** A new install records locally, unshared, until the deferred question is answered or 24 hours pass. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DiagnosticsInvitationTest {
    private val preferences =
        ApplicationProvider
            .getApplicationContext<Context>()
            .getSharedPreferences("diagnostics-invitation-test", Context.MODE_PRIVATE)
    private var clock = START

    @Before
    fun clear() {
        preferences.edit().clear().commit()
    }

    private fun consent() = AuditUploadConsent(preferences, DiagnosticsInvitation(preferences) { clock })

    /** An unanswered recording sleeps between deadlines and rechecks wall time on screen wake. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun expiryWatcherWaitsForTheDeadlineAndCatchesUpAfterSleep() =
        runTest {
            val context = ApplicationProvider.getApplicationContext<Context>()
            var clockReads = 0
            val invitation =
                DiagnosticsInvitation(preferences) {
                    clockReads++
                    clock
                }
            invitation.start()
            val watcher =
                backgroundScope.launch { invitation.awaitUnansweredRecordingExpiry(context) { invitation.expire() } }
            runCurrent()
            val beforeWait = clockReads

            clock += HOUR
            advanceTimeBy(HOUR)
            runCurrent()
            assertEquals("no periodic reads before the deadline", beforeWait, clockReads)
            assertTrue(invitation.recording)

            clock = START + DIAGNOSTICS_INVITATION_RECORDING_WINDOW_MS
            context.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
            shadowOf(Looper.getMainLooper()).idle()
            runCurrent()
            assertFalse(invitation.recording)
            assertTrue(invitation.purgePending)
            assertTrue(watcher.isCompleted)
        }

    @Test
    fun newInstallRecordsLocallyWithoutUploadOrStartupSheet() =
        runTest {
            val native = Native()
            val consent = consent()
            consent.prepare(native.runtime)
            assertTrue(consent.invitation.pending)
            assertTrue(consent.invitation.recording)
            assertTrue(native.enabled)
            assertFalse(consent.granted)
            assertFalse(consent.requiresChoice)
            assertEquals(listOf("clear-upload", "enable"), native.mutations)
            assertFalse(consent.presented(AuditLogSettingsFfi(true)).enabled)
        }

    @Test
    fun restartInsideTheWindowKeepsRecordingWithoutRestartingIt() =
        runTest {
            consent().prepare(Native().runtime)
            clock = START + HOUR
            val native = Native(enabled = true)
            val reopened = consent()
            reopened.prepare(native.runtime)
            assertTrue(reopened.invitation.recording)
            assertEquals(START + DIAGNOSTICS_INVITATION_RECORDING_WINDOW_MS, reopened.invitation.recordingDeadlineMs)
            assertEquals(listOf("clear-upload"), native.mutations)
        }

    @Test
    fun earlierUsageAnswerNeverStartsLocalRecording() =
        runTest {
            val native = Native(usage = saved(UsageDiagnosticsDecisionFfi.DECLINED))
            val consent = consent()
            consent.prepare(native.runtime)
            assertFalse(consent.invitation.pending)
            assertFalse(native.enabled)
        }

    /** Before the analytics config is applied, MDK reports a saved grant as needing acceptance again. */
    @Test
    fun savedUsageGrantReadBeforeConfigNeverStartsLocalRecording() =
        runTest {
            val native = Native(usage = saved(UsageDiagnosticsDecisionFfi.ACCEPTANCE_REQUIRED))
            val consent = consent()
            consent.prepare(native.runtime)
            assertFalse(consent.invitation.pending)
            assertFalse(native.enabled)
        }

    @Test
    fun legacyTelemetryOptInNeverStartsLocalRecording() =
        runTest {
            val native = Native(usage = NEVER_SAVED.copy(previouslyEnabled = true))
            val consent = consent()
            consent.prepare(native.runtime)
            assertFalse(consent.invitation.pending)
            assertFalse(native.enabled)
        }

    @Test
    fun earlierLogsAnswerNeverStartsLocalRecording() =
        runTest {
            consent().choose(false)
            val native = Native()
            val consent = consent()
            consent.prepare(native.runtime)
            assertFalse(consent.invitation.pending)
            assertFalse(native.enabled)
        }

    @Test
    fun unansweredRecordingEndsAfterADayAndQueuesDeletion() =
        runTest {
            consent().prepare(Native().runtime)
            clock = START + DIAGNOSTICS_INVITATION_RECORDING_WINDOW_MS
            val native = Native(enabled = true)
            val reopened = consent()
            reopened.prepare(native.runtime)
            assertFalse(native.enabled)
            assertTrue(reopened.invitation.pending)
            assertFalse(reopened.invitation.recording)
            assertTrue(reopened.invitation.purgePending)
            assertNull(reopened.invitation.recordingDeadlineMs)
        }

    @Test
    fun clockMovedBackwardsEndsRecordingInsteadOfExtendingIt() {
        val invitation = DiagnosticsInvitation(preferences) { clock }
        invitation.start()
        clock = START - 1
        assertTrue(invitation.recordingDue())
    }

    @Test
    fun runningExpiryStopsTheRecorderAndDeletesTheLogs() =
        runTest {
            val native = Native()
            val consent = consent()
            consent.prepare(native.runtime)
            clock = START + DIAGNOSTICS_INVITATION_RECORDING_WINDOW_MS
            assertTrue(consent.expireUnansweredRecording(native.runtime))
            assertFalse(native.enabled)
            consent.purgeUnsharedLogs { native.runtime.deleteUnsharedAuditLogs() }
            assertEquals(listOf(SEGMENT), native.deleted)
            assertFalse(consent.invitation.purgePending)
        }

    @Test
    fun declineSettlesTheQuestionAndDeletesEverythingButTheKeyRevealRecord() =
        runTest {
            val native = Native()
            val consent = consent()
            consent.prepare(native.runtime)
            consent.choose(false)
            assertFalse(consent.invitation.pending)
            assertTrue(consent.invitation.purgePending)
            consent.purgeUnsharedLogs { native.runtime.deleteUnsharedAuditLogs() }
            assertEquals(listOf(SEGMENT), native.deleted)
            assertFalse(consent.invitation.purgePending)
        }

    @Test
    fun failedDeletionStaysQueuedForTheNextStart() =
        runTest {
            val native = Native(failDelete = true)
            val consent = consent()
            consent.prepare(native.runtime)
            consent.choose(false)
            consent.purgeUnsharedLogs { native.runtime.deleteUnsharedAuditLogs() }
            assertTrue(consent().invitation.purgePending)
        }

    @Test
    fun grantSettlesTheQuestionAndKeepsTheLogsForUpload() =
        runTest {
            val native = Native()
            val consent = consent()
            consent.prepare(native.runtime)
            consent.choose(true)
            assertFalse(consent.invitation.pending)
            assertFalse(consent.invitation.purgePending)
            assertTrue(consent.granted)
            assertTrue(consent.presented(AuditLogSettingsFfi(true)).enabled)
            consent.purgeUnsharedLogs { native.runtime.deleteUnsharedAuditLogs() }
            assertEquals(emptyList<String>(), native.deleted)
        }

    @Test
    fun grantAfterTheWindowDeletesTheExpiredLogsBeforeSharing() =
        runTest {
            val native = Native()
            val consent = consent()
            consent.prepare(native.runtime)
            clock = START + DIAGNOSTICS_INVITATION_RECORDING_WINDOW_MS
            consent.grant(native)
            assertEquals(listOf(SEGMENT), native.deleted)
            assertTrue(consent.granted)
            assertFalse(consent.invitation.purgePending)
            assertTrue(native.enabled)
        }

    @Test
    fun failedDeletionAfterTheWindowFailsTheGrantWithTheRecorderStopped() =
        runTest {
            val native = Native(failDelete = true)
            val consent = consent()
            consent.prepare(native.runtime)
            assertTrue(native.enabled)
            clock = START + DIAGNOSTICS_INVITATION_RECORDING_WINDOW_MS
            assertTrue(runCatching { consent.grant(native) }.isFailure)
            assertFalse(consent.granted)
            assertTrue(consent.invitation.purgePending)
            assertFalse(native.enabled)
        }

    @Test
    fun failedDeletionOfDeclinedLogsFailsALaterGrant() =
        runTest {
            val native = Native(failDelete = true)
            val consent = consent()
            consent.prepare(native.runtime)
            consent.applyChoice(
                AuditLogSettingsFfi(false),
                configureUpload = {},
                persistSettings = { native.runtime.setAuditLogSettings(it) },
                purgeLogs = { native.runtime.deleteUnsharedAuditLogs() },
            )
            assertTrue(consent.invitation.purgePending)
            assertTrue(runCatching { consent.grant(native) }.isFailure)
            assertFalse(consent.granted)
            assertTrue(consent.invitation.purgePending)
            assertFalse(native.enabled)
        }

    private suspend fun AuditUploadConsent.grant(native: Native) =
        applyChoice(
            AuditLogSettingsFfi(true),
            configureUpload = {},
            persistSettings = { native.runtime.setAuditLogSettings(it) },
            purgeLogs = { native.runtime.deleteUnsharedAuditLogs() },
        )

    @Test
    fun chatListAsksAfterAConversationOrFiveMinutesOfUse() {
        val invitation = DiagnosticsInvitation(preferences) { clock }
        invitation.start()
        assertFalse(invitation.askable(hasConversations = true))
        invitation.noteReady()
        assertTrue(invitation.askable(hasConversations = true))
        assertFalse(invitation.askable(hasConversations = false))
        assertEquals(DIAGNOSTICS_INVITATION_ASK_DELAY_MS, invitation.askDelayRemainingMs())
        clock = START + DIAGNOSTICS_INVITATION_ASK_DELAY_MS
        assertTrue(invitation.askable(hasConversations = false))
        assertTrue(DiagnosticsInvitation(preferences) { clock }.askable(hasConversations = false))
    }

    private class Native(
        var enabled: Boolean = false,
        val usage: UsageDiagnosticsSettingsFfi = NEVER_SAVED,
        val failDelete: Boolean = false,
    ) {
        val mutations = mutableListOf<String>()
        val deleted = mutableListOf<String>()
        val runtime =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "setAuditOtlpConfigV5" ->
                        (args!!.first() as AuditOtlpConfigV5Ffi).also {
                            mutations += if (it.enabled) "allow-upload" else "clear-upload"
                        }
                    "setAuditLogSource" -> args!!.first()
                    "auditLogSettings" -> AuditLogSettingsFfi(enabled)
                    "setAuditLogSettings" ->
                        (args!![0] as AuditLogSettingsFfi).also {
                            enabled = it.enabled
                            mutations += if (enabled) "enable" else "disable"
                        }
                    "usageDiagnosticsSettings" -> usage
                    "auditLogFiles" -> listOf(file(SEGMENT), file("/logs/$KEY_REVEAL_AUDIT_FILE"))
                    "deleteAuditLogFile" -> {
                        if (failDelete) throw MarmotKitException.Io("permission denied")
                        deleted += args!!.first() as String
                        AuditLogDeleteResultFfi(stillRecording = false)
                    }
                    else -> error("Unexpected native call: ${method.name}")
                }
            } as MarmotInterface

        private fun file(path: String) =
            AuditLogFileFfi(
                accountRef = "personal",
                path = path,
                fileName = path.substringAfterLast('/'),
                sizeBytes = 1uL,
                modifiedAtMs = null,
            )
    }

    private companion object {
        const val START = 1_800_000_000_000L
        const val HOUR = 60L * 60 * 1000
        const val SEGMENT = "/logs/audit-personal-v5.jsonl"
        val NEVER_SAVED =
            UsageDiagnosticsSettingsFfi(UsageDiagnosticsDecisionFfi.ACCEPTANCE_REQUIRED, "", "", 0L, false)

        fun saved(decision: UsageDiagnosticsDecisionFfi): UsageDiagnosticsSettingsFfi {
            val savedAt = START - HOUR
            return UsageDiagnosticsSettingsFfi(decision, "test-policy", "test-registry", savedAt, false)
        }
    }
}
