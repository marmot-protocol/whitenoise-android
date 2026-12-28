@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import dev.ipf.marmotkit.AuditLogFileFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownCodeBlockKindFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.whitenoise.android.BackOptInFixtureActivity
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.BubbleTheme
import dev.ipf.whitenoise.android.state.TransientNotice
import dev.ipf.whitenoise.android.state.TransientNoticeKind
import dev.ipf.whitenoise.android.ui.MarkdownMessageBody
import dev.ipf.whitenoise.android.ui.TtsActiveLeaves
import dev.ipf.whitenoise.android.ui.TtsLeafHighlight
import dev.ipf.whitenoise.android.ui.common.LocalTopNoticeHost
import dev.ipf.whitenoise.android.ui.common.SpeechChoiceDialog
import dev.ipf.whitenoise.android.ui.common.SpeechChoiceEditor
import dev.ipf.whitenoise.android.ui.common.TopNoticeHost
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseFilterChip
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTextField
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real-clock recordings of shared controls. The hosts never connect to speech, audit or preference services. */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class SettingsFeedbackMotionDeviceTest {
    @get:Rule
    val scenario = ActivityScenarioRule(BackOptInFixtureActivity::class.java)

    /** Capture tonal chip selection, an actual Settings disclosure and the scaffold's two notice treatments. */
    @Test
    fun appearanceDisclosureChipsAndNoticesUseTheSettingsBar() {
        val preview = AppearancePreviewState()
        var notice by mutableStateOf<TransientNotice?>(null)
        val host = TopNoticeHost(SnackbarHostState(), notice = { notice })
        var dismissed = false
        val scene =
            SettingsRecording(scenario, amoled = false) {
                val scope = rememberCoroutineScope()
                CompositionLocalProvider(LocalTopNoticeHost provides host) {
                    SettingsScaffold(title = "Appearance", onBack = {}) {
                        SettingsList {
                            item { AppearanceAccessibilitySample(preview, BubbleTheme.Dark, null, null) }
                            item {
                                ExampleControls {
                                    scope.launch {
                                        val result =
                                            host.snackbarHostState.showSnackbar(
                                                SNACK,
                                                duration = SnackbarDuration.Indefinite,
                                            )
                                        dismissed = result == SnackbarResult.Dismissed
                                    }
                                }
                            }
                        }
                    }
                }
            }
        val disclosure = scene.text(R.string.appearance_accessibility_preview)
        scene.hold(disclosure)
        scene.tap(disclosure)
        scene.hold(scene.text(R.string.appearance_preview_rtl))
        scene.tap(scene.text(R.string.appearance_preview_rtl))
        scene.hold(scene.text(R.string.appearance_preview_large_text))
        scene.tap(scene.text(R.string.appearance_preview_large_text))
        scene.hold(disclosure)
        scenario.scenario.onActivity { assertTrue(preview.expanded && preview.rtl && preview.largeText) }
        scene.tap(disclosure)
        scene.hold(By.text("Ocean"))
        scenario.scenario.onActivity { assertFalse(preview.expanded) }
        scene.tap(By.text("Ocean"))
        scene.hold(By.text("Slate"))
        scene.tap(By.text("Slate"))
        scene.hold(By.text("Ocean"))
        scenario.scenario.onActivity { notice = confirmation(1, "Saved") }
        SystemClock.sleep(READ_MS)
        scenario.scenario.onActivity { notice = confirmation(2, "Appearance updated") }
        SystemClock.sleep(READ_MS)
        scenario.scenario.onActivity { notice = null }
        scene.hold(By.text("Show feedback"))
        scene.tap(By.text("Show feedback"))
        scene.hold(By.text(SNACK))
        val y = scene.find(By.text(SNACK)).visibleCenter.y
        val width = scene.device.displayWidth
        assertTrue(scene.device.swipe(width / 5, y, width * 9 / 10, y, DRAG_STEPS))
        scene.absent(By.text(SNACK))
        scene.hold(By.text("Show feedback"))
        scenario.scenario.onActivity { assertTrue(dismissed) }
    }

    /** Exercise native details, a reversal and automatic opening when the active word enters the code block. */
    @Test
    fun markdownDetailsFollowWideCodeAndYieldToManualPan() {
        var active by mutableStateOf<CodeWord?>(null)
        var codeOrigin = Offset.Unspecified
        val document = sampleDocument()
        val scene =
            SettingsRecording(scenario) {
                SettingsScaffold(title = "Release notes", onBack = {}) {
                    MarkdownMessageBody(
                        document = document,
                        modifier = Modifier.fillMaxWidth().padding(20.dp),
                        ttsLeafHighlightResolver = active,
                        ttsSentenceLayoutReporter = { id, _, layout, coordinates ->
                            if (id == CODE_LEAF && layout != null && coordinates?.isAttached == true) {
                                codeOrigin = coordinates.localToWindow(Offset(0f, layout.size.height / 2f))
                            }
                        },
                    )
                }
            }
        val summary = By.text(SUMMARY)
        scene.hold(summary)
        scene.absent(By.text(DETAIL))
        scene.tap(summary)
        scene.hold(By.text(DETAIL))
        val point = scene.find(summary).visibleCenter
        assertTrue(scene.device.click(point.x, point.y))
        SystemClock.sleep(REVERSE_MS)
        assertTrue(scene.device.click(point.x, point.y))
        scene.hold(By.text(DETAIL))
        scene.tap(summary)
        scene.absent(By.text(DETAIL))
        scene.hold(summary)
        scenario.scenario.onActivity { active = CodeWord("val") }
        scene.hold(By.text(DETAIL))
        var start = Offset.Unspecified
        scenario.scenario.onActivity {
            start = codeOrigin
            active = CodeWord("finalCount")
        }
        scene.hold(By.text(DETAIL))
        var followed = Offset.Unspecified
        scenario.scenario.onActivity {
            followed = codeOrigin
            assertTrue("The reader should reveal the last word", followed.x < start.x)
        }
        val width = scene.device.displayWidth
        val y = followed.y.toInt()
        assertTrue(scene.device.swipe(width / 4, y, width * 3 / 4, y, DRAG_STEPS))
        scene.hold(By.text(DETAIL))
        scenario.scenario.onActivity { assertTrue("A manual pan should persist", codeOrigin.x > followed.x) }
    }

    /** Switch speech pages in both directions, then retry a failed synthetic audit inventory and select one file. */
    @Test
    fun speechRateReturnsToChoicesAndAuditPickerRetriesInPlace() {
        var inventory by mutableStateOf<Result<List<AuditLogFileFfi>>?>(null)
        var selection by mutableStateOf<Set<String>>(emptySet())
        val scene =
            SettingsRecording(scenario) {
                DialogLaunchers(
                    inventory = inventory,
                    onRetry = { inventory = null },
                    onExport = { selection = it },
                    exporting = selection.isNotEmpty(),
                )
            }
        scene.hold(By.text("Choose speed"))
        scene.tap(By.text("Choose speed"))
        val custom = scene.text(R.string.tts_rate_custom)
        val apply = scene.text(R.string.tts_rate_apply)
        scene.hold(custom)
        scene.tap(custom)
        scene.hold(apply)
        scene.tap(scene.text(R.string.back))
        scene.absent(apply)
        scene.hold(custom)
        scene.tap(custom)
        scene.hold(apply)
        scene.device.pressBack()
        scene.absent(apply)
        scene.hold(custom)
        scene.tap(scene.text(R.string.cancel))
        scene.absent(custom)

        scene.hold(By.text("Choose logs"))
        scene.tap(By.text("Choose logs"))
        scene.hold(scene.text(R.string.choose_audit_files))
        scenario.scenario.onActivity { inventory = Result.failure(IllegalStateException("Inventory unavailable")) }
        scene.hold(scene.text(R.string.retry))
        scene.tap(scene.text(R.string.retry))
        scene.absent(scene.text(R.string.retry))
        scene.hold(scene.text(R.string.choose_audit_files))
        scenario.scenario.onActivity {
            inventory =
                Result.success(
                    (1..3).map { index ->
                        AuditLogFileFfi("demo", "/demo/$index", "audit-$index.jsonl", 125_000uL, 1_762_856_400_000uL)
                    },
                )
        }
        scene.hold(By.text("audit-2.jsonl"))
        scene.tap(By.text("audit-2.jsonl"))
        scene.hold(scene.text(R.string.export))
        scene.tap(scene.text(R.string.export))
        scene.hold(scene.text(R.string.choose_audit_files))
        scenario.scenario.onActivity { assertEquals(setOf("/demo/2"), selection) }
        scene.absent(scene.text(R.string.choose_audit_files))
        scene.hold(By.text("Choose logs"))
    }

    private companion object {
        const val READ_MS = 850L
        const val REVERSE_MS = 65L
        const val DRAG_STEPS = 55
    }
}

