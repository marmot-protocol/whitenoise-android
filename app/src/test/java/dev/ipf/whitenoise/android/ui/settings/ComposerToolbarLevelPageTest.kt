package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import dev.ipf.whitenoise.android.state.ComposerShortcut
import dev.ipf.whitenoise.android.state.ComposerToolbarSettings
import dev.ipf.whitenoise.android.state.ResolvedSetting
import dev.ipf.whitenoise.android.state.ScopedSettingEditRequest
import dev.ipf.whitenoise.android.state.SettingLevel
import dev.ipf.whitenoise.android.state.SettingSource
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerToolbarEditState
import dev.ipf.whitenoise.android.ui.conversation.composer.add
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The account and chat composer page builds each change on the toolbar committed while it was open. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w420dp-h1000dp-mdpi")
class ComposerToolbarLevelPageTest {
    @get:Rule val rule = createComposeRule()

    private val factory = ResolvedSetting(ComposerToolbarSettings(), SettingSource.Factory, null)
    private val camera = ComposerToolbarSettings(listOf(ComposerShortcut.More, ComposerShortcut.Camera))

    /** A save that commits after the page reopens is the base of the next change, so that change cannot undo it. */
    @Test
    fun untouchedPageFollowsANewlyCommittedToolbar() {
        var explicit by mutableStateOf<ComposerToolbarSettings?>(ComposerToolbarSettings(listOf(ComposerShortcut.More)))
        val saves = mutableListOf<ComposerToolbarSettings?>()
        rule.setUiOtherContent {
            val request =
                ScopedSettingEditRequest(
                    explicit,
                    factory,
                    onDismiss = {},
                    onSelect = { saves += it },
                    level = SettingLevel.Chat,
                )
            ComposerToolbarLevelPage(request)
        }

        rule.runOnIdle { explicit = camera }
        rule.waitForIdle()
        pin(ComposerShortcut.Files)

        rule.runOnIdle { assertEquals(listOf(camera.withPinned(ComposerShortcut.Files)), saves) }
    }

    /** An inherited page shows the parent toolbar that is current when the first change is made. */
    @Test
    fun inheritedPageFollowsTheCurrentParent() {
        var parent by mutableStateOf(factory)
        val saves = mutableListOf<ComposerToolbarSettings?>()
        rule.setUiOtherContent {
            ComposerToolbarLevelPage(
                ScopedSettingEditRequest(
                    null,
                    parent,
                    onDismiss = {},
                    onSelect = { saves += it },
                    level = SettingLevel.Chat,
                ),
            )
        }

        rule.runOnIdle { parent = ResolvedSetting(camera, SettingSource.Account, camera) }
        rule.waitForIdle()
        pin(ComposerShortcut.Files)

        rule.runOnIdle { assertEquals(listOf(camera.withPinned(ComposerShortcut.Files)), saves) }
    }

    /** Pins [shortcut] through its palette row's toggle action. */
    private fun pin(shortcut: ComposerShortcut) {
        val row = rule.onNodeWithTag("composer.customize.label.${shortcut.id}").fetchSemanticsNode()
        rule.runOnIdle { checkNotNull(row.config[SemanticsActions.OnClick].action).invoke() }
    }

    /** [this] toolbar after the editor pins [shortcut]. */
    private fun ComposerToolbarSettings.withPinned(shortcut: ComposerShortcut): ComposerToolbarSettings =
        ComposerToolbarEditState(this).apply { add(shortcut) }.draft
}
