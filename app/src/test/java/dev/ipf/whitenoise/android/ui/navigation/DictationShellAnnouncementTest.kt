package dev.ipf.whitenoise.android.ui.navigation

import android.content.Context
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.ConversationDictationMode
import dev.ipf.whitenoise.android.audio.ConversationDictationState
import dev.ipf.whitenoise.android.audio.ConversationDictationTarget
import dev.ipf.whitenoise.android.ui.conversation.composer.COMPOSER_DICTATION_COMPACT_ACTIONS_TAG
import dev.ipf.whitenoise.android.ui.navigation.DictationNavigationFixtureValues.ACCOUNT
import dev.ipf.whitenoise.android.ui.navigation.DictationNavigationFixtureValues.GROUP
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The shell and the composer both show dictation while it waits to start, but only one of them announces it. */
@RunWith(RobolectricTestRunner::class)
@OptIn(ExperimentalCoroutinesApi::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
internal class DictationShellAnnouncementTest : DictationNavigationRenderFixture() {
    private val target = ConversationDictationTarget(ACCOUNT, GROUP, TextFieldValue(), 0L, ConversationDictationMode.InApp)

    /** Releases the preview voice controller the production shell holds between tests. */
    @After
    fun releaseVoiceFixture() = releasePreviewVoiceController()

    /** Waiting for the microphone permission is announced once. */
    @Test
    fun waitingForPermissionAnnouncesOnce() = assertAnnouncesOnceBesideTheComposer(ConversationDictationState.PermissionRequired(1L, target))

    /** Waiting for the user to pick a speech service is announced once. */
    @Test
    fun waitingForAServiceChoiceAnnouncesOnce() = assertAnnouncesOnceBesideTheComposer(ConversationDictationState.ProviderSelectionRequired(1L, target))

    /** Waiting for the disclosure to be accepted is announced once. */
    @Test
    fun waitingForTheDisclosureAnnouncesOnce() = assertAnnouncesOnceBesideTheComposer(ConversationDictationState.DisclosureRequired(1L, target))

    /** Renders [state] in its own open chat, where the composer has the commands and the shell has the announcement. */
    private fun assertAnnouncesOnceBesideTheComposer(state: ConversationDictationState) {
        val fixture = render(startImmediately = false)
        composeRule.runOnIdle { fixture.controller.state = state }
        composeRule.waitForIdle()

        // One set of commands belongs to the shell control and the other to the composer.
        composeRule
            .onAllNodes(hasTag(COMPOSER_DICTATION_COMPACT_ACTIONS_TAG), useUnmergedTree = true)
            .assertCountEquals(2)
        val polite = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
        composeRule.onAllNodes(polite, useUnmergedTree = true).assertCountEquals(1)
        val preparing = ApplicationProvider.getApplicationContext<Context>().getString(R.string.dictation_preparing)
        composeRule
            .onNodeWithTag("composer-dictation-shell-control", useUnmergedTree = true)
            .assert(polite)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, preparing))
    }

    /** Matches a node by its test tag. */
    private fun hasTag(tag: String) = SemanticsMatcher.expectValue(SemanticsProperties.TestTag, tag)
}
