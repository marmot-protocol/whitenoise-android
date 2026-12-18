package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.ipf.marmotkit.AuditLogFileFfi
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Audit dialogs keep their asynchronous work owner until the shared exit completes. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h780dp-mdpi")
class AuditPopupMotionTest {
    @get:Rule val rule = createComposeRule()
    private val owner = mutableStateOf("first")
    private val exporting = mutableStateOf(false)
    private var dismissed = 0
    private var completed = 0
    private var finishExport: (() -> Unit)? = null

    @Test fun cancelRetainsTheDialogUntilItsExitFinishes() {
        render()
        rule.mainClock.autoAdvance = false
        rule.onNodeWithText("Cancel").performClick()
        rule.runOnIdle { assertEquals(0, dismissed) }
        rule.mainClock.advanceTimeByFrame()
        rule.onNode(isDialog()).assertExists()
        rule.mainClock.advanceTimeBy(320)
        rule.waitForIdle()
        assertEquals(1, dismissed)
    }

    @Test fun completedExportDispatchesOnceAfterExit() {
        render()
        rule.onNodeWithText("audit-segment-01-v5.jsonl").performClick()
        rule.onNodeWithText("Export").performClick()
        rule.mainClock.autoAdvance = false
        rule.runOnIdle { checkNotNull(finishExport).invoke() }
        rule.runOnIdle { assertEquals(0, completed) }
        rule.mainClock.advanceTimeByFrame()
        rule.onNode(isDialog()).assertExists()
        rule.mainClock.advanceTimeBy(320)
        rule.waitForIdle()
        assertEquals(1, completed)
        rule.runOnIdle { checkNotNull(finishExport).invoke() }
        rule.mainClock.advanceTimeBy(320)
        assertEquals(1, completed)
    }

    @Test fun ownerReplacementCancelsAnAcceptedExportCompletion() {
        render()
        rule.onNodeWithText("audit-segment-01-v5.jsonl").performClick()
        rule.onNodeWithText("Export").performClick()
        rule.mainClock.autoAdvance = false
        rule.runOnIdle {
            checkNotNull(finishExport).invoke()
            owner.value = "replacement"
        }
        rule.mainClock.advanceTimeBy(400)
        rule.waitForIdle()
        assertEquals(0, completed)
        rule.onNode(isDialog()).assertExists()
    }

    @Test fun busyExportKeepsBothTerminalButtonsDisabled() {
        render()
        rule.onNodeWithText("audit-segment-01-v5.jsonl").performClick()
        rule.runOnIdle { exporting.value = true }
        rule.onNodeWithText("Cancel").assertIsNotEnabled()
        rule.onNodeWithText("Export").assertIsNotEnabled()
        assertEquals(0, dismissed)
    }

    @Test fun stagedExportKeepsSpinnerThroughExitAndClearsAfterOnStaged() {
        val stagedFile = CompletableDeferred<File>()
        val file =
            AuditLogFileFfi("synthetic", "/synthetic/1", "audit-segment-01-v5.jsonl", 880_000uL, 1_762_856_400_000uL)
        var exportingAtStaged: Boolean? = null
        var stagedCount = 0
        rule.setContent {
            val scope = rememberCoroutineScope()
            CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                WhiteNoiseTheme(darkTheme = true, amoled = true, fontScale = 1f) {
                    AuditLogPickerDialog(
                        result = Result.success(listOf(file)),
                        exporting = exporting.value,
                        onDismiss = { dismissed++ },
                        onExport = {
                            if (!exporting.value) {
                                launchAuditLogExportStage(
                                    scope = scope,
                                    setExporting = { exporting.value = it },
                                    isOwnerCurrent = { true },
                                    stage = { stagedFile.await() },
                                    onFailure = {},
                                    onStaged = {
                                        exportingAtStaged = exporting.value
                                        stagedCount++
                                    },
                                )
                            }
                        },
                        onRetry = {},
                        ownerKey = owner.value,
                    )
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("audit-segment-01-v5.jsonl").performClick()
        rule.onNodeWithText("Export").performClick()
        rule.onNodeWithTag(AUDIT_EXPORT_SPINNER_TAG, useUnmergedTree = true).assertExists()
        assertTrue(exporting.value)
        rule.mainClock.autoAdvance = false
        rule.runOnIdle { stagedFile.complete(File("/synthetic/staged.zip")) }
        rule.mainClock.advanceTimeBy(100)
        rule.onNode(isDialog()).assertExists()
        rule.onNodeWithTag(AUDIT_EXPORT_SPINNER_TAG, useUnmergedTree = true).assertExists()
        assertTrue("Spinner must stay active until exit completes", exporting.value)
        assertEquals(0, stagedCount)
        rule.mainClock.advanceTimeBy(320)
        rule.waitForIdle()
        assertEquals(1, stagedCount)
        assertEquals(true, exportingAtStaged)
        assertFalse("exporting must clear after onStaged", exporting.value)
        rule.onNodeWithTag(AUDIT_EXPORT_SPINNER_TAG, useUnmergedTree = true).assertDoesNotExist()
    }

    private fun render() {
        val file =
            AuditLogFileFfi("synthetic", "/synthetic/1", "audit-segment-01-v5.jsonl", 880_000uL, 1_762_856_400_000uL)
        rule.setContent {
            CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                WhiteNoiseTheme(darkTheme = true, amoled = true, fontScale = 1f) {
                    AuditLogPickerDialog(
                        result = Result.success(listOf(file)),
                        exporting = exporting.value,
                        onDismiss = { dismissed++ },
                        onExport = { finishExport = { close { completed++ } } },
                        onRetry = {},
                        ownerKey = owner.value,
                    )
                }
            }
        }
        rule.waitForIdle()
    }
}
