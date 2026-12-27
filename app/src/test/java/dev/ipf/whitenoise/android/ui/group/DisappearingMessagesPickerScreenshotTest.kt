package dev.ipf.whitenoise.android.ui.group

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso
import com.github.takahirom.roborazzi.captureScreenRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.screenshot.ShotsRobolectricTest
import dev.ipf.whitenoise.android.ui.setFeatureShotContent
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.robolectric.annotation.Config

private const val GREEN_ACCENT_ARGB = 0xFF15803DL

@Config(qualifiers = "en-w360dp-h780dp-xhdpi")
class DisappearingMessagesPickerScreenshotTest : ShotsRobolectricTest() {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** Every preset, Off and Custom fit on one screen; a short timer shows the notice it most needs. */
    @Test fun everyDurationIsVisibleAtOnce() {
        render(currentSecs = 300L)
        (disappearingGridSecs + 0L).forEach { secs ->
            composeRule.onNodeWithTag(disappearingPresetTag(secs)).assertIsDisplayed()
        }
        composeRule.onNodeWithTag(DISAPPEARING_CUSTOM_ACTION_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(disappearingPresetTag(300L)).assertIsSelected()
        composeRule.onNodeWithText(context.getString(R.string.disappearing_offline_notice)).assertIsDisplayed()
        captureScreenRoboImage("src/test/snapshots/disappearing_messages_picker.png")
    }

    @Test fun darkGreenSheetBaseline() {
        render(currentSecs = 604_800L, dark = true)
        captureScreenRoboImage("src/test/snapshots/disappearing_messages_sheet_dark_green.png")
    }

    @Test fun amoledSheetBaseline() {
        render(currentSecs = 0L, dark = true, amoled = true)
        captureScreenRoboImage("src/test/snapshots/disappearing_messages_sheet_amoled.png")
    }

    /** A pick that keeps history applies on the tap itself: no Save, no second dialog. */
    @Test fun safePickAppliesOnTap() {
        val events = mutableListOf<String>()
        render(currentSecs = 3_600L, onPick = { events += "pick:$it" }, onDismiss = { events += "dismiss" })
        tapPreset(604_800L)
        composeRule.waitForIdle()
        composeRule.runOnIdle { assertEquals(listOf("pick:604800", "dismiss"), events) }
    }

    /** Tapping the current value just closes the sheet without a mutation. */
    @Test fun unchangedPickOnlyCloses() {
        val events = mutableListOf<String>()
        render(currentSecs = 3_600L, onPick = { events += "pick:$it" }, onDismiss = { events += "dismiss" })
        tapPreset(3_600L)
        composeRule.waitForIdle()
        composeRule.runOnIdle { assertEquals(listOf("dismiss"), events) }
    }

    /** A pick that removes history expands an inline warning; nothing applies until it is confirmed. */
    @Test fun pruningPickConfirmsInline() {
        var picked: Long? = null
        render(currentSecs = 0L, dark = true, onPick = { picked = it }, requiresConfirmation = { it > 0L })
        tapPreset(300L)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(DISAPPEARING_CONFIRM_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(disappearingPresetTag(0L)).assertIsSelected()
        assertNull(picked)
        captureScreenRoboImage("src/test/snapshots/disappearing_messages_sheet_confirm_dark_green.png")
        composeRule.onNodeWithTag(DISAPPEARING_CONFIRM_ACTION_TAG).performSemanticsAction(SemanticsActions.OnClick)
        composeRule.mainClock.advanceTimeUntil(timeoutMillis = 5_000L) { picked != null }
        composeRule.runOnIdle { assertEquals(300L, picked) }
    }

    /** On AMOLED, the inline pruning confirmation uses black fill with an error outline and confirms normally. */
    @Test fun pruningPickConfirmsInlineOnAmoled() {
        var picked: Long? = null
        render(
            currentSecs = 0L,
            dark = true,
            amoled = true,
            onPick = { picked = it },
            requiresConfirmation = { it > 0L },
        )
        tapPreset(300L)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(DISAPPEARING_CONFIRM_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(DISAPPEARING_CONFIRM_ACTION_TAG).assertIsDisplayed()
        captureScreenRoboImage("src/test/snapshots/disappearing_messages_sheet_confirm_amoled.png")
        composeRule.onNodeWithTag(DISAPPEARING_CONFIRM_ACTION_TAG).performSemanticsAction(SemanticsActions.OnClick)
        composeRule.mainClock.advanceTimeUntil(timeoutMillis = 5_000L) { picked != null }
        composeRule.runOnIdle { assertEquals(300L, picked) }
    }

    /** Cancelling the warning restores the current selection and keeps the sheet open. */
    @Test fun cancellingInlineConfirmKeepsCurrentTimer() {
        var picked: Long? = null
        var dismissed = false
        render(
            currentSecs = 86_400L,
            onPick = { picked = it },
            onDismiss = { dismissed = true },
            requiresConfirmation = { it in 1L until 86_400L },
        )
        tapPreset(30L)
        composeRule.onNodeWithText(context.getString(R.string.cancel)).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(disappearingPresetTag(86_400L)).assertIsSelected()
        composeRule.onNodeWithTag(DISAPPEARING_CONFIRM_TAG).assertDoesNotExist()
        assertNull(picked)
        assertTrue(!dismissed)
    }

    /** Departing timer pages clear semantics and ignore touches at once while the entering page becomes usable. */
    @Test fun customAndPresetActionsStayHiddenUntilTheirPageAppears() {
        var picked: Long? = null
        composeRule.setContent {
            Themed(dark = true, amoled = false) {
                CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                    DisappearingMessagesPickerSheet(currentSecs = 0L, onDismiss = {}, onPick = { picked = it })
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.mainClock.autoAdvance = false
        try {
            // Start the Presets -> Custom transition: departing presets become inert while Custom becomes usable.
            composeRule
                .onNodeWithTag(DISAPPEARING_CUSTOM_ACTION_TAG)
                .performSemanticsAction(SemanticsActions.OnClick)
            advanceTransitionFrames()
            composeRule.onNodeWithTag(DISAPPEARING_CUSTOM_ACTION_TAG, useUnmergedTree = true).assertExists()
            composeRule.onNodeWithTag(DISAPPEARING_CUSTOM_SET_TAG, useUnmergedTree = true).assertExists()
            composeRule.onNodeWithTag(DISAPPEARING_CUSTOM_ACTION_TAG).assertDoesNotExist()
            composeRule.onNodeWithTag(disappearingPresetTag(300L)).assertDoesNotExist()
            composeRule.onNodeWithTag(disappearingPresetTag(300L), useUnmergedTree = true).performTouchInput { click() }
            composeRule.onNodeWithTag(DISAPPEARING_CUSTOM_SET_TAG).assertExists()
            composeRule.onNodeWithTag(DISAPPEARING_CUSTOM_SLIDER_TAG).assertExists()
            val days = disappearingUnitTag(unitIndex(DAY_SECONDS))
            composeRule.onNodeWithTag(days).performTouchInput {
                down(center)
                up()
            }
            composeRule.mainClock.advanceTimeBy(320)
            composeRule.onNodeWithTag(DISAPPEARING_CUSTOM_SET_TAG).assertIsDisplayed()
            composeRule.onNodeWithTag(days).assertIsSelected()
            assertNull(picked)

            // Keep the original hit path across Back. Releasing Set must not commit a stale duration.
            val heldSet = composeRule.onNodeWithTag(DISAPPEARING_CUSTOM_SET_TAG, useUnmergedTree = true)
            heldSet.performTouchInput { down(center) }
            composeRule
                .onNodeWithContentDescription(context.getString(R.string.back))
                .performSemanticsAction(SemanticsActions.OnClick)
            advanceTransitionFrames()
            composeRule.onNodeWithTag(DISAPPEARING_CUSTOM_ACTION_TAG, useUnmergedTree = true).assertExists()
            composeRule.onNodeWithTag(DISAPPEARING_CUSTOM_SET_TAG, useUnmergedTree = true).assertExists()
            composeRule.onNodeWithTag(DISAPPEARING_CUSTOM_SET_TAG).assertDoesNotExist()
            composeRule.onNodeWithTag(DISAPPEARING_CUSTOM_SLIDER_TAG).assertDoesNotExist()
            heldSet.performTouchInput { up() }
            composeRule.onNodeWithTag(DISAPPEARING_CUSTOM_ACTION_TAG).assertExists()
            composeRule.onNodeWithTag(disappearingPresetTag(300L)).assertExists()
            composeRule.mainClock.advanceTimeBy(320)
            composeRule.onNodeWithTag(disappearingPresetTag(300L)).assertIsDisplayed()
            composeRule.onNodeWithTag(disappearingPresetTag(0L)).assertIsSelected()
            assertNull(picked)
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
    }

    /** Publishes the page change and advances three frames into the active cross-fade. */
    private fun advanceTransitionFrames() {
        // Publish the page change before advancing the paused clock. The sheet has its own window.
        composeRule.runOnIdle { Snapshot.sendApplyNotifications() }
        repeat(3) {
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
        }
    }

    /** Custom opens a second page in the same sheet; unit, stepper and Set produce the exact duration. */
    @Test fun customPageComposesUnitAndValue() {
        var picked: Long? = null
        render(currentSecs = 0L, dark = true, onPick = { picked = it })
        composeRule.onNodeWithTag(DISAPPEARING_CUSTOM_ACTION_TAG).performClick()
        composeRule.onNodeWithTag(DISAPPEARING_CUSTOM_PAGE_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(disappearingUnitTag(unitIndex(DAY_SECONDS))).performClick()
        repeat(2) { composeRule.onNodeWithTag(DISAPPEARING_CUSTOM_INCREASE_TAG).performClick() }
        composeRule.onNodeWithText("3 days").assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.disappearing_offline_notice)).assertIsDisplayed()
        captureScreenRoboImage("src/test/snapshots/disappearing_messages_sheet_custom_dark_green.png")
        composeRule.onNodeWithTag(DISAPPEARING_CUSTOM_SET_TAG).performClick()
        composeRule.waitForIdle()
        composeRule.runOnIdle { assertEquals(3L * DAY_SECONDS, picked) }
    }

    /** Switching to a smaller unit clamps the value into that unit's range. */
    @Test fun customUnitSwitchClampsValue() {
        var picked: Long? = null
        render(currentSecs = 31_104_000L, onPick = { picked = it })
        composeRule.onNodeWithText("12 months").assertIsDisplayed()
        composeRule.onNodeWithTag(DISAPPEARING_CUSTOM_ACTION_TAG).performClick()
        composeRule.onNodeWithTag(disappearingUnitTag(unitIndex(WEEK_SECONDS))).performClick()
        composeRule.onNodeWithTag(DISAPPEARING_CUSTOM_SET_TAG).performClick()
        composeRule.waitForIdle()
        composeRule.runOnIdle { assertEquals(4L * WEEK_SECONDS, picked) }
    }

    @Test fun customKeepsAnOutOfRangeValueWithoutExpandingTheSlider() {
        val maxSeconds = disappearingCustomUnits.first().max
        render(currentSecs = 31_535_999L)
        composeRule.onNodeWithTag(DISAPPEARING_CUSTOM_ACTION_TAG).performClick()
        composeRule.onNodeWithTag(DISAPPEARING_CUSTOM_SLIDER_TAG).assert(
            SemanticsMatcher.expectValue(
                SemanticsProperties.ProgressBarRangeInfo,
                ProgressBarRangeInfo(maxSeconds.toFloat(), 1f..maxSeconds.toFloat(), maxSeconds - 2),
            ),
        )
    }

    /** Back from Custom returns to the presets without picking anything. */
    @Test fun customBackReturnsToPresets() {
        var picked: Long? = null
        render(currentSecs = 3_600L, onPick = { picked = it })
        composeRule.onNodeWithTag(DISAPPEARING_CUSTOM_ACTION_TAG).performClick()
        composeRule.onNodeWithTag(DISAPPEARING_CUSTOM_PAGE_TAG).assertIsDisplayed()
        composeRule.onNodeWithText("1 hour").assertIsDisplayed()
        composeRule.onNodeWithContentDescription(context.getString(R.string.back)).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(disappearingPresetTag(3_600L)).assertIsSelected()
        composeRule.onNodeWithTag(DISAPPEARING_CUSTOM_ACTION_TAG).performClick()
        composeRule.waitForIdle()
        Espresso.pressBack()
        composeRule.onNodeWithTag(disappearingPresetTag(3_600L)).assertIsSelected()
        assertNull(picked)
    }

    @Test
    @Config(sdk = [36], qualifiers = "en-w320dp-h780dp-xhdpi")
    fun compactLargeFontRtlKeepsEveryChoiceReachable() {
        composeRule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                WhiteNoiseTheme(darkTheme = true, accentColorArgb = GREEN_ACCENT_ARGB, fontScale = 1.6f) {
                    DisappearingMessagesPickerSheet(currentSecs = 172_800L, onDismiss = {}, onPick = {})
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(disappearingPresetTag(0L)).assertIsDisplayed()
        composeRule.onNodeWithTag(DISAPPEARING_CUSTOM_ACTION_TAG).assertIsDisplayed()
        composeRule.onNodeWithText("2 days").assertIsDisplayed()
        captureScreenRoboImage("src/test/snapshots/disappearing_messages_sheet_dark_large_rtl.png")
    }

    /** The Settings default is a radio dialog (#4094): every preset is a radio row and the current one is selected. */
    @Test fun defaultDialogListsRadioPresets() {
        renderDefault(currentSecs = 604_800L)
        (disappearingGridSecs + 0L).forEach { secs ->
            composeRule.onNodeWithTag(disappearingPresetTag(secs)).assertExists()
        }
        composeRule.onNodeWithTag(disappearingPresetTag(604_800L)).assertIsSelected()
        // The notice follows the rows, so Custom stays on screen and the notice is a scroll away.
        composeRule.onNodeWithTag(DISAPPEARING_CUSTOM_ACTION_TAG).assertIsDisplayed()
        captureScreenRoboImage("src/test/snapshots/default_disappearing_dialog_light.png")
        val notice = context.getString(R.string.disappearing_offline_notice)
        composeRule.onNodeWithText(notice).performScrollTo().assertIsDisplayed()
    }

    /** A tap on another preset applies it and closes the dialog, with no Save step. */
    @Test fun defaultDialogAppliesOnTap() {
        val events = mutableListOf<String>()
        renderDefault(currentSecs = 0L, onPick = { events += "pick:$it" }, onDismiss = { events += "dismiss" })
        tapPreset(604_800L)
        composeRule.mainClock.advanceTimeBy(DIALOG_EXIT_MS)
        composeRule.runOnIdle { assertEquals(listOf("pick:604800", "dismiss"), events) }
    }

    /** Tapping the current value only closes, and still releases the owner so the dialog can open again. */
    @Test fun defaultDialogUnchangedPickOnlyCloses() {
        val events = mutableListOf<String>()
        renderDefault(currentSecs = 0L, onPick = { events += "pick:$it" }, onDismiss = { events += "dismiss" })
        tapPreset(0L)
        composeRule.mainClock.advanceTimeBy(DIALOG_EXIT_MS)
        composeRule.runOnIdle { assertEquals(listOf("dismiss"), events) }
    }

    /** System Back on the Custom editor returns to the rows and keeps the dialog open. */
    @Test fun defaultDialogSystemBackLeavesCustomForTheRows() {
        var dismissed = false
        renderDefault(currentSecs = 0L, onDismiss = { dismissed = true })
        composeRule.onNodeWithTag(DISAPPEARING_CUSTOM_ACTION_TAG).performClick()
        composeRule.onNodeWithText(context.getString(R.string.back)).performClick()
        composeRule.onNodeWithTag(DISAPPEARING_CUSTOM_ACTION_TAG).performClick()
        composeRule.onNodeWithTag(DISAPPEARING_CUSTOM_PAGE_TAG).assertIsDisplayed()
        Espresso.pressBack()
        composeRule.onNodeWithTag(DISAPPEARING_CUSTOM_ACTION_TAG).assertIsDisplayed()
        composeRule.runOnIdle { assertTrue(!dismissed) }
    }

    /** Custom swaps the rows for the shared controls in the same dialog, Back returns, and Set applies the value. */
    @Test fun defaultDialogCustomEditsInPlace() {
        var picked: Long? = null
        renderDefault(currentSecs = 0L, dark = true, onPick = { picked = it })
        composeRule.onNodeWithTag(DISAPPEARING_CUSTOM_ACTION_TAG).performClick()
        composeRule.onNodeWithTag(DISAPPEARING_CUSTOM_PAGE_TAG).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.back)).performClick()
        composeRule.onNodeWithTag(DISAPPEARING_CUSTOM_ACTION_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(DISAPPEARING_CUSTOM_ACTION_TAG).performClick()
        composeRule.onNodeWithTag(disappearingUnitTag(unitIndex(DAY_SECONDS))).performClick()
        repeat(2) { composeRule.onNodeWithTag(DISAPPEARING_CUSTOM_INCREASE_TAG).performClick() }
        composeRule.onNodeWithText("3 days").assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.disappearing_offline_notice)).assertIsDisplayed()
        captureScreenRoboImage("src/test/snapshots/default_disappearing_dialog_custom_dark_green.png")
        composeRule.onNodeWithTag(DISAPPEARING_CUSTOM_SET_TAG).performClick()
        composeRule.mainClock.advanceTimeBy(DIALOG_EXIT_MS)
        composeRule.runOnIdle { assertEquals(3L * DAY_SECONDS, picked) }
    }

    /** The default dialog mirrored at a large font keeps every preset reachable by scrolling. */
    @Test
    @Config(sdk = [36], qualifiers = "en-w320dp-h780dp-xhdpi")
    fun defaultDialogLargeFontRtl() {
        renderDefault(currentSecs = 3_600L, largeRtl = true)
        captureScreenRoboImage("src/test/snapshots/default_disappearing_dialog_large_rtl.png")
    }

    @Test fun twelveMonthLabelUsesPluralMonths() = assertLabel(31_104_000L, "12 months")

    @Test fun oneMonthLabelUsesSingularMonth() = assertLabel(2_592_000L, "1 month")

    @Test fun oneYearLabelUsesSingularYear() = assertLabel(31_536_000L, "1 year")

    @Test fun tenYearLabelUsesPluralYears() = assertLabel(315_360_000L, "10 years")

    private fun tapPreset(secs: Long) = composeRule.onNodeWithTag(disappearingPresetTag(secs)).performClick()

    private fun assertLabel(
        secs: Long,
        expected: String,
    ) {
        composeRule.setFeatureShotContent { Text(disappearingMessagesLabel(secs)) }
        composeRule.onNodeWithText(expected).assertIsDisplayed()
    }

    private fun renderDefault(
        currentSecs: Long,
        dark: Boolean = false,
        largeRtl: Boolean = false,
        onPick: (Long) -> Unit = {},
        onDismiss: () -> Unit = {},
    ) {
        composeRule.setContent {
            CompositionLocalProvider(
                LocalLayoutDirection provides if (largeRtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                LocalDensity provides Density(LocalDensity.current.density, if (largeRtl) 1.5f else 1f),
            ) {
                Themed(dark, amoled = false) {
                    DefaultDisappearingTimerDialog(
                        currentSecs = currentSecs,
                        explainer = context.getString(R.string.default_disappearing_messages_picker_detail),
                        onDismiss = onDismiss,
                        onPick = onPick,
                    )
                }
            }
        }
        composeRule.waitForIdle()
    }

    private fun unitIndex(seconds: Long): Int = disappearingCustomUnits.indexOfFirst { it.seconds == seconds }

    @Suppress("LongParameterList")
    private fun render(
        currentSecs: Long,
        dark: Boolean = false,
        amoled: Boolean = false,
        onPick: (Long) -> Unit = {},
        onDismiss: () -> Unit = {},
        requiresConfirmation: (Long) -> Boolean = { false },
    ) {
        composeRule.setContent {
            Themed(dark, amoled) {
                DisappearingMessagesPickerSheet(
                    currentSecs = currentSecs,
                    onDismiss = onDismiss,
                    onPick = onPick,
                    requiresConfirmation = requiresConfirmation,
                )
            }
        }
        composeRule.waitForIdle()
    }

    @Composable
    private fun Themed(
        dark: Boolean,
        amoled: Boolean,
        content: @Composable () -> Unit,
    ) {
        WhiteNoiseTheme(
            darkTheme = dark,
            amoled = amoled,
            accentColorArgb = if (dark && !amoled) GREEN_ACCENT_ARGB else null,
            content = content,
        )
    }

    private companion object {
        const val DAY_SECONDS = 86_400L
        const val DIALOG_EXIT_MS = 1_000L
        const val WEEK_SECONDS = 604_800L
    }
}

@Config(qualifiers = "fr")
class DisappearingMessagesPickerFrenchTest : ShotsRobolectricTest() {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test fun threeMonthPresetUsesLocalizedLabel() {
        composeRule.setFeatureShotContent {
            DisappearingMessagesPickerSheet(currentSecs = 0L, onDismiss = {}, onPick = {})
        }
        composeRule.onNodeWithText(context.getString(R.string.disappearing_90_days)).assertIsDisplayed()
    }

    @Test fun monthAndYearLabelsUseLocalizedPlurals() {
        composeRule.setFeatureShotContent {
            Column {
                Text(disappearingMessagesLabel(2_592_000L))
                Text(disappearingMessagesLabel(31_536_000L))
                Text(disappearingMessagesLabel(315_360_000L))
            }
        }
        composeRule.onNodeWithText("1 mois").assertIsDisplayed()
        composeRule.onNodeWithText("1 an").assertIsDisplayed()
        composeRule.onNodeWithText("10 ans").assertIsDisplayed()
    }
}
