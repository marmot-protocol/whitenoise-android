package dev.ipf.whitenoise.android.ui

import android.app.Application
import android.view.Window
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.chats.rememberChatFolderAvatarSelection
import dev.ipf.whitenoise.android.ui.common.AnimatedAlertDialog
import dev.ipf.whitenoise.android.ui.common.ConfirmDialog
import dev.ipf.whitenoise.android.ui.common.LocalSearchCollapse
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.common.PageEntryFade
import dev.ipf.whitenoise.android.ui.common.SearchCollapse
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseChoicePage
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseModalBottomSheet
import dev.ipf.whitenoise.android.ui.common.WhiteNoisePageChoice
import dev.ipf.whitenoise.android.ui.common.fullScreenRowsVisible
import dev.ipf.whitenoise.android.ui.common.rememberSearchCollapse
import dev.ipf.whitenoise.android.ui.common.rememberSheetTerminalMotion
import dev.ipf.whitenoise.android.ui.common.searchCollapseHost
import dev.ipf.whitenoise.android.ui.common.searchExpandReveal
import dev.ipf.whitenoise.android.ui.conversation.ConversationExitCoordinator
import dev.ipf.whitenoise.android.ui.design.PopupSurfaceMotion
import dev.ipf.whitenoise.android.ui.design.rememberPopupSurfaceMotion
import dev.ipf.whitenoise.android.ui.navigation.ConversationRouteAnimatedContent
import dev.ipf.whitenoise.android.ui.navigation.ConversationRouteMotionHelpers
import dev.ipf.whitenoise.android.ui.navigation.ConversationRouteTransition
import dev.ipf.whitenoise.android.ui.navigation.rememberConversationRouteTransition
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Behavioral and structural invariant gate for click, dialog, sheet, Back, folder-chip, and transition responsiveness
 * (#5692): entering surfaces accept taps immediately while closing/departing slots remain guarded, terminal dialog and
 * sheet actions fire synchronously without double-fire, dialog dim sets once without per-frame IPCs, settled
 * conversation routes incur zero morph overdraw, Back exits immediately when the IME is open, folder selection runs
 * synchronously ahead of async avatar prewarm, and search reveal avoids steady-state Picture double-draws.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ClickAndTransitionResponsivenessCoverageTest {
    @get:Rule
    val rule = createComposeRule()

    private val app: Application
        get() = ApplicationProvider.getApplicationContext()

    /** Entering PopupSurfaceMotion and ConversationRouteAnimatedContent accept taps immediately; closing is inert. */
    @Test
    fun enteringPopupAndConversationRouteAcceptTapsImmediatelyWhileExitStaysGuarded() {
        lateinit var popup: PopupSurfaceMotion
        val route = mutableStateOf<String?>(null)
        val clickedRoutes = mutableListOf<String?>()
        rule.mainClock.autoAdvance = false
        rule.setContent {
            CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                popup = rememberPopupSurfaceMotion(expanded = true, onDismiss = {})
                ConversationRouteAnimatedContent(
                    transition = rememberConversationRouteTransition(route.value, suppressMotion = false),
                    routeForwardDirection = 1,
                    suppressMotion = false,
                    contentKey = { it ?: "list" },
                    activatingBounds = { if (it != null) Rect(180f, 320f, 320f, 380f) else null },
                ) { destination ->
                    Box(
                        Modifier
                            .fillMaxSize()
                            .background(if (destination == null) Color.Red else Color.Blue)
                            .clickable { clickedRoutes += destination },
                    )
                }
            }
        }
        rule.mainClock.advanceTimeByFrame()
        rule.runOnIdle {
            assertTrue("Entering popup must accept input immediately", popup.acceptsInput)
            popup.closeNow {}
            assertFalse("Closing popup must stay guarded against duplicate taps", popup.acceptsInput)
            route.value = "chat-1"
            Snapshot.sendApplyNotifications()
        }
        rule.mainClock.advanceTimeByFrame()
        rule.mainClock.advanceTimeBy(32)
        rule.onRoot().performTouchInput { click(Offset(20f, 20f)) }
        rule.runOnIdle {
            assertEquals("Entering conversation slot must accept taps immediately", listOf("chat-1"), clickedRoutes)
        }
        assertEquals("PageEntryFade must not add an entry delay", 0, PageEntryFade.delay)
    }

    /** Visible [WhiteNoiseChoicePage] rows dispatch during the opening fade while closing exits stay inert. */
    @Test
    fun choicePageDispatchesVisibleRowDuringOpeningFadeAndBlocksDuringExit() {
        var selected = "alpha"
        var dismissals = 0
        rule.mainClock.autoAdvance = false
        rule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                    WhiteNoiseChoicePage(
                        title = "Voice",
                        choices =
                            listOf(
                                WhiteNoisePageChoice(value = "alpha", title = "Alpha"),
                                WhiteNoisePageChoice(value = "beta", title = "Beta"),
                            ),
                        selected = selected,
                        onSelect = { selected = it },
                        onDismiss = { dismissals++ },
                    )
                }
            }
        }
        rule.mainClock.advanceTimeByFrame()
        rule.mainClock.advanceTimeBy(48)
        rule.waitForIdle()
        // Mid-opening fade (48 ms into the 280 ms open): touching a visible choice row must dispatch at once.
        rule.onNodeWithTag("choice_page.row.1").performTouchInput { click() }
        rule.runOnIdle {
            assertEquals("Visible choice row tapped during opening fade must dispatch immediately", "beta", selected)
            assertEquals("Choice page must dismiss immediately after selecting a row", 1, dismissals)
        }
        // Exit guard: once closing recomposes, remaining rows clear semantics and cannot re-select or re-dismiss.
        rule.mainClock.advanceTimeByFrame()
        rule.waitForIdle()
        rule.onNodeWithTag("choice_page.row.0").assertDoesNotExist()
        rule.mainClock.advanceTimeBy(400)
        rule.runOnIdle {
            assertEquals("Exit must not alter the chosen option", "beta", selected)
            assertEquals("Exit must not double-dismiss", 1, dismissals)
        }
    }

    /** Fading full-screen windows take taps once visible; windows growing from a source wait until they settle. */
    @Test
    fun fullScreenRowsTakeTapsOnlyWhereVisible() {
        assertFalse(fullScreenRowsVisible(presence = 0f, fades = true))
        assertTrue(fullScreenRowsVisible(presence = 0.1f, fades = true))
        assertFalse(fullScreenRowsVisible(presence = 0.9f, fades = false))
        assertTrue(fullScreenRowsVisible(presence = 1f, fades = false))
    }

    /** ConfirmDialog and SheetTerminalMotion dispatch user actions immediately on tap and reject duplicate taps. */
    @OptIn(ExperimentalMaterial3Api::class)
    @Test
    fun dialogConfirmAndSheetTerminalDispatchImmediatelyAndPreventDoubleFire() {
        var confirmCalls = 0
        var sheetCalls = 0
        rule.mainClock.autoAdvance = false
        rule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                    ConfirmDialog(
                        title = "Delete",
                        message = "Delete item?",
                        confirmLabel = "Delete",
                        onConfirm = { confirmCalls++ },
                        onDismiss = {},
                    )
                    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
                    val terminal = rememberSheetTerminalMotion(sheetState)
                    WhiteNoiseModalBottomSheet(onDismissRequest = {}, sheetState = sheetState) {
                        TextButton(
                            onClick = {
                                terminal.close { sheetCalls++ }
                                terminal.close { sheetCalls += 10 }
                            },
                        ) { Text("Apply sheet") }
                    }
                }
            }
        }
        rule.mainClock.advanceTimeByFrame()
        rule.onNodeWithTag("confirmation.confirm").performClick()
        rule.onNodeWithText("Apply sheet").performClick()
        rule.runOnIdle {
            assertEquals("ConfirmDialog must dispatch immediately on tap without waiting for exit", 1, confirmCalls)
            assertEquals("SheetTerminalMotion must dispatch immediately on tap and prevent double-fire", 1, sheetCalls)
        }
        rule.mainClock.advanceTimeBy(800)
        rule.runOnIdle {
            assertEquals("ConfirmDialog must not re-fire after exit completes", 1, confirmCalls)
            assertEquals("SheetTerminalMotion must not re-fire after hide completes", 1, sheetCalls)
        }
    }

    /** DialogWindowMotion configures window dim once on attach with zero per-frame relayout IPCs during animation. */
    @Test
    fun dialogWindowMotionSetsDimOnceWithoutPerFrameWindowRelayoutIpcs() {
        var dialogWindow: Window? = null
        var attributeWrites = 0
        rule.mainClock.autoAdvance = false
        rule.setUiOtherContent(darkTheme = true) {
            CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                AnimatedAlertDialog(
                    onDismissRequest = {},
                    confirmButton = {
                        val view = LocalView.current
                        SideEffect {
                            if (dialogWindow == null) {
                                dialogWindow = (view.parent as DialogWindowProvider).window
                            }
                        }
                    },
                    text = { Text("Confirm action") },
                )
            }
        }
        rule.mainClock.advanceTimeByFrame()
        rule.waitForIdle()
        val window = checkNotNull(dialogWindow)
        val initialDim = window.attributes.dimAmount
        var dimChanges = 0
        val originalCallback = window.callback
        window.callback =
            object : Window.Callback by originalCallback {
                /** Counts window attribute writes and dim mutations delivered to the dialog window. */
                override fun onWindowAttributesChanged(attrs: WindowManager.LayoutParams) {
                    attributeWrites++
                    if (attrs.dimAmount != initialDim) dimChanges++
                    originalCallback.onWindowAttributesChanged(attrs)
                }
            }
        repeat(10) { rule.mainClock.advanceTimeByFrame() }
        val midOpenWrites = attributeWrites
        rule.mainClock.advanceTimeBy(400)
        rule.runOnIdle {
            assertTrue("Dialog must retain its settled dim amount", initialDim > 0f)
            assertEquals(
                "Dim amount must remain constant across animation frames",
                initialDim,
                window.attributes.dimAmount,
                0.0001f,
            )
            assertEquals("DialogWindowMotion must emit zero per-frame WindowManager relayouts", 0, midOpenWrites)
            assertEquals("DialogWindowMotion must never mutate dimAmount after attach", 0, dimChanges)
        }
        val dialogSource = appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/common/AnimatedAlertDialog.kt")
        assertFalse(
            "DialogWindowMotion must not collect presence via snapshotFlow",
            "snapshotFlow" in dialogSource.functionBody("DialogWindowMotion"),
        )
    }

    /** Settled conversation routes never activate the container morph, avoiding full-screen overdraw. */
    @Test
    fun settledConversationRouteCanMorphIsFalseAndActiveTransitionCanMorphIsTrue() {
        val source = Rect(200f, 300f, 340f, 360f)
        val host = Rect(0f, 0f, 360f, 780f)
        val settled = fakeRouteTransition(current = "chat-1", target = "chat-1", running = false, visibility = 1f)
        val running = fakeRouteTransition(current = null, target = "chat-1", running = true, visibility = 0.4f)
        assertFalse(
            "Settled open conversation must not run container morph overdraw",
            ConversationRouteMotionHelpers.canMorph(
                settled,
                suppressMotion = false,
                replacingConversation = false,
                source = source,
                // A settled route must not even look: reading it would recompose the pane on every divider move.
                hostBounds = { error("a settled route read its host bounds") },
            ),
        )
        assertTrue(
            "Active conversation transition must keep container morph enabled",
            ConversationRouteMotionHelpers.canMorph(
                running,
                suppressMotion = false,
                replacingConversation = false,
                source = source,
                hostBounds = { host },
            ),
        )
    }

    /** ConversationExitCoordinator exits immediately while requesting IME hide when the keyboard is open. */
    @Test
    fun conversationExitCoordinatorExitsImmediatelyWithOpenImeWhileRequestingHide() {
        val events = mutableListOf<String>()
        val coordinator = ConversationExitCoordinator()
        coordinator.requestExit(
            imeIsOpen = true,
            hideIme = { events += "hide-ime" },
            clearComposerFocus = { events += "clear-focus" },
            navigate = { events += "navigate" },
        )
        assertEquals(listOf("clear-focus", "hide-ime", "navigate"), events)
    }

    /** Folder chip selection invokes select synchronously before any asynchronous avatar prewarm runs. */
    @Test
    fun folderChipSelectionFiresSynchronouslyBeforeAvatarPrewarmRuns() {
        val accountRef = "account-folder-sync"
        val appState =
            WhiteNoiseAppState(
                context = app,
                draftStore = DraftStore.forContext(app),
                accountIdHexResolver = { null },
                accounts = listOf(UiOtherFixtures.account(accountRef, "a".repeat(64))),
                activeAccountRef = accountRef,
            )
        val events = mutableListOf<String>()
        lateinit var onSelectFolder: (String?) -> Unit
        rule.mainClock.autoAdvance = false
        rule.setContent {
            onSelectFolder =
                rememberChatFolderAvatarSelection(
                    appState = appState,
                    accountRef = accountRef,
                    select = { id -> events += "select:$id" },
                    candidates = { id ->
                        events += "candidates:$id"
                        emptyList()
                    },
                )
        }
        rule.runOnIdle {
            onSelectFolder("unread")
            assertEquals(
                "Folder selection must run synchronously on tap without waiting on candidate sorting or avatar reads",
                listOf("select:unread"),
                events,
            )
        }
        rule.mainClock.advanceTimeByFrame()
        rule.runOnIdle {
            assertEquals(listOf("select:unread", "candidates:unread"), events)
        }
    }

    /** Steady-state search redraws skip redundant Picture recordings, and shared UI hot paths stay lightweight. */
    @Test
    fun searchExpandRevealSkipsSteadyStatePictureDoubleDrawsAndSharedHotPathsStayLightweight() {
        val redrawTick = mutableIntStateOf(0)
        lateinit var collapse: SearchCollapse
        rule.setContent {
            WhiteNoiseTheme {
                collapse = rememberSearchCollapse(open = true, animationsEnabled = true)
                Surface(Modifier.fillMaxWidth().searchCollapseHost(collapse)) {
                    CompositionLocalProvider(LocalSearchCollapse provides collapse) {
                        Box(Modifier.padding(16.dp)) {
                            // Force invalidation without changing contentKey or field size.
                            Spacer(Modifier.height(if (redrawTick.intValue >= 0) 0.dp else 1.dp))
                            OutlinedTextField(
                                value = "",
                                onValueChange = {},
                                modifier =
                                    Modifier.fillMaxWidth().searchExpandReveal(
                                        contentKey = "same-query",
                                        animationsEnabled = true,
                                        fixedProgress = 1f,
                                    ),
                            )
                        }
                    }
                }
            }
        }
        rule.waitForIdle()
        rule.onRoot().captureToImage()
        val initialRecords = collapse.recordCount
        assertEquals("Initial draw records once for close animation", 1, initialRecords)
        repeat(4) { step ->
            rule.runOnIdle { redrawTick.intValue = step + 1 }
            rule.onRoot().captureToImage()
        }
        assertEquals(
            "Unchanged search field redraws must not double-draw into a software Picture",
            initialRecords,
            collapse.recordCount,
        )
    }

    /** Shared dialog, theme, selection, menu, and sheet hot paths avoid subcomposition and unsafe dispatch guards. */
    @Test
    fun sharedDialogThemeMenuAndSheetHotPathsStayLightweightAndSafe() {
        val dialogsSource = appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/common/WhiteNoiseDialogs.kt")
        assertFalse(
            "WhiteNoiseDialogs must not use BoxWithConstraints subcomposition",
            "BoxWithConstraints" in dialogsSource,
        )
        val themeSource = appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/theme/Theme.kt")
        assertTrue(
            "Theme.kt must remember colorScheme derivation",
            "remember(baseColorScheme, amoledActive, accentColorArgb)" in themeSource,
        )
        val selectionSource =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/common/WhiteNoiseSelection.kt")
        assertTrue("WhiteNoiseSelectionCheckbox must reuse a remembered Path", "remember { Path() }" in selectionSource)
        val menusSource = appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/common/WhiteNoiseMenus.kt")
        assertTrue(
            "WhiteNoiseMenus must guard rememberMeasuredControlClick",
            "if (item.onOrigin != null)" in menusSource,
        )
        val sheetMotionSource =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/common/SheetTerminalMotion.kt")
        val sheetCloseBody = sheetMotionSource.functionBody("close")
        assertTrue(
            "SheetTerminalMotion.close must require an active hide job rather than !sheet.isVisible before dispatching",
            "if (shouldDispatch && hideJob.isActive)" in sheetCloseBody && "!sheet.isVisible" !in sheetCloseBody,
        )
    }

    /** Creates a deterministic [ConversationRouteTransition] fixture for unit assertions. */
    private fun fakeRouteTransition(
        current: String?,
        target: String?,
        running: Boolean,
        visibility: Float,
    ): ConversationRouteTransition<String?> =
        object : ConversationRouteTransition<String?> {
            override val currentState: String? = current
            override val targetState: String? = target
            override val isRunning: Boolean = running
            override val visibility: State<Float> = mutableFloatStateOf(visibility)
            override val retainedStates: List<String?> = listOf(current, target).distinct()
        }
}