private const val SNACK = "Preview unavailable"
private const val SUMMARY = "Count the samples"
private const val DETAIL = "The count includes all available samples."
private const val CODE_LEAF = "b0/d/b1/code"
private const val CODE = "val samples = morningSamples + afternoonSamples + eveningSamples + nightSamples + finalCount"

/** Use a distinct notice ID for each replacement, even when its text repeats. */
private fun confirmation(
    id: Long,
    text: String,
) = TransientNotice(id, AppText.Plain(text), kind = TransientNoticeKind.Confirmation)

/** Exercise chip selection while the settings bar presents feedback. */
@Composable
private fun ExampleControls(onFeedback: () -> Unit) {
    var selected by remember { mutableStateOf("Slate") }
    SettingsPanel {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("Slate", "Ocean", "Linen").forEach { label ->
                    WhiteNoiseFilterChip(
                        selected = selected == label,
                        onClick = { selected = label },
                        label = { Text(label) },
                        animateSelection = true,
                    )
                }
            }
            WhiteNoiseButton(onClick = onFeedback) { Text("Show feedback") }
        }
    }
}

/** Put a wide code block behind a disclosure to exercise expansion and horizontal scrolling. */
private fun sampleDocument() =
    MarkdownDocumentFfi(
        truncated = false,
        blankLinesBefore = byteArrayOf(0, 0),
        blocks =
            listOf(
                MarkdownBlockFfi.Details(
                    summary = listOf(MarkdownInlineFfi.Text(SUMMARY)),
                    open = false,
                    body =
                        listOf(
                            MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Text(DETAIL))),
                            MarkdownBlockFfi.CodeBlock(MarkdownCodeBlockKindFfi.FENCED, "kotlin", CODE),
                        ),
                    blankLinesBefore = byteArrayOf(0, 0),
                ),
                MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Text("Review the result before continuing."))),
            ),
    )

