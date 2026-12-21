package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import android.os.Looper
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.state.AppThemeMode
import dev.ipf.whitenoise.android.state.BUBBLE_COLORS_SETTING
import dev.ipf.whitenoise.android.state.BubbleColorPair
import dev.ipf.whitenoise.android.state.BubbleColors
import dev.ipf.whitenoise.android.state.BubbleTheme
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.ResolvedSetting
import dev.ipf.whitenoise.android.state.ScopedSettingEditRequest
import dev.ipf.whitenoise.android.state.SettingLevel
import dev.ipf.whitenoise.android.state.SettingScope
import dev.ipf.whitenoise.android.state.SettingSource
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.bubbleColorsForDevice
import dev.ipf.whitenoise.android.state.updateSetting
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

/** Behaviour contract of the bubble colour page: Default first, one theme's pair saved per level, Back discards. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h2000dp-mdpi")
class ChatBubbleColorsScreenBehaviorTest {
    @get:Rule
    val composeRule = createComposeRule()
    private lateinit var appState: WhiteNoiseAppState
    private var backCount = 0

    /** Start from cleared preferences, an active account and the light theme. */
    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context
            .getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        appState =
            UiOtherFixtures.appState(context, "alice", draftStore = DraftStore.forContext(context))
        appState.updateThemeMode(AppThemeMode.Light)
    }

    /** Default starts selected, Save waits for a change, and saving writes both sides for the theme and returns. */
    @Test fun deviceSaveWritesBothSidesForTheTheme() {
        showDevice()
        composeRule.onNodeWithText("Their message").assertExists()
        composeRule.onNodeWithText("Your message").assertExists()
        composeRule.onNodeWithTag(DEFAULT).assertIsSelected()
        composeRule.onNodeWithTag(SAVE).assertIsNotEnabled()
        composeRule.onNode(swatch("#B91C1C", "mine")).performScrollTo().performClick()
        composeRule.onNode(swatch("#15803D", "other")).performScrollTo().performClick()
        composeRule.onNodeWithTag(DEFAULT).assertIsNotSelected()
        composeRule.onNodeWithTag(SAVE).assertIsEnabled().performClick()
        awaitDevice { it?.pair(BubbleTheme.Light) == BubbleColorPair(RED, GREEN) }
        composeRule.runOnIdle { assertEquals(1, backCount) }
    }

    /** Default clears the device's own colours, so every theme goes back to its own fills. */
    @Test fun defaultClearsTheDeviceColours() {
        saveDevice(BubbleColors.THEME.with(BubbleTheme.Light, BubbleColorPair(RED, PURPLE)))
        showDevice()
        composeRule.onNode(swatch("#B91C1C", "mine")).assertIsSelected()
        composeRule
            .onNodeWithTag(DEFAULT)
            .assertIsNotSelected()
            .performClick()
            .assertIsSelected()
        composeRule.onNodeWithTag(SAVE).assertIsEnabled().performClick()
        awaitDevice { it == null }
    }

    /** A level without its own colours shows its parent's, and a change keeps the parent's other themes. */
    @Test fun levelStartsFromItsParentAndKeepsOtherThemes() {
        val parent =
            BubbleColors.THEME
                .with(BubbleTheme.Light, BubbleColorPair(RED, null))
                .with(BubbleTheme.Dark, BubbleColorPair(PURPLE, GREEN))
        var saved: BubbleColors? = null
        showLevel(explicit = null, parent = parent) { saved = it }
        composeRule.onNodeWithTag(DEFAULT).assertIsSelected()
        composeRule.onNode(swatch("#B91C1C", "mine")).assertIsSelected()
        composeRule.onNode(swatch("#0E7490", "other")).performScrollTo().performClick()
        composeRule.onNodeWithTag(SAVE).assertIsEnabled().performClick()
        composeRule.runOnIdle {
            assertEquals(parent.with(BubbleTheme.Light, BubbleColorPair(RED, TEAL)), saved)
            assertEquals(1, backCount)
        }
    }

    /** Default on a level with its own colours saves nothing for that level. */
    @Test fun levelDefaultClearsItsOwnColours() {
        val own = BubbleColors.THEME.with(BubbleTheme.Light, BubbleColorPair(null, TEAL))
        var saved: BubbleColors? = own
        showLevel(explicit = own, parent = BubbleColors.THEME) { saved = it }
        composeRule.onNode(swatch("#0E7490", "other")).assertIsSelected()
        composeRule.onNodeWithTag(SAVE).assertIsNotEnabled()
        composeRule.onNodeWithTag(DEFAULT).performClick()
        composeRule.onNodeWithTag(SAVE).assertIsEnabled().performClick()
        composeRule.runOnIdle { assertNull(saved) }
    }

    /** Using the account default clears a Light-only override even when the active theme is AMOLED. */
    @Test fun levelDefaultClearsAnOverrideInAnotherTheme() {
        val own = BubbleColors.THEME.with(BubbleTheme.Light, BubbleColorPair(RED, GREEN))
        var saved: BubbleColors? = own
        showLevel(explicit = own, parent = BubbleColors.THEME, amoled = true) { saved = it }
        composeRule.onNodeWithTag(DEFAULT).assertIsNotSelected()
        composeRule.onNodeWithText("Applies to all themes", substring = true).assertExists()
        composeRule.onNodeWithTag(DEFAULT).performClick().assertIsSelected()
        composeRule.onNodeWithTag(SAVE).assertIsEnabled().performClick()
        composeRule.runOnIdle { assertNull(saved) }
    }

    /** AMOLED edits its own outline colours and leaves the light ones alone. */
    @Test fun amoledEditorSavesOutlineColors() {
        saveDevice(BubbleColors.THEME.with(BubbleTheme.Light, BubbleColorPair(PURPLE, null)))
        appState.updateThemeMode(AppThemeMode.Amoled)
        showDevice(darkTheme = true, amoled = true)
        composeRule.onNodeWithText("Their message").assertExists()
        composeRule.onNodeWithText("AMOLED action buttons stay white", substring = true).assertDoesNotExist()
        composeRule.onNode(swatch("#B91C1C", "mine")).performScrollTo().performClick()
        composeRule.onNode(swatch("#15803D", "other")).performScrollTo().performClick()
        composeRule.onNodeWithTag(SAVE).assertIsEnabled().performClick()
        awaitDevice { it?.pair(BubbleTheme.Amoled) == BubbleColorPair(RED, GREEN) }
        composeRule.runOnIdle { assertEquals(BubbleColorPair(PURPLE, null), device()?.pair(BubbleTheme.Light)) }
    }

    /** Leaving without Save keeps the stored colours. */
    @Test fun backDiscardsUnsavedChanges() {
        val stored = BubbleColors.THEME.with(BubbleTheme.Amoled, BubbleColorPair(RED, null))
        saveDevice(stored)
        appState.updateThemeMode(AppThemeMode.Amoled)
        showDevice(darkTheme = true, amoled = true)
        composeRule.onNode(swatch("#15803D", "mine")).performScrollTo().performClick()
        composeRule.onNodeWithContentDescription("Back").performClick()
        composeRule.runOnIdle {
            assertEquals(stored, device())
            assertEquals(1, backCount)
        }
    }

    /** Restoring the page keeps the unsaved pair only when the theme stays the same. */
    @Test fun restoredDraftBelongsToTheOriginalTheme() {
        val restoration = StateRestorationTester(composeRule)
        var darkTheme = false
        restoration.setContent {
            WhiteNoiseTheme(darkTheme = darkTheme) {
                ChatBubbleColorsScreen(appState = appState, onBack = {})
            }
        }
        composeRule.onNode(swatch("#B91C1C", "mine")).performScrollTo().performClick()
        restoration.emulateSavedInstanceStateRestore()
        composeRule.onNode(swatch("#B91C1C", "mine")).assertIsSelected()
        composeRule.onNodeWithTag(SAVE).assertIsEnabled()

        composeRule.runOnIdle { darkTheme = true }
        restoration.emulateSavedInstanceStateRestore()
        composeRule.onNodeWithTag(DEFAULT).assertIsSelected()
        composeRule.onNodeWithTag(SAVE).assertIsNotEnabled()
    }

    /** The currently committed device colour override. */
    private fun device(): BubbleColors? = appState.bubbleColorsForDevice().explicitValue

    /** Saves through the app's mutation scope, as the page does, and waits for the commit. */
    private fun saveDevice(colors: BubbleColors) {
        appState.updateSetting(BUBBLE_COLORS_SETTING, SettingScope.Device, colors)
        awaitDevice { it == colors }
    }

    /**
     * Runs the main looper until the device's stored colours satisfy [done]. A save resumes on Main after its commit,
     * so blocking Main instead would deadlock once a host setting save, such as the theme set in [setUp], holds the
     * shared commit lock.
     */
    private fun awaitDevice(done: (BubbleColors?) -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(SAVE_TIMEOUT_SECONDS)
        while (!done(device())) {
            shadowOf(Looper.getMainLooper()).idle()
            check(System.nanoTime() < deadline) { "the device colours were not saved" }
            Thread.sleep(2)
        }
    }

    /** Renders the device's page from Appearance, counting Back calls. */
    private fun showDevice(
        darkTheme: Boolean = false,
        amoled: Boolean = false,
    ) {
        composeRule.setUiOtherContent(darkTheme = darkTheme, amoled = amoled) {
            ChatBubbleColorsScreen(appState = appState, onBack = { backCount++ })
        }
    }

    /** Renders an account or chat level's page with [explicit] own colours over account [parent] colours. */
    private fun showLevel(
        explicit: BubbleColors?,
        parent: BubbleColors,
        amoled: Boolean = false,
        onSelect: (BubbleColors?) -> Unit,
    ) {
        val request =
            ScopedSettingEditRequest(
                explicit = explicit,
                parent = ResolvedSetting(parent, SettingSource.Account, parent),
                onDismiss = { backCount++ },
                onSelect = onSelect,
                level = SettingLevel.Chat,
            )
        composeRule.setUiOtherContent(darkTheme = amoled, amoled = amoled) {
            BubbleColorsPage(request = request, destination = "bubble-colors")
        }
    }

    /** The preset swatch with that hex inside the named picker. */
    private fun swatch(
        hex: String,
        picker: String,
    ) = hasContentDescription("Color $hex") and hasAnyAncestor(hasTestTag("bubble_colors.$picker.picker"))

    private companion object {
        const val DEFAULT = "bubble_colors.default"
        const val SAVE = "bubble_colors.save"
        const val RED = 0xFFB91C1CL
        const val GREEN = 0xFF15803DL
        const val TEAL = 0xFF0E7490L
        const val PURPLE = 0xFF6D28D9L
        const val SAVE_TIMEOUT_SECONDS = 10L
    }
}
