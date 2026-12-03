package dev.ipf.whitenoise.android.diagnostics

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.audio.DictationDiagnostics
import dev.ipf.whitenoise.android.audio.simulateReleaseDiagnosticLogcatForTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLog

/** Real dictation and creation records stay out of release Logcat until local diagnostics are enabled (#4621). */
@RunWith(RobolectricTestRunner::class)
class ReleaseDiagnosticLogcatTest {
    @Before
    fun attach() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        DictationDiagnostics.attach(context)
        DmCreationDiagnostics.attach(context)
        ShadowLog.clear()
    }

    @After
    fun detach() {
        simulateReleaseDiagnosticLogcatForTest(false)
        DictationDiagnostics.setEnabled(false)
        DmCreationDiagnostics.setEnabled(false)
        DictationDiagnostics.clear()
        DmCreationDiagnostics.clear()
        ShadowLog.clear()
    }

    @Test
    fun releaseBuildWithDiagnosticsOffWritesNoDiagnosticLines() {
        simulateReleaseDiagnosticLogcatForTest(true)
        DictationDiagnostics.setEnabled(false)
        DmCreationDiagnostics.setEnabled(false)

        recordBoth()

        assertEquals(emptyList<String>(), messages(DICTATION_TAG))
        assertEquals(emptyList<String>(), messages(CREATION_TAG))
    }

    @Test
    fun releaseBuildWithDiagnosticsOnWritesOnlySanitizedLines() {
        simulateReleaseDiagnosticLogcatForTest(true)
        DictationDiagnostics.setEnabled(true)
        DmCreationDiagnostics.setEnabled(true)

        recordBoth()

        assertTrue(messages(DICTATION_TAG).single().startsWith("event=session_started session=4 active_session="))
        val creation = messages(CREATION_TAG)
        assertEquals(2, creation.size)
        assertTrue(creation.last().contains("operation=group_invite"))
        assertTrue(creation.last().contains("failure=unknown"))
        creation.forEach { line -> PRIVATE_TEXT.forEach { assertFalse(line, line.contains(it)) } }
        assertTrue(ShadowLog.getLogsForTag(CREATION_TAG).all { it.throwable == null })
    }

    /** Debug builds keep the developer trace while diagnostics are off. */
    @Test
    fun debugBuildKeepsTheDeveloperTrace() {
        DictationDiagnostics.setEnabled(false)
        DmCreationDiagnostics.setEnabled(false)

        recordBoth()

        assertEquals(1, messages(DICTATION_TAG).size)
        assertEquals(2, messages(CREATION_TAG).size)
    }

    private fun recordBoth() {
        DictationDiagnostics.record("event=session_started session=4")
        val attempt = DmCreationInteraction(operation = CreationOperation.GROUP_INVITE).nextAttempt()
        attempt.record(DmCreationPhase.CREATE, DmCreationOutcome.START)
        attempt.failed(DmCreationPhase.CREATE, IllegalStateException("npub-secret wss://private.example payload"))
    }

    private fun messages(tag: String): List<String> = ShadowLog.getLogsForTag(tag).map { it.msg }

    private companion object {
        const val DICTATION_TAG = "WNDictation"
        const val CREATION_TAG = "GroupCreation"
        val PRIVATE_TEXT = listOf("npub-secret", "private.example", "payload")
    }
}
