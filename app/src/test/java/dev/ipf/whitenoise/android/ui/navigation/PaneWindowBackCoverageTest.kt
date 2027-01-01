package dev.ipf.whitenoise.android.ui.navigation

import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.BackHandler
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.ipf.whitenoise.android.appMainKotlinFiles
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseModalBottomSheet
import dev.ipf.whitenoise.android.ui.conversation.ConversationSettingsLayer
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentActivitySheet
import dev.ipf.whitenoise.android.ui.group.DisappearingMessagesPickerSheet
import dev.ipf.whitenoise.android.ui.settings.SettingsRouteMotion
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/**
 * Back for the sheets and dialogs a chat pane opens, and for the pane's own screens, through the production frame.
 * The system sends Back to the window on top, so a sheet has to answer it in its own window, not in the activity's.
 */
@OptIn(ExperimentalMaterial3Api::class)
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w1280dp-h800dp-mdpi")
class PaneWindowBackCoverageTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val stops = ChatPaneStops()
    private val inList = mutableStateOf<(@Composable () -> Unit)?>(null)
    private val inConversation = mutableStateOf<(@Composable () -> Unit)?>(null)
    private val backs = mutableListOf<String>()

    /** A sheet with no Back handling of its own, opened in either pane, closes on Back. */
    @Test fun aSheetInAPaneClosesOnBack() =
        inEachPane(
            Surface("closed") { WhiteNoiseModalBottomSheet({ backs += "closed" }) { Text("Sheet") } },
            Surface("closed") { DisappearingMessagesPickerSheet(0L, { backs += "closed" }, {}) },
            Surface("closed") { AgentActivitySheet("Details", { backs += "closed" }) { Text("Details") } },
        )

    /** A sheet showing a second step goes back to its first step instead of closing or ignoring Back. */
    @Test fun aSheetsOwnHandlerRunsBeforeTheSheetCloses() =
        inEachPane(
            Surface("inner") { AgentActivitySheet("Log", { backs += "closed" }, { backs += "inner" }) { Text("Log") } },
        )

    /** A step inside an edge-to-edge dialog, as New group opens, goes back before the dialog closes. */
    @Test fun aHandlerInAFullScreenDialogRunsBeforeTheDialogCloses() =
        inEachPane(
            Surface("inner") {
                Dialog({ backs += "closed" }, FULL_SCREEN) {
                    BackHandler { backs += "inner" }
                    Box(Modifier.fillMaxSize()) { Text("Dialog") }
                }
            },
        )

    /** Sheets opened from a conversation behind its settings motion, and from a Settings page, close on Back. */
    @Test fun aSheetInsideASettingsLayerClosesOnBack() =
        inEachPane(
            Surface("closed") {
                ConversationSettingsLayer(Modifier, active = true) {
                    WhiteNoiseModalBottomSheet({ backs += "closed" }) { Text("Sheet") }
                }
            },
            Surface("inner") {
                SettingsRouteMotion(target = 1, depth = 1, ownerKey = "account", topLevelBubble = true) {
                    AgentActivitySheet("Log", { backs += "closed" }, { backs += "inner" }) { Text("Log") }
                }
            },
        )

    /** A sheet that is still open over a pane that has just been hidden closes on Back. */
    @Test fun aSheetLeftOpenOverAHiddenPaneClosesOnBack() {
        mount()
        val sheet = open(inConversation) { WhiteNoiseModalBottomSheet({ backs += "closed" }) { Text("Sheet") } }
        showOnly(ChatPaneStop.ListOnly)
        pressBack(sheet)
        assertEquals(listOf("closed"), backs)
    }

    /** Predictive Back in a sheet moves the sheet's own handler, and lands there when the finger lets go. */
    @Test fun predictiveBackReachesAHandlerInAPanesSheet() {
        mount()
        val sheet =
            open(inConversation) {
                WhiteNoiseModalBottomSheet({ backs += "closed" }) {
                    RecordingPredictiveBack("sheet")
                }
            }
        swipeBack(sheet.onBackPressedDispatcher)
        assertEquals(listOf("sheet 0.25", "sheet 0.5", "sheet done"), backs)
    }

    /** Predictive Back in the activity's window still moves the shown pane's handler, and only that one. */
    @Test fun predictiveBackReachesTheShownPane() {
        mount()
        composeRule.runOnIdle {
            inList.value = { RecordingPredictiveBack("list") }
            inConversation.value = { RecordingPredictiveBack("conversation") }
        }
        showOnly(ChatPaneStop.ListOnly)
        swipeBack(composeRule.activity.onBackPressedDispatcher)
        assertEquals(listOf("list 0.25", "list 0.5", "list done"), backs)
    }

    /** A hidden pane leaves Back to the shell, and handles it again once it is shown. */
    @Test fun aHiddenPaneGetsNoBackUntilItIsShownAgain() {
        mount()
        composeRule.runOnIdle { inConversation.value = { BackHandler { backs += "conversation" } } }
        showOnly(ChatPaneStop.ListOnly)
        pressBack()
        showOnly(ChatPaneStop.ConversationOnly)
        pressBack()
        showOnly(ChatPaneStop.ListOnly)
        pressBack()
        assertEquals(listOf("shell", "conversation", "shell"), backs)
    }

    /** Back goes to the innermost enabled handler of a pane, then outwards, and to the shell's handler last. */
    @Test fun nestedHandlersInAPaneRunBeforeTheShells() {
        mount()
        val inner = mutableStateOf(true)
        val outer = mutableStateOf(true)
        composeRule.runOnIdle {
            inConversation.value = {
                BackHandler(outer.value) {
                    backs += "outer"
                    outer.value = false
                }
                BackHandler(inner.value) {
                    backs += "inner"
                    inner.value = false
                }
            }
        }
        repeat(3) { pressBack() }
        assertEquals(listOf("inner", "outer", "shell"), backs)
    }

    /**
     * No screen provides a Back owner outright, because every sheet and dialog opened inside would inherit it and
     * stop answering Back. Replacing the window's default, as the panes do, keeps it to one window.
     */
    @Test fun noScreenProvidesABackOwnerToOtherWindows() {
        val sources = appMainKotlinFiles()
        assertTrue("no production source was read", sources.any { it.name == "TwoPaneChatLayout.kt" })
        val providers = sources.filter { PROVIDED_OWNER.containsMatchIn(it.readText()) }
        assertEquals(emptyList<String>(), providers.map { it.name })
    }

    /** A sheet or dialog as a pane opens it, and what one Back in its window is [expected] to do. */
    private class Surface(
        val expected: String,
        val content: @Composable () -> Unit,
    )

    /** Opens each surface in the list pane, then in the conversation pane, and compares what one Back does there. */
    private fun inEachPane(vararg surfaces: Surface) {
        mount()
        listOf("list" to inList, "conversation" to inConversation).forEach { (name, pane) ->
            val seen =
                surfaces.map { surface ->
                    val window = open(pane, surface.content)
                    backs.clear()
                    pressBack(window)
                    composeRule.runOnIdle { pane.value = null }
                    backs.joinToString().ifEmpty { "ignored" }
                }
            assertEquals("Back in the $name pane", surfaces.map { it.expected }, seen)
        }
    }

    /** Shows [surface] in [pane] and returns the window it opened. */
    private fun open(
        pane: MutableState<(@Composable () -> Unit)?>,
        surface: @Composable () -> Unit,
    ): ComponentDialog {
        composeRule.runOnIdle { pane.value = surface }
        composeRule.waitForIdle()
        val window = ShadowDialog.getLatestDialog() as ComponentDialog
        assertTrue("no window opened", window.isShowing)
        return window
    }

    /** Mounts both panes over a shell that has its own Back handler. */
    private fun mount() {
        composeRule.setContent {
            WhiteNoiseTheme {
                BackHandler { backs += "shell" }
                TwoPaneChatFrame(
                    twoPane = true,
                    listPane = { inList.value?.invoke() },
                    panes = ChatPanes(room = true, visible = stops.chosen),
                    stops = stops,
                ) { inConversation.value?.invoke() }
            }
        }
        composeRule.waitForIdle()
    }

    /** Takes Back like a swipe would, recording each progress value it is given. */
    @Composable
    @Suppress("FunctionNaming")
    private fun RecordingPredictiveBack(name: String) {
        PredictiveBackHandler { progress ->
            progress.collect { backs += "$name ${it.progress}" }
            backs += "$name done"
        }
    }

    /** Moves the divider to [stop]. */
    private fun showOnly(stop: ChatPaneStop) {
        composeRule.runOnIdle { stops.chosen = stop }
        composeRule.waitForIdle()
    }

    /** Presses Back in the activity's window. */
    private fun pressBack() {
        composeRule.waitForIdle()
        composeRule.runOnIdle { composeRule.activity.onBackPressedDispatcher.onBackPressed() }
        composeRule.waitForIdle()
    }

    /** Presses Back in the window of [dialog], where the system sends it while that window is on top. */
    @Suppress("DEPRECATION")
    private fun pressBack(dialog: ComponentDialog) {
        composeRule.runOnIdle { dialog.onBackPressed() }
        composeRule.waitForIdle()
    }

    /** Drags a Back swipe a quarter, then half of the way on [dispatcher], and lets go. */
    private fun swipeBack(dispatcher: OnBackPressedDispatcher) {
        composeRule.runOnIdle { dispatcher.dispatchOnBackStarted(backEvent(0f)) }
        listOf(0.25f, 0.5f).forEach { step ->
            composeRule.waitForIdle()
            composeRule.runOnIdle { dispatcher.dispatchOnBackProgressed(backEvent(step)) }
        }
        composeRule.waitForIdle()
        composeRule.runOnIdle { dispatcher.onBackPressed() }
        composeRule.waitForIdle()
    }

    /** One moment of a Back swipe from the left edge. */
    private fun backEvent(progress: Float) = BackEventCompat(0f, 0f, progress, BackEventCompat.EDGE_LEFT)

    private companion object {
        /** The window settings New message and New group open with. */
        val FULL_SCREEN = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)

        /** An owner given to everything below it, however the call is spaced or wrapped. */
        val PROVIDED_OWNER = Regex("""LocalNavigationEventDispatcherOwner\s*\.?\s*provides""")
    }
}
