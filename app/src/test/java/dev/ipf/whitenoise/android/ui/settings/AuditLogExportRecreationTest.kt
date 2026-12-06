package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AuditLogFileFfi
import dev.ipf.marmotkit.UsageDiagnosticsDecisionFfi
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * An audit-log export runs on the app-lifetime mutation scope, so it must report back to whichever Diagnostics
 * screen is showing when it ends: an Activity recreation mid-export still opens the destination picker and frees
 * the rows, a picker left open when the screen leaves never strands the rows, and a process restart never
 * restores an export with no job behind it (#4853).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class AuditLogExportRecreationTest {
    @get:Rule val composeRule = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val listing = CountDownLatch(1)
    private val releaseListing = CountDownLatch(1)
    private val picker = RecordingPicker()
    private val restoration = StateRestorationTester(composeRule)
    private lateinit var appState: WhiteNoiseAppState
    private var diagnosticsShown by mutableStateOf(true)

    /** Releases any blocked native read so a failed test cannot strand the mutation scope. */
    @After
    fun releaseBlockedWork() {
        releaseListing.countDown()
    }

    /** Recreated while staging, the screen still offers the destination and the picker opens. */
    @Test
    fun recreationDuringStagingStillOpensThePicker() {
        render()
        startExport()

        restoration.emulateSavedInstanceStateRestore()
        releaseListing.countDown()

        chooseSaveToDevice()
        composeRule.runOnIdle { picker.deliver(null) }
        awaitRowsEnabled()
    }

    /** Recreated while the document is written, the write still ends the export and frees the rows. */
    @Test
    fun recreationDuringTheDocumentWriteFreesTheRows() {
        val uri = Uri.parse("content://audit-export-test/archive")
        val opened = CountDownLatch(1)
        val releaseWrite = CountDownLatch(1)
        val written = ByteArrayOutputStream()
        shadowOf(context.contentResolver).registerOutputStreamSupplier(uri) {
            opened.countDown()
            check(releaseWrite.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) { "Write not released" }
            written
        }
        render()
        startExport()
        releaseListing.countDown()
        chooseSaveToDevice()
        composeRule.runOnIdle { picker.deliver(uri) }
        awaitIdleCondition { opened.count == 0L }
        exportRow().assertIsNotEnabled()

        restoration.emulateSavedInstanceStateRestore()
        releaseWrite.countDown()

        awaitRowsEnabled()
        assertTrue("The archive reached the picked document", written.size() > 0)
    }

    /** Recreated behind the open document picker, the screen still receives the picked document and writes it. */
    @Test
    fun recreationBehindThePickerStillWritesThePickedDocument() {
        val uri = Uri.parse("content://audit-export-test/archive")
        val written = ByteArrayOutputStream()
        shadowOf(context.contentResolver).registerOutputStreamSupplier(uri) { written }
        render()
        startExport()
        releaseListing.countDown()
        chooseSaveToDevice()

        restoration.emulateSavedInstanceStateRestore()
        composeRule.runOnIdle { picker.deliver(uri) }

        awaitRowsEnabled()
        assertTrue("The archive reached the picked document", written.size() > 0)
    }

    /**
     * Leaving Diagnostics while the document picker is open, as when a notification replaces the Settings route,
     * drops the picker's result with the screen, so reopening Diagnostics finds the stored-log actions usable.
     */
    @Test
    fun leavingDiagnosticsBehindThePickerFreesTheRows() {
        render()
        startExport()
        releaseListing.countDown()
        chooseSaveToDevice()

        composeRule.runOnIdle { diagnosticsShown = false }
        composeRule.waitForIdle()
        composeRule.runOnIdle { diagnosticsShown = true }

        awaitRowsEnabled()
    }

    /** A restart behind a running export restores the rows, because no job is left to release them. */
    @Test
    fun restartDuringStagingLeavesTheExportStartable() {
        render()
        startExport()
        exportRow().assertIsNotEnabled()

        appState = auditAppState()
        restoration.emulateSavedInstanceStateRestore()

        awaitRowsEnabled()
        exportRow().performClick()
        composeRule.onNodeWithText("Export diagnostic logs?").assertExists()
        assertEquals(0, picker.launchCount)
    }

    /** Hosts the real Diagnostics screen behind the recording document picker, while [diagnosticsShown] holds. */
    private fun render() {
        appState = auditAppState()
        restoration.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker) {
                WhiteNoiseTheme(darkTheme = false) {
                    if (diagnosticsShown) DiagnosticsImprovementsScreen(appState, onBack = {})
                }
            }
        }
    }

    /** A disposable runtime whose stored audit inventory blocks until the test releases it. */
    private fun auditAppState(): WhiteNoiseAppState {
        val source = File(context.filesDir, "Marmot/audit/audit-segment-01-v5.jsonl")
        source.parentFile!!.mkdirs()
        source.writeText("{\"event\":\"synthetic\"}\n")
        val audit =
            PrivacyAuditFixture(auditFiles = {
                listing.countDown()
                check(releaseListing.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) { "Staging not released" }
                listOf(AuditLogFileFfi("account", source.path, source.name, source.length().toULong(), null))
            })
        return privacyAppState(UsageDiagnosticsDecisionFfi.DECLINED, audit = audit).also { state ->
            runBlocking { state.refreshSecurityPrivacySettings() }
        }
    }

    /** Acknowledges an export and waits until staging is reading the native inventory. */
    private fun startExport() {
        exportRow().performClick()
        composeRule.onNodeWithText("Continue").performClick()
        awaitIdleCondition { listing.count == 0L }
    }

    /** Chooses Save to device on the staged archive's destination dialog and waits for the picker. */
    private fun chooseSaveToDevice() {
        awaitIdleCondition {
            composeRule.onAllNodes(hasText("Save to device")).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Save to device").performClick()
        awaitIdleCondition { picker.launchCount == 1 }
    }

    /** Waits until the export has ended, then checks every stored-log action is usable again. */
    private fun awaitRowsEnabled() {
        awaitIdleCondition {
            composeRule.onAllNodes(hasText(EXPORT) and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        for (label in listOf("Choose audit files", EXPORT, "Clear diagnostic logs")) {
            composeRule.onNodeWithTag("settings.list").performScrollToNode(hasText(label))
            composeRule.onNodeWithText(label).assertIsEnabled()
        }
    }

    /** Waits for [condition], idling the main looper each time because waitUntil alone does not run it. */
    private fun awaitIdleCondition(condition: () -> Boolean) {
        composeRule.waitUntil(TIMEOUT_MILLIS) {
            composeRule.waitForIdle()
            condition()
        }
    }

    /** The Export diagnostic logs row, scrolled into view. */
    private fun exportRow(): SemanticsNodeInteraction {
        composeRule.onNodeWithTag("settings.list").performScrollToNode(hasText(EXPORT))
        return composeRule.onNodeWithText(EXPORT)
    }

    /** Records document requests and delivers results through the registry rememberLauncherForActivityResult uses. */
    private class RecordingPicker :
        ActivityResultRegistry(),
        ActivityResultRegistryOwner {
        override val activityResultRegistry: ActivityResultRegistry get() = this
        var launchCount = 0
            private set
        private var requestCode: Int? = null

        /** Captures the request without handing it to another application. */
        override fun <I, O> onLaunch(
            requestCode: Int,
            contract: ActivityResultContract<I, O>,
            input: I,
            options: ActivityOptionsCompat?,
        ) {
            this.requestCode = requestCode
            launchCount++
        }

        /** Returns the picked document, or a cancelled picker for null. */
        fun deliver(uri: Uri?) {
            assertTrue(dispatchResult(requireNotNull(requestCode), uri))
        }
    }

    private companion object {
        const val EXPORT = "Export diagnostic logs"
        const val TIMEOUT_MILLIS = 10_000L
    }
}