/** Feed word positions at the normal Markdown renderer boundary without playing audio. */
private class CodeWord(
    private val token: String,
) : Function2<String, String, TtsLeafHighlight?>,
    TtsActiveLeaves {
    /** The highlighted code line and its ancestors, the only ones that follow the spoken word. */
    override val activeLeafIds =
        CODE_LEAF
            .split('/')
            .runningReduce { path, segment -> "$path/$segment" }
            .toSet()

    /** Locate the word only in the expected rendered code leaf. */
    override fun invoke(
        leafId: String,
        renderedText: String,
    ): TtsLeafHighlight? {
        if (leafId != CODE_LEAF || renderedText != CODE) return null
        val start = renderedText.indexOf(token)
        return TtsLeafHighlight(listOf(renderedText.indices), start until start + token.length)
    }
}

/** Keep the settings page underneath the speech and audit dialogs. */
@Composable
private fun DialogLaunchers(
    inventory: Result<List<AuditLogFileFfi>>?,
    onRetry: () -> Unit,
    onExport: (Set<String>) -> Unit,
    exporting: Boolean,
) {
    var speech by remember { mutableStateOf(false) }
    var audit by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    SettingsScaffold(title = "Settings", onBack = {}) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            WhiteNoiseButton(onClick = { speech = true }) { Text("Choose speed") }
            WhiteNoiseButton(onClick = { audit = true }) { Text("Choose logs") }
        }
    }
    if (speech) RatePicker { speech = false }
    if (audit) {
        AuditLogPickerDialog(
            result = inventory,
            exporting = exporting,
            onDismiss = { audit = false },
            onExport = { selected ->
                onExport(selected)
                scope.launch {
                    delay(SIMULATED_EXPORT_MS)
                    close { audit = false }
                }
            },
            onRetry = onRetry,
        )
    }
}

/** Exercise the custom rate page without changing device speech settings. */
@Composable
private fun RatePicker(onDismiss: () -> Unit) {
    var custom by remember { mutableStateOf(false) }
    val locale = LocalConfiguration.current.locales[0]
    val input = rememberTextFieldState(ttsRateInputValue(CUSTOM_RATE, locale))
    SpeechChoiceDialog(
        title = stringResource(R.string.tts_settings_rate_title),
        choices = speechRateChoices(CUSTOM_RATE, locale, onPick = { onDismiss() }, onCustom = { custom = true }),
        onDismiss = onDismiss,
        editor =
            if (custom) {
                SpeechChoiceEditor(
                    title = stringResource(R.string.tts_rate_custom),
                    onBack = { custom = false },
                    content = {
                        WhiteNoiseTextField(
                            state = input,
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text(stringResource(R.string.tts_settings_rate_title)) },
                            supportingText = { Text(stringResource(R.string.tts_rate_custom_error)) },
                        )
                    },
                    confirm = {
                        TextButton(onClick = { close(onDismiss) }, enabled = acceptsInput) {
                            Text(stringResource(R.string.tts_rate_apply))
                        }
                    },
                )
            } else {
                null
            },
    )
}

private const val CUSTOM_RATE = 1.17f
private const val SIMULATED_EXPORT_MS = 1_500L
