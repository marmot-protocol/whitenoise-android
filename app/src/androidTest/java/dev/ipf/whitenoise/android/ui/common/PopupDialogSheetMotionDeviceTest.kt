@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.common

import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import dev.ipf.whitenoise.android.BackOptInFixtureActivity
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.core.agent.AgentSessionSetting
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentSelectorEntry
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentSelectorPopup
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentSelectorSetting
import dev.ipf.whitenoise.android.ui.group.DisappearingMessagesPickerSheet
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.roundToInt

/**
 * Clockless real-device verification of Wave 2 popup, dialog, and sheet transitions on AMOLED:
 * Disappearing Messages sheet (Presets -> Custom -> Set close), Agent Selector popup (Agents ->
 * Options swap & retained exit), and AnimatedAlertDialog reveal/exit.
 */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class PopupDialogSheetMotionDeviceTest {
    @get:Rule
    val scenario = ActivityScenarioRule(BackOptInFixtureActivity::class.java)

    /** Exercises sheet, popup, and alert dialog animations sequentially at real device speed. */
    @Test
    fun popupsDialogsAndSheetsAnimateContinuouslyOnDevice() {
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        mountShowcase()
        val sheetTrigger = checkNotNull(device.wait(Until.findObject(By.text("Disappearing timer")), TIMEOUT_MS))
        SystemClock.sleep(HOLD_MS)

        sheetTrigger.click()
        val customBtn = checkNotNull(device.wait(Until.findObject(By.text("Custom time")), TIMEOUT_MS))
        SystemClock.sleep(HOLD_MS)
        customBtn.click()
        val setBtn = checkNotNull(device.wait(Until.findObject(By.text("Set")), TIMEOUT_MS))
        SystemClock.sleep(HOLD_MS)
        setBtn.click()
        assertTrue(device.wait(Until.gone(By.text("Set")), TIMEOUT_MS))
        SystemClock.sleep(HOLD_MS)

        val agentTrigger = checkNotNull(device.wait(Until.findObject(By.text("Agent selector")), TIMEOUT_MS))
        agentTrigger.click()
        val modelRow = checkNotNull(device.wait(Until.findObject(By.text("Model")), TIMEOUT_MS))
        SystemClock.sleep(HOLD_MS)
        modelRow.click()
        val deepOption = checkNotNull(device.wait(Until.findObject(By.text("deep")), TIMEOUT_MS))
        SystemClock.sleep(HOLD_MS)
        deepOption.click()
        assertTrue(device.wait(Until.gone(By.text("deep")), TIMEOUT_MS))
        SystemClock.sleep(HOLD_MS)

        val dialogTrigger = checkNotNull(device.wait(Until.findObject(By.text("Animated dialog")), TIMEOUT_MS))
        dialogTrigger.click()
        val confirmBtn = checkNotNull(device.wait(Until.findObject(By.text("Confirm")), TIMEOUT_MS))
        SystemClock.sleep(HOLD_MS)
        confirmBtn.click()
        assertTrue(device.wait(Until.gone(By.text("Confirm")), TIMEOUT_MS))
        SystemClock.sleep(HOLD_MS)
    }

    @OptIn(ExperimentalComposeUiApi::class)
    private fun mountShowcase() {
        scenario.scenario.onActivity { activity ->
            activity.enableEdgeToEdge()
            activity.setContent {
                WhiteNoiseTheme(darkTheme = true, amoled = true) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.background)
                            .semantics { testTagsAsResourceId = true },
                    ) {
                        PopupDialogSheetShowcaseContent()
                    }
                }
            }
        }
    }

    private companion object {
        const val TIMEOUT_MS = 5_000L
        const val HOLD_MS = 650L
    }
}

@Composable
private fun PopupDialogSheetShowcaseContent() {
    var sheetOpen by remember { mutableStateOf(false) }
    var timerSecs by remember { mutableLongStateOf(0L) }
    var agentOpen by remember { mutableStateOf(false) }
    var settingEnabled by remember { mutableStateOf(true) }
    var selectedModel by remember { mutableStateOf("fast") }
    var anchorBounds by remember { mutableStateOf(IntRect(60, 1400, 420, 1520)) }
    var dialogOpen by remember { mutableStateOf(false) }

    PopupDialogSheetButtons(
        onOpenSheet = { sheetOpen = true },
        onOpenAgent = {
            settingEnabled = true
            agentOpen = true
        },
        onAnchorBounds = { anchorBounds = it },
        onOpenDialog = { dialogOpen = true },
    )
    if (sheetOpen) {
        DisappearingMessagesPickerSheet(
            currentSecs = timerSecs,
            onDismiss = { sheetOpen = false },
            onPick = {
                timerSecs = it
                sheetOpen = false
            },
        )
    }
    AgentSelectorPopup(
        entries = listOf(demoAgentEntry(selectedModel, settingEnabled)),
        expanded = agentOpen,
        anchor = { anchorBounds },
        onDismiss = { agentOpen = false },
        onSet = { _, _, value ->
            selectedModel = value
            settingEnabled = false
        },
        onDetails = {},
    )
    if (dialogOpen) {
        AnimatedAlertDialog(
            onDismissRequest = { dialogOpen = false },
            title = { Text("Confirm action") },
            text = { Text("Popup reveal and animated exit stay smooth on AMOLED.") },
            confirmButton = { TextButton(onClick = { close { dialogOpen = false } }) { Text("Confirm") } },
            dismissButton = { TextButton(onClick = { close { dialogOpen = false } }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun PopupDialogSheetButtons(
    onOpenSheet: () -> Unit,
    onOpenAgent: () -> Unit,
    onAnchorBounds: (IntRect) -> Unit,
    onOpenDialog: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxSize().statusBarsPadding().padding(horizontal = 24.dp, vertical = 48.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("Popups, Dialogs & Sheets", style = MaterialTheme.typography.headlineSmall)
        Button(onClick = onOpenSheet, modifier = Modifier.fillMaxWidth()) { Text("Disappearing timer") }
        OutlinedButton(
            onClick = onOpenAgent,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .onGloballyPositioned { coords ->
                        val r = coords.boundsInWindow()
                        onAnchorBounds(
                            IntRect(
                                r.left.roundToInt(),
                                r.top.roundToInt(),
                                r.right.roundToInt(),
                                r.bottom.roundToInt(),
                            ),
                        )
                    },
        ) { Text("Agent selector") }
        Button(onClick = onOpenDialog, modifier = Modifier.fillMaxWidth()) { Text("Animated dialog") }
    }
}

private fun demoAgentEntry(
    selectedModel: String,
    settingEnabled: Boolean,
): AgentSelectorEntry =
    AgentSelectorEntry(
        pubkeyHex = "a".repeat(64),
        name = "Atlas",
        pictureUrl = null,
        status = null,
        lab = null,
        settings =
            listOf(
                AgentSelectorSetting(
                    setting = AgentSessionSetting("model", "Model", selectedModel, listOf("fast", "deep")),
                    enabled = settingEnabled,
                ),
            ),
        session = "sess-1",
    )
